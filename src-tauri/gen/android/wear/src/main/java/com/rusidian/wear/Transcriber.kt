package com.rusidian.wear

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import java.io.File

/**
 * A recorded memo → text, with the watch's own speech recognizer.
 *
 * Android 13 (Wear OS 4) lets a recognizer read audio from a file instead of
 * the microphone. The on-device recognizer is tried first (nothing leaves
 * the watch), then the default one (on Galaxy Watch usually Google's, which
 * may use the network). A watch where neither reads files falls back to the
 * system's voice input screen ([MainActivity]).
 */
class Transcriber(private val context: Context) {
    companion object {
        const val LANGUAGE = "ko-KR"

        fun canReadFiles(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 &&
                (SpeechRecognizer.isOnDeviceRecognitionAvailable(context) || SpeechRecognizer.isRecognitionAvailable(context))

        fun message(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말소리를 알아듣지 못했어요"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> "음성 인식 서버에 닿지 못했어요"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "음성 인식 권한이 없어요"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "음성 인식이 다른 일을 하고 있어요"
            12, 13 -> "한국어 음성 인식 모델이 없어요 (내려받는 중일 수 있어요)" // LANGUAGE_NOT_SUPPORTED, LANGUAGE_UNAVAILABLE
            else -> "음성 인식에 실패했어요 ($code)"
        }
    }

    private val main = Handler(Looper.getMainLooper())

    /**
     * Read [pcm] (16 kHz mono 16-bit, see [Recorder]). [onPartial] gets the
     * text so far; [done] gets the whole text, or null and why not.
     * Call on the main thread.
     */
    @RequiresApi(33)
    fun transcribe(pcm: File, seconds: Double, onPartial: (String) -> Unit, done: (String?, String?) -> Unit) {
        val candidates = buildList<Pair<Boolean, () -> SpeechRecognizer>> {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) add(true to { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) })
            if (SpeechRecognizer.isRecognitionAvailable(context)) add(false to { SpeechRecognizer.createSpeechRecognizer(context) })
        }
        if (candidates.isEmpty()) {
            done(null, "이 워치에는 음성 인식이 없어요")
            return
        }
        attempt(candidates, 0, pcm, seconds, onPartial, done, null)
    }

    @RequiresApi(33)
    private fun attempt(
        candidates: List<Pair<Boolean, () -> SpeechRecognizer>>,
        index: Int,
        pcm: File,
        seconds: Double,
        onPartial: (String) -> Unit,
        done: (String?, String?) -> Unit,
        lastError: String?,
    ) {
        if (index >= candidates.size) {
            done(null, lastError ?: "음성 인식에 실패했어요")
            return
        }
        val (onDevice, make) = candidates[index]
        val recognizer = try {
            make()
        } catch (e: Exception) {
            attempt(candidates, index + 1, pcm, seconds, onPartial, done, e.message)
            return
        }
        val pfd = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Recorder.RATE)
            // A long memo comes back in pieces instead of stopping at the first pause.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        val segments = mutableListOf<String>()
        var finished = false
        lateinit var watchdog: Runnable

        fun finish(error: String?) {
            if (finished) return
            finished = true
            main.removeCallbacks(watchdog)
            runCatching { recognizer.destroy() }
            runCatching { pfd.close() }
            val text = segments.joinToString(" ").trim()
            if (text.isNotEmpty()) done(text, null)
            else attempt(candidates, index + 1, pcm, seconds, onPartial, done, error)
        }
        watchdog = Runnable { finish("음성 인식이 너무 오래 걸려요") }

        fun best(b: Bundle?): String? =
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                best(partialResults)?.let { onPartial((segments + it).joinToString(" ")) }
            }

            override fun onSegmentResults(segmentResults: Bundle) {
                best(segmentResults)?.let {
                    segments += it
                    onPartial(segments.joinToString(" "))
                }
            }

            override fun onEndOfSegmentedSession() = finish("말소리를 알아듣지 못했어요")

            override fun onResults(results: Bundle?) {
                best(results)?.let { segments += it }
                finish("말소리를 알아듣지 못했어요")
            }

            override fun onError(error: Int) {
                // The on-device model for Korean may just not be there yet.
                if (onDevice && (error == 12 || error == 13)) runCatching { recognizer.triggerModelDownload(intent) }
                finish(message(error))
            }
        })
        main.postDelayed(watchdog, (seconds * 2000).toLong() + 30_000)
        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            finish(e.message)
        }
    }
}

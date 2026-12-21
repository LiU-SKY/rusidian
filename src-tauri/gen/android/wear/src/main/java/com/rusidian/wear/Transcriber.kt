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
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * A recorded memo → text, with the watch's own speech recognizer.
 *
 * Android 13 (Wear OS 4) lets a recognizer read audio from a file instead of
 * the microphone. The on-device recognizer is tried first (nothing leaves
 * the watch), then the default one (on Galaxy Watch usually Google's, which
 * may use the network). A watch where neither reads files falls back to the
 * system's voice input screen ([MainActivity]).
 *
 * Google's recognizer on Galaxy Watch refuses a file longer than about
 * 8 seconds at once (ERROR_NETWORK, straight away, whatever is in it), so a
 * memo is read in pieces of at most [PIECE_SECONDS], each cut at the
 * quietest moment near its end so that a word is not split in two, and the
 * texts are joined.
 */
class Transcriber(private val context: Context) {
    companion object {
        const val LANGUAGE = "ko-KR"
        private const val TAG = "RusidianStt"

        /** Longest piece handed to the recognizer; 8.0 s worked and 9.0 s did not. */
        const val PIECE_SECONDS = 7.5

        /** A piece is cut no earlier than this, at the quietest 50 ms after it. */
        const val MIN_PIECE_SECONDS = 4.5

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

        /** Nothing was said in the piece: not a failure, just no text. */
        private fun isSilence(code: Int) =
            code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

        /**
         * Where the piece starting at byte [start] of [pcm] (16-bit mono at
         * [rate]) ends: the end of the file if it is close, otherwise the middle
         * of the quietest 50 ms between [MIN_PIECE_SECONDS] and [PIECE_SECONDS].
         * Always an even byte offset after [start].
         */
        fun cut(pcm: RandomAccessFile, start: Long, total: Long, rate: Int = Recorder.RATE): Long {
            val bytesPerSecond = rate * 2L
            val max = (bytesPerSecond * PIECE_SECONDS).toLong() and 1L.inv()
            if (total - start <= max) return total
            val from = start + ((bytesPerSecond * MIN_PIECE_SECONDS).toLong() and 1L.inv())
            val buf = ByteArray((start + max - from).toInt())
            pcm.seek(from)
            pcm.readFully(buf)
            val window = (bytesPerSecond / 20).toInt() and 1.inv()
            var best = start + max
            var quietest = Long.MAX_VALUE
            var off = 0
            while (off + window <= buf.size) {
                var energy = 0L
                var i = off
                while (i < off + window) {
                    val sample = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
                    energy += abs(sample.toShort().toInt())
                    i += 2
                }
                if (energy < quietest) {
                    quietest = energy
                    best = from + off + window / 2
                }
                off += window
            }
            return best and 1L.inv()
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
        Log.i(TAG, "transcribe ${"%.1f".format(seconds)} s")
        Memo(candidates, pcm, onPartial, done).begin(0)
    }

    /** One memo read piece by piece, with the first recognizer that works. */
    @RequiresApi(33)
    private inner class Memo(
        val candidates: List<Pair<Boolean, () -> SpeechRecognizer>>,
        val pcm: File,
        val onPartial: (String) -> Unit,
        val done: (String?, String?) -> Unit,
    ) {
        private val piece = File(pcm.parentFile, "piece.pcm")
        private val total = pcm.length()
        private var candidate = 0
        private val texts = mutableListOf<String>()
        private var lastError: String? = null
        /** Pieces the recognizer refused for another reason than silence. */
        private var failed = 0
        private var pieces = 0

        fun begin(index: Int) {
            candidate = index
            texts.clear()
            failed = 0
            pieces = 0
            next(0)
        }

        private fun next(from: Long) {
            if (from >= total) return finish()
            val to = try {
                RandomAccessFile(pcm, "r").use { raf ->
                    val to = cut(raf, from, total)
                    val bytes = ByteArray((to - from).toInt())
                    raf.seek(from)
                    raf.readFully(bytes)
                    piece.writeBytes(bytes)
                    to
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not read the memo", e)
                lastError = "녹음 파일을 읽지 못했어요"
                return finish()
            }
            pieces++
            recognize(piece, (to - from) / (Recorder.RATE * 2.0)) { text, error ->
                if (text != null) {
                    texts += text
                    onPartial(texts.joinToString(" "))
                } else if (error != null && !isSilence(error)) {
                    failed++
                    lastError = message(error)
                    // Every piece so far refused: try the next recognizer from the start.
                    if (texts.isEmpty() && failed == pieces && candidate + 1 < candidates.size) {
                        Log.i(TAG, "next recognizer after error $error")
                        begin(candidate + 1)
                        return@recognize
                    }
                }
                next(to)
            }
        }

        private fun finish() {
            runCatching { piece.delete() }
            val text = texts.joinToString(" ").trim()
            Log.i(TAG, "finished: $pieces pieces, ${texts.size} with text, $failed failed")
            if (text.isNotEmpty()) done(text, null)
            else done(null, lastError ?: "말소리를 알아듣지 못했어요")
        }

        /** One piece → its text, or the recognizer's error code. */
        private fun recognize(file: File, seconds: Double, result: (String?, Int?) -> Unit) {
            val (onDevice, make) = candidates[candidate]
            val recognizer = try {
                make()
            } catch (e: Exception) {
                Log.w(TAG, "could not create recognizer", e)
                main.post { result(null, SpeechRecognizer.ERROR_CLIENT) }
                return
            }
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Recorder.RATE)
                // Google's recognizer reads a file only in a segmented session (without it: ERROR_NO_MATCH).
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            val segments = mutableListOf<String>()
            var finished = false
            lateinit var watchdog: Runnable

            fun end(text: String?, error: Int?) {
                if (finished) return
                finished = true
                main.removeCallbacks(watchdog)
                runCatching { recognizer.destroy() }
                runCatching { pfd.close() }
                Log.i(TAG, "piece $pieces (${"%.1f".format(seconds)} s): ${text?.length ?: 0} chars, error=$error")
                // Let the recognizer let go before the next piece starts.
                main.postDelayed({ result(text, error) }, 300)
            }
            watchdog = Runnable { end(null, SpeechRecognizer.ERROR_NETWORK_TIMEOUT) }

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
                    best(partialResults)?.let { onPartial((texts + segments + it).joinToString(" ")) }
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    best(segmentResults)?.let {
                        segments += it
                        onPartial((texts + segments).joinToString(" "))
                    }
                }

                override fun onEndOfSegmentedSession() = done()

                override fun onResults(results: Bundle?) {
                    best(results)?.let { segments += it }
                    done()
                }

                fun done() {
                    val text = segments.joinToString(" ").trim().takeIf { it.isNotEmpty() }
                    end(text, if (text == null) SpeechRecognizer.ERROR_NO_MATCH else null)
                }

                override fun onError(error: Int) {
                    // The on-device model for Korean may just not be there yet.
                    if (onDevice && (error == 12 || error == 13)) runCatching { recognizer.triggerModelDownload(intent) }
                    end(null, error)
                }
            })
            main.postDelayed(watchdog, (seconds * 2000).toLong() + 20_000)
            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "startListening failed", e)
                end(null, SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }
}

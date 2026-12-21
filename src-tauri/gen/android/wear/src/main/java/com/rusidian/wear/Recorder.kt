package com.rusidian.wear

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * Records the microphone to a raw PCM file (16 kHz, mono, 16-bit), the
 * format the speech recognizer reads back ([Transcriber]). Reports the
 * loudness about ten times a second for the screen.
 */
class Recorder(
    private val file: File,
    private val onLevel: (Float) -> Unit,
    /** Every chunk written to the file, on the recorder's thread (the phone stream). */
    private val onChunk: ((ByteArray, Int) -> Unit)? = null,
) {
    companion object {
        const val RATE = com.rusidian.memo.MemoLink.RATE
        /** A forgotten recording stops here (about 230 MB of audio, and the battery). */
        const val MAX_MS = 2 * 60 * 60_000L
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var thread: Thread? = null
    private var startedAt = 0L

    val elapsedMs: Long get() = if (startedAt == 0L) 0 else System.currentTimeMillis() - startedAt

    /** Needs RECORD_AUDIO (checked by the caller). Fails with a message. */
    @SuppressLint("MissingPermission")
    fun start() {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalStateException("마이크를 열 수 없어요")
        val size = maxOf(min, RATE / 5 * 2) // at least 0.2 s
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("마이크를 열 수 없어요")
        }
        file.parentFile?.mkdirs()
        running = true
        startedAt = System.currentTimeMillis()
        record.startRecording()
        thread = Thread({
            val buf = ShortArray(RATE / 10)
            val bytes = ByteArray(buf.size * 2)
            FileOutputStream(file).use { out ->
                while (running) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) {
                        val s = buf[i].toInt()
                        bytes[i * 2] = (s and 0xff).toByte()
                        bytes[i * 2 + 1] = (s shr 8 and 0xff).toByte()
                        sum += s.toDouble() * s
                    }
                    out.write(bytes, 0, n * 2)
                    onChunk?.invoke(bytes, n * 2)
                    val level = (sqrt(sum / n) / 6000.0).coerceIn(0.0, 1.0).toFloat()
                    main.post { onLevel(level) }
                }
            }
            record.stop()
            record.release()
        }, "rusidian-recorder").apply { start() }
    }

    /** Stop and wait until the file is complete. */
    fun stop() {
        running = false
        thread?.join(2000)
        thread = null
    }

    /** Seconds of audio in the file. */
    fun seconds(): Double = file.length() / 2.0 / RATE
}

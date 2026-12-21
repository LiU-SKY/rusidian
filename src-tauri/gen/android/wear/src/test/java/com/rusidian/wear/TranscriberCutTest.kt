package com.rusidian.wear

import com.rusidian.memo.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class TranscriberCutTest {
    private val rate = 16_000
    private val bytesPerSecond = rate * 2L

    /** [seconds] of loud tone, with silence over [quiet] (seconds from the start). */
    private fun pcm(seconds: Double, quiet: ClosedFloatingPointRange<Double>? = null): File {
        val samples = (seconds * rate).toInt()
        val bytes = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val t = i.toDouble() / rate
            val v = if (quiet != null && t in quiet) 0 else if (i % 2 == 0) 8000 else -8000
            bytes[2 * i] = (v and 0xff).toByte()
            bytes[2 * i + 1] = (v shr 8).toByte()
        }
        return File.createTempFile("memo", ".pcm").apply { writeBytes(bytes); deleteOnExit() }
    }

    private fun cut(file: File, start: Long = 0) =
        RandomAccessFile(file, "r").use { Transcriber.cut(it, start, file.length(), rate) }

    @Test
    fun shortMemoIsOnePiece() {
        val f = pcm(6.0)
        assertEquals(f.length(), cut(f))
    }

    @Test
    fun cutsInTheSilence() {
        val f = pcm(20.0, quiet = 6.0..6.3)
        val at = cut(f) / bytesPerSecond.toDouble()
        assertTrue("cut at $at", at in 6.0..6.3)
    }

    @Test
    fun neverLongerThanAPiece() {
        val f = pcm(60.0)
        var start = 0L
        while (start < f.length()) {
            val end = cut(f, start)
            assertTrue(end > start)
            assertEquals(0L, end % 2)
            assertTrue((end - start) / bytesPerSecond.toDouble() <= Transcriber.PIECE_SECONDS)
            start = end
        }
    }
}

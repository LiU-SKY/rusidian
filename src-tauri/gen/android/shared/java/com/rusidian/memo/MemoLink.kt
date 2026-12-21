package com.rusidian.memo

/**
 * What the watch app (`gen/android/wear`) and the phone app share about a
 * spoken memo: its audio format and the Wear OS Data Layer paths between
 * them. Both apps compile this folder (`gen/android/shared`); see
 * docs/WATCH.md.
 *
 * A long memo goes to the phone while it is being recorded: the watch opens
 * a channel on [STREAM_PREFIX]`<id>` and writes the PCM as it comes. When the
 * recording ends it sends [END_PATH] (`<id> <bytes> <who>`): `phone` if the
 * phone is to transcribe and note it, `watch` if the watch keeps it (a short
 * memo). If the stream broke on the way, the watch sends the whole file
 * again on [FILE_PREFIX]`<id>` before [END_PATH].
 */
object MemoLink {
    /** 16 kHz, mono, 16-bit little-endian PCM. */
    const val RATE = 16_000
    const val BYTES_PER_SECOND = RATE * 2L

    const val STREAM_PREFIX = "/rusidian/memo/"
    const val FILE_PREFIX = "/rusidian/memo-file/"
    const val END_PATH = "/rusidian/memo-end"

    /** Opens the phone app's memo service from the watch (RemoteActivityHelper). */
    const val OPEN_URI = "rusidian://memo"

    /** A memo at least this long is handed to the phone (when the stream is there). */
    const val PHONE_SECONDS = 60.0

    private val SAFE_ID = Regex("[^A-Za-z0-9_-]")

    /** A memo id from a path or a message, safe in a file name. */
    fun safeId(id: String): String = id.replace(SAFE_ID, "").take(64)

    fun endMessage(id: String, bytes: Long, phone: Boolean): ByteArray =
        "$id $bytes ${if (phone) "phone" else "watch"}".toByteArray(Charsets.UTF_8)

    data class End(val id: String, val bytes: Long, val phone: Boolean)

    fun parseEnd(data: ByteArray): End? {
        val parts = String(data, Charsets.UTF_8).trim().split(' ')
        if (parts.size != 3) return null
        val id = safeId(parts[0]).ifEmpty { return null }
        val bytes = parts[1].toLongOrNull() ?: return null
        return End(id, bytes, parts[2] == "phone")
    }
}

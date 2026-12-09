package com.rusidian.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The phone's own notification inbox: bank, card and pay notifications of the
 * apps the user picked, appended to one file in the app's private storage in
 * the `@@` record format of `core/src/phone.rs` (`@@ yyyy-MM-dd HH:mm | 앱 | 제목`
 * and the text below it). A phone paired with a PC hands new records to it at
 * each Bluetooth sync ([BtSync]); otherwise the Rust side reads the file and
 * writes the money records. Nothing goes over the internet.
 */
object PhoneInbox {
    private const val PREFS = "rusidian_phone"
    private const val KEY_PACKAGES = "packages"
    /** Keep the file well under the reader's 20 MB limit. */
    private const val MAX_BYTES = 8L * 1024 * 1024

    /** Must match `phone_inbox::local_file` on the Rust side (data dir/phone-inbox/inbox.txt). */
    fun file(context: Context): File = File(File(context.dataDir, "phone-inbox"), "inbox.txt")

    fun packages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet()

    fun setPackages(context: Context, packages: Collection<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_PACKAGES, packages.toSet()).apply()
    }

    /** One header line must not break the format: no newlines or `|` in the fields. */
    private fun field(s: String): String = s.replace(Regex("[\\r\\n|]+"), " ").trim()

    @Synchronized
    fun append(context: Context, postedAt: Long, app: String, title: String, text: String) {
        val f = file(context)
        f.parentFile?.mkdirs()
        // An old, already-read file is started over rather than grown forever;
        // the desktop side remembers what it handled, so nothing is lost.
        if (f.length() > MAX_BYTES) {
            val old = File(f.parentFile, "inbox.old.txt")
            old.delete()
            f.renameTo(old)
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(postedAt))
        val body = text.lines().joinToString("\n") { it.trimEnd() }.trim()
        val record = "@@ $stamp | ${field(app)} | ${field(title)}\n$body\n"
        FileOutputStream(f, true).use { out ->
            out.channel.lock().use { out.write(record.toByteArray(Charsets.UTF_8)) }
        }
    }
}

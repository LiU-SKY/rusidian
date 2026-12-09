package com.rusidian.app

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Reads the notifications of the bank, card and pay apps the user picked in
 * Rusidian (휴대폰 알림) and appends them to [PhoneInbox]. Every other app's
 * notifications are ignored without being looked at.
 *
 * Android keeps this service running on its own once the user grants
 * notification access, so payments are caught even while Rusidian is closed.
 * A phone paired with a PC hands them over at the next Bluetooth sync, tried
 * right away; the PC writes the records and sends them back. Otherwise they
 * become money records the next time the app is opened.
 */
class FinanceNotificationListener : NotificationListenerService() {
    companion object {
        /** The user has granted notification access. */
        fun enabled(context: android.content.Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?: return false
            val me = android.content.ComponentName(context, FinanceNotificationListener::class.java)
            return flat.split(":").any { android.content.ComponentName.unflattenFromString(it) == me }
        }
    }

    /** Notifications are often posted again when updated; remember recent ones. */
    private val recent = ArrayDeque<String>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val ctx = applicationContext
        if (sbn.packageName !in PhoneInbox.packages(ctx)) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (text.isBlank()) return

        val key = "${sbn.packageName}|$title|$text"
        synchronized(recent) {
            if (key in recent) return
            recent.addLast(key)
            while (recent.size > 50) recent.removeFirst()
        }

        val app = try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            sbn.packageName
        }
        try {
            PhoneInbox.append(ctx, sbn.postTime, app, title, text)
            if (BtSync.pairedAddress(ctx) != null && BtSync.autoSync(ctx)) BtSyncJob.runSoon(ctx)
        } catch (e: Exception) {
            android.util.Log.w("Rusidian", "알림을 기록하지 못했습니다", e)
        }
    }
}

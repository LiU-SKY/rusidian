package com.rusidian.app

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.io.File

/**
 * Schedules and to-dos from the Rusidian watch app (`gen/android/wear`).
 *
 * The watch puts each spoken memo's items on the Wear OS Data Layer as one
 * data item (`/rusidian/schedule/<id>`, JSON in the `json` field, in the
 * format of docs/SCHEDULE_API.md). Google Play services wakes this service
 * when it arrives, even with the app closed. It drops the JSON into the
 * vault's received-schedules folder (`.rusidian/inbox/`), which the app
 * writes into the received-schedules note the next time it is open
 * (`schedule_intake.rs`), then deletes the data item and tells the watch.
 *
 * The watch app must have the same package name and signing key as this
 * app, or the Data Layer keeps them apart.
 */
class WatchScheduleService : WearableListenerService() {
    companion object {
        const val PATH_PREFIX = "/rusidian/schedule/"
        const val ACK_PATH = "/rusidian/schedule-ack"
        private const val TAG = "WatchSchedule"
        private val SAFE_ID = Regex("[^A-Za-z0-9_-]")

        /** Must match `rusidian_core::intake::INBOX_DIR` in the phone's vault ([BtSync.vault]). */
        fun inbox(context: android.content.Context): File =
            File(File(BtSync.vault(context), ".rusidian"), "inbox")
    }

    override fun onDataChanged(events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val item = event.dataItem
            val path = item.uri.path ?: continue
            if (!path.startsWith(PATH_PREFIX)) continue
            val json = DataMapItem.fromDataItem(item).dataMap.getString("json") ?: continue
            val id = path.removePrefix(PATH_PREFIX).replace(SAFE_ID, "").take(64).ifEmpty { "x${System.currentTimeMillis()}" }
            try {
                save(id, json)
            } catch (e: Exception) {
                // Left on the Data Layer: Play services delivers it again later.
                Log.w(TAG, "could not save $id", e)
                continue
            }
            Wearable.getDataClient(this).deleteDataItems(item.uri)
            val node = item.uri.host
            if (!node.isNullOrEmpty()) {
                Wearable.getMessageClient(this).sendMessage(node, ACK_PATH, id.toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun save(id: String, json: String) = saveToInbox(this, id, json)
}

/** Written under a hidden name and renamed, so the app never reads half a file. */
internal fun saveToInbox(context: android.content.Context, id: String, json: String) {
    val dir = WatchScheduleService.inbox(context)
    if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("cannot create $dir")
    val tmp = File(dir, ".watch-$id.json.tmp")
    tmp.writeText(json, Charsets.UTF_8)
    val target = File(dir, "watch-$id.json")
    if (!tmp.renameTo(target)) {
        tmp.delete()
        throw java.io.IOException("cannot write $target")
    }
}

package com.rusidian.wear

import android.content.Context
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable

/**
 * The paired phone, over the Wear OS Data Layer. A memo's items go as one
 * data item; Play services keeps it on the watch until the phone is in
 * reach, and wakes Rusidian there (`WatchScheduleService.kt`), which saves
 * it, deletes the item and answers on [ACK_PATH].
 */
object Phone {
    /** Must match WatchScheduleService on the phone. */
    const val PATH_PREFIX = "/rusidian/schedule/"
    const val ACK_PATH = "/rusidian/schedule-ack"

    fun send(context: Context, memoId: String, json: String, done: (Boolean, String?) -> Unit) {
        val request = PutDataMapRequest.create(PATH_PREFIX + memoId).apply {
            dataMap.putString("json", json)
            dataMap.putLong("at", System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request)
            .addOnSuccessListener { done(true, null) }
            .addOnFailureListener { done(false, it.message) }
    }

    /** Whether a phone is connected right now. */
    fun connected(context: Context, result: (Boolean) -> Unit) {
        Wearable.getNodeClient(context).connectedNodes
            .addOnSuccessListener { result(it.isNotEmpty()) }
            .addOnFailureListener { result(false) }
    }
}

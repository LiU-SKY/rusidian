package com.rusidian.wear

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.rusidian.memo.MemoLink
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A memo's audio, sent to the phone while it is recorded (see [MemoLink]).
 *
 * At the start it asks the phone to open Rusidian's memo service (the phone
 * may transcribe only while it was started from the front, so the watch
 * opens it the way "open on phone" does), then opens a channel and writes
 * every chunk the [Recorder] reads. Writing happens on its own thread, so a
 * slow link never holds up the recording; if the link breaks, the stream is
 * given up and the whole file goes again at the end ([finish]). The watch
 * keeps its own file either way.
 */
class PhoneStream(private val context: Context, val memoId: String) {
    companion object {
        private const val TAG = "RusidianStream"
        /** Chunks waiting for the link; past this (about 2 minutes) the stream is given up. */
        private const val MAX_QUEUED = 1200
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "rusidian-stream") }
    @Volatile private var node: String? = null
    @Volatile private var channel: ChannelClient.Channel? = null
    @Volatile private var out: OutputStream? = null
    /** The stream can no longer be trusted to be whole. */
    @Volatile var broken = false
        private set
    @Volatile var sent = 0L
        private set
    @Volatile private var closing = false

    /** Finds the phone and starts streaming; chunks recorded meanwhile are queued. */
    fun start() {
        worker.execute {
            try {
                val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes, 5, TimeUnit.SECONDS)
                val phone = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
                    ?: throw IllegalStateException("no phone connected")
                node = phone.id
                openOnPhone(phone.id)
                val client = Wearable.getChannelClient(context)
                val ch = Tasks.await(client.openChannel(phone.id, MemoLink.STREAM_PREFIX + memoId), 10, TimeUnit.SECONDS)
                channel = ch
                out = Tasks.await(client.getOutputStream(ch), 10, TimeUnit.SECONDS)
                Log.i(TAG, "streaming $memoId to ${phone.displayName}")
                pump()
            } catch (e: Exception) {
                Log.w(TAG, "no stream to the phone", e)
                broken = true
                queue.clear()
            }
        }
    }

    /** Called on the recorder's thread for every chunk it writes to the file. */
    fun write(bytes: ByteArray, length: Int) {
        if (broken || closing) return
        if (queue.size > MAX_QUEUED) {
            broken = true
            queue.clear()
            return
        }
        queue.add(bytes.copyOf(length))
    }

    private fun pump() {
        val o = out ?: return
        while (true) {
            val chunk = queue.poll(500, TimeUnit.MILLISECONDS)
            if (chunk == null) {
                if (closing) break
                continue
            }
            if (chunk.isEmpty()) break // end marker
            try {
                o.write(chunk)
                sent += chunk.size
            } catch (e: Exception) {
                Log.w(TAG, "stream broke after $sent bytes", e)
                broken = true
                queue.clear()
                return
            }
        }
        runCatching { o.flush() }
        runCatching { o.close() }
    }

    private fun openOnPhone(nodeId: String) {
        val intent = Intent(Intent.ACTION_VIEW)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setData(Uri.parse("${MemoLink.OPEN_URI}/$memoId"))
        try {
            // Its own executor: waiting here on the worker would block the helper's callback.
            val helper = Executors.newSingleThreadExecutor()
            try {
                RemoteActivityHelper(context, helper).startRemoteActivity(intent, nodeId).get(10, TimeUnit.SECONDS)
            } finally {
                helper.shutdown()
            }
        } catch (e: Exception) {
            // The phone still gets the audio; it then asks to be opened to transcribe.
            Log.w(TAG, "could not open Rusidian on the phone", e)
        }
    }

    /**
     * The recording is over ([file] complete). Ends the stream, sends the
     * whole file again if the stream was not whole, and tells the phone who
     * keeps the memo. [done] gets whether the phone has it all (on the main
     * thread's caller's side: call it from anywhere).
     */
    fun finish(file: File, phoneKeeps: Boolean, done: (Boolean) -> Unit) {
        closing = true
        queue.add(ByteArray(0))
        worker.execute {
            val total = file.length()
            var whole = !broken && sent == total
            try {
                val phone = node ?: throw IllegalStateException("no phone")
                val client = Wearable.getChannelClient(context)
                if (!whole && phoneKeeps) {
                    Log.i(TAG, "stream had $sent of $total bytes: sending the file")
                    val ch = Tasks.await(client.openChannel(phone, MemoLink.FILE_PREFIX + memoId), 10, TimeUnit.SECONDS)
                    Tasks.await(client.sendFile(ch, Uri.fromFile(file)), 10, TimeUnit.MINUTES)
                    whole = true
                }
                channel?.let { runCatching { Tasks.await(client.close(it), 5, TimeUnit.SECONDS) } }
                Tasks.await(
                    Wearable.getMessageClient(context).sendMessage(phone, MemoLink.END_PATH, MemoLink.endMessage(memoId, total, phoneKeeps)),
                    10, TimeUnit.SECONDS,
                )
                done(whole)
            } catch (e: Exception) {
                Log.w(TAG, "could not finish the memo on the phone", e)
                done(false)
            } finally {
                worker.shutdown()
            }
        }
    }

    /** The memo stays on the watch and the phone should drop what it got. */
    fun cancel(file: File) = finish(file, phoneKeeps = false) {}
}

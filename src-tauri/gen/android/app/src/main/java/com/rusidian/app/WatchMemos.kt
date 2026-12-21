package com.rusidian.app

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.rusidian.memo.Extractor
import com.rusidian.memo.MemoLink
import com.rusidian.memo.MemoNote
import com.rusidian.memo.ScheduleJson
import com.rusidian.memo.Transcriber
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Long memos from the Rusidian watch app (meetings, feedback, calls).
 *
 * The watch streams the audio here while it records ([MemoLink]), and opens
 * [WatchMemoActivity] so that [WatchMemoService] runs in the foreground: the
 * speech recognizer only serves an app the user is using. That service turns
 * the audio into text as it arrives, and once the recording ends writes a
 * note to the vault ([MemoNote]), puts the schedules and to-dos found in it
 * into the received-schedules inbox (like a short memo's, see
 * [WatchScheduleService]) and says so in a notification, which can also hand
 * the text to the Claude app for a summary.
 */
@RequiresApi(33)
object WatchMemos {
    private const val TAG = "WatchMemo"
    /** Nothing more arrives for this long, and nothing says the memo ended: take what there is. */
    private const val STALL_MS = 3 * 60_000L

    class Memo(val id: String, val file: File) {
        val open = AtomicInteger(0)
        @Volatile var received = 0L
        @Volatile var lastData = System.currentTimeMillis()
        @Volatile var endSeen = false
        @Volatile var bytes = -1L
        /** The watch kept it (a short memo): drop it. */
        @Volatile var dropped = false

        /** All the audio is here (or no more will come). */
        fun ended(): Boolean =
            open.get() == 0 && (endSeen || System.currentTimeMillis() - lastData > STALL_MS)

        /** Long enough to be the phone's to transcribe (or the watch said so). */
        fun ours(): Boolean = (endSeen && !dropped) || received >= MemoLink.PHONE_SECONDS * MemoLink.BYTES_PER_SECOND
    }

    private val memos = ConcurrentHashMap<String, Memo>()

    fun dir(context: Context) = File(context.filesDir, "watch-memos")

    fun get(context: Context, id: String): Memo = memos.getOrPut(id) { Memo(id, File(dir(context), "$id.pcm")) }

    fun forget(memo: Memo) {
        memos.remove(memo.id)
        memo.file.delete()
    }

    /** A channel from the watch: the live stream, or the whole file sent again. */
    fun receive(context: Context, channel: ChannelClient.Channel) {
        val path = channel.path
        val resend = path.startsWith(MemoLink.FILE_PREFIX)
        val id = MemoLink.safeId(path.substringAfterLast('/')).ifEmpty { return }
        val memo = get(context, id)
        memo.open.incrementAndGet()
        val client = Wearable.getChannelClient(context)
        Thread({
            val target = if (resend) File(memo.file.path + ".full") else memo.file
            try {
                target.parentFile?.mkdirs()
                Tasks.await(client.getInputStream(channel)).use { input ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            memo.lastData = System.currentTimeMillis()
                            if (!resend) memo.received += n
                        }
                    }
                }
                // The whole recording, of which the stream was the start: put it in its place.
                if (resend && target.length() >= memo.file.length()) {
                    if (!target.renameTo(memo.file)) Log.w(TAG, "could not replace ${memo.file}")
                    memo.received = memo.file.length()
                }
                Log.i(TAG, "$id: ${if (resend) "file" else "stream"} done, ${memo.file.length()} bytes")
            } catch (e: Exception) {
                Log.w(TAG, "$id: receiving broke", e)
            } finally {
                if (resend) target.delete()
                memo.lastData = System.currentTimeMillis()
                memo.open.decrementAndGet()
            }
        }, "rusidian-memo-in").start()
        if (!resend) WatchMemoService.start(context, id)
    }

    /** The watch's word at the end of a recording. */
    fun ended(context: Context, data: ByteArray) {
        val end = MemoLink.parseEnd(data) ?: return
        val memo = get(context, end.id)
        memo.bytes = end.bytes
        memo.dropped = !end.phone
        memo.endSeen = true
        Log.i(TAG, "${end.id}: ended, ${end.bytes} bytes, ${if (end.phone) "phone" else "watch"} keeps it")
        if (end.phone && !WatchMemoService.start(context, end.id)) {
            // Not allowed to start from the background: ask the user to.
            WatchMemoService.notifyTapToFinish(context, end.id)
        }
    }

    /** The note, the inbox items and what to tell the user. */
    fun save(context: Context, memo: Memo, text: String): Saved {
        val seconds = memo.file.length() / MemoLink.BYTES_PER_SECOND.toDouble()
        val start = MemoNote.startOf(memo.id) ?: LocalDateTime.now().minusSeconds(seconds.toLong())
        val items = Extractor.extract(text, start.toLocalDate(), start)
        val vault = BtSync.vault(context)
        var note = File(vault, MemoNote.path(start))
        var n = 2
        while (note.exists()) note = File(vault, MemoNote.path(start).removeSuffix(".md") + " ($n).md").also { n++ }
        note.parentFile?.mkdirs()
        val tmp = File(note.parentFile, ".${note.name}.tmp")
        tmp.writeText(MemoNote.render(start, seconds, text, items, memo.id), Charsets.UTF_8)
        if (!tmp.renameTo(note)) {
            tmp.delete()
            throw java.io.IOException("cannot write $note")
        }
        if (items.isNotEmpty()) saveToInbox(context, memo.id, ScheduleJson.build(items, memo.id, OffsetDateTime.now()))
        return Saved(note.relativeTo(vault).path.replace('\\', '/'), seconds, items.count { it.kind == com.rusidian.memo.Kind.EVENT }, items.count { it.kind == com.rusidian.memo.Kind.TASK }, MemoNote.claudePrompt(start, text))
    }

    data class Saved(val note: String, val seconds: Double, val events: Int, val tasks: Int, val prompt: String)
}

/** Wakes for the watch's memo stream and its end message, even with the app closed. */
class WatchMemoListener : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (Build.VERSION.SDK_INT < 33) return
        if (channel.path.startsWith(MemoLink.STREAM_PREFIX) || channel.path.startsWith(MemoLink.FILE_PREFIX)) {
            WatchMemos.receive(this, channel)
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (Build.VERSION.SDK_INT < 33) return
        if (event.path == MemoLink.END_PATH) WatchMemos.ended(this, event.data)
    }
}

/**
 * Opened from the watch when a memo starts (`rusidian://memo/<id>`), or from
 * the "tap to finish" notification: starts [WatchMemoService] from the front,
 * asks once for notifications, and closes without showing anything.
 */
class WatchMemoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 33) {
            finish()
            return
        }
        val id = intent?.data?.lastPathSegment?.let(MemoLink::safeId)?.takeIf { it.isNotEmpty() }
            ?: intent?.getStringExtra(WatchMemoService.EXTRA_ID)
        if (id != null) WatchMemoService.start(this, id)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        finish()
    }
}

/** Turns streamed memos into notes, one at a time, in the foreground. */
@RequiresApi(33)
class WatchMemoService : Service() {
    companion object {
        const val EXTRA_ID = "memo"
        private const val CHANNEL = "watch_memo"
        private const val ONGOING = 7401
        private const val TAG = "WatchMemo"

        /** False if Android would not let it start now (from the background). */
        fun start(context: Context, id: String): Boolean = try {
            context.startForegroundService(Intent(context, WatchMemoService::class.java).putExtra(EXTRA_ID, id))
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot start now", e)
            false
        }

        fun channel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "워치 녹음", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )

        fun notifyTapToFinish(context: Context, id: String) {
            channel(context)
            val tap = PendingIntent.getActivity(
                context, id.hashCode(),
                Intent(context, WatchMemoActivity::class.java).putExtra(EXTRA_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            notify(context, id.hashCode(), Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("워치 녹음을 받았어요")
                .setContentText("눌러서 글로 바꾸고 노트로 정리해요")
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build())
        }

        private fun notify(context: Context, id: Int, n: Notification) {
            runCatching { context.getSystemService(NotificationManager::class.java).notify(id, n) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<String>()
    private var current: WatchMemos.Memo? = null
    private var running: Transcriber.Running? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channel(this)
        val n = ongoing("워치 녹음을 받는 중", "녹음이 끝나면 글로 바꿔 노트로 정리해요")
        if (Build.VERSION.SDK_INT >= 35) {
            startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else {
            startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id != null && current?.id != id && id !in queue) queue.addLast(id)
        if (current == null) next()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running?.cancel()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun ongoing(title: String, text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(this))
            .build()

    private fun next() {
        val id = queue.removeFirstOrNull()
        if (id == null) {
            current = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val memo = WatchMemos.get(this, id)
        current = memo
        waitUntilOurs(memo)
    }

    /** A short memo stays the watch's; only start once it is clearly long (or handed over). */
    private fun waitUntilOurs(memo: WatchMemos.Memo) {
        if (current !== memo) return
        when {
            memo.dropped -> done(memo)
            memo.ours() -> transcribe(memo)
            memo.ended() && !memo.endSeen -> done(memo) // the watch went away before saying
            else -> main.postDelayed({ waitUntilOurs(memo) }, 2000)
        }
    }

    private fun transcribe(memo: WatchMemos.Memo) {
        Log.i(TAG, "${memo.id}: transcribing")
        update("워치 녹음을 글로 바꾸는 중", "녹음하는 동안 같이 바꿔요")
        running = Transcriber(this).transcribeLive(
            memo.file,
            ended = { memo.ended() || memo.dropped },
            onPartial = { text ->
                val minutes = (memo.received / MemoLink.BYTES_PER_SECOND) / 60
                update("워치 녹음을 글로 바꾸는 중", "${if (minutes > 0) "${minutes}분 분량 · " else ""}${text.takeLast(60)}")
            },
        ) { text, error ->
            running = null
            when {
                memo.dropped -> done(memo)
                text.isNullOrBlank() -> failed(memo, error ?: "말을 알아듣지 못했어요")
                else -> try {
                    finished(memo, WatchMemos.save(this, memo, text))
                } catch (e: Exception) {
                    Log.w(TAG, "${memo.id}: could not save", e)
                    failed(memo, "노트를 저장하지 못했어요: ${e.message}")
                    return@transcribeLive
                }
            }
        }
        // A memo the watch keeps after all stops here, not after its last piece.
        watchForDrop(memo)
    }

    private fun watchForDrop(memo: WatchMemos.Memo) {
        if (current !== memo || running == null) return
        if (memo.dropped) {
            running?.cancel()
            running = null
            done(memo)
            return
        }
        main.postDelayed({ watchForDrop(memo) }, 2000)
    }

    private fun update(title: String, text: String) = notify(this, ONGOING, ongoing(title, text))

    private fun finished(memo: WatchMemos.Memo, saved: WatchMemos.Saved) {
        val found = listOfNotNull(
            if (saved.events > 0) "일정 ${saved.events}" else null,
            if (saved.tasks > 0) "할 일 ${saved.tasks}" else null,
        ).joinToString(" · ").ifEmpty { "찾은 일정 없음" }
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, saved.prompt)
        val claude = "com.anthropic.claude"
        val toClaude = if (runCatching { packageManager.getPackageInfo(claude, 0) }.isSuccess) {
            share.setPackage(claude).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent.createChooser(share, "요약을 맡길 앱").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        notify(this, memo.id.hashCode(), Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("워치 녹음을 노트로 정리했어요")
            .setContentText("${MemoNote.duration(saved.seconds)} · $found · ${saved.note}")
            .setStyle(Notification.BigTextStyle().bigText("${MemoNote.duration(saved.seconds)} 녹음 · $found\n${saved.note}"))
            .setContentIntent(openApp(this))
            .addAction(Notification.Action.Builder(null, "Claude로 요약",
                PendingIntent.getActivity(this, memo.id.hashCode() + 1, toClaude, PendingIntent.FLAG_IMMUTABLE)).build())
            .setAutoCancel(true)
            .build())
        done(memo)
    }

    private fun failed(memo: WatchMemos.Memo, message: String) {
        Log.w(TAG, "${memo.id}: $message")
        // The audio stays (a later version can try again); the user hears why.
        notify(this, memo.id.hashCode(), Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("워치 녹음을 글로 바꾸지 못했어요")
            .setContentText(message)
            .setContentIntent(openApp(this))
            .setAutoCancel(true)
            .build())
        current = null
        next()
    }

    private fun done(memo: WatchMemos.Memo) {
        WatchMemos.forget(memo)
        current = null
        next()
    }
}

package com.rusidian.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.File

/**
 * Keeps a memo recording while the screen is off or another app is in front:
 * a foreground service of type microphone, with an ongoing notification whose
 * "끝내기" opens [MainActivity] to stop and transcribe. The recording lives
 * here, not in the activity, so it lasts until the user ends it (or
 * [Recorder.MAX_MS]).
 *
 * It also holds on while the memo is being turned into text ([hold]): the
 * speech recognizer counts as using the microphone, and the system refuses it
 * to an app in the background (ERROR_INSUFFICIENT_PERMISSIONS after a few
 * pieces once the screen goes off) unless such a service is running.
 */
class RecordingService : Service() {
    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIFICATION = 1
        private const val DONE = 2
        const val ACTION_STOP = "com.rusidian.wear.STOP"
        const val ACTION_SHOW = "com.rusidian.wear.SHOW"

        private val main = Handler(Looper.getMainLooper())
        private var recorder: Recorder? = null

        /** A recording that ended on its own (time limit) and is still to be transcribed. */
        var unread: Double? = null
            private set

        /** The screen's loudness dot, while it is up. */
        var onLevel: ((Float) -> Unit)? = null

        /** Held open while a recording is transcribed (see [hold]). */
        private var holding = false

        val isRecording: Boolean get() = recorder != null
        val elapsedMs: Long get() = recorder?.elapsedMs ?: 0

        fun file(context: Context) = File(context.cacheDir, "memo.pcm")

        /** The recording's audio on its way to the phone, if one was in reach. */
        var stream: PhoneStream? = null
            private set

        /** Starts recording now (throws with a message if the microphone won't open). */
        fun start(context: Context, memoId: String) {
            if (recorder != null) return
            unread = null
            // A recording that ended in an error never handed its stream over.
            stream?.cancel(file(context))
            val s = PhoneStream(context.applicationContext, memoId)
            val r = Recorder(file(context), { level -> onLevel?.invoke(level) }, s::write)
            r.start()
            recorder = r
            stream = s.also { it.start() }
            context.startForegroundService(Intent(context, RecordingService::class.java))
        }

        /** Ends the recording; returns its length in seconds (null if none was running). */
        fun stop(context: Context): Double? {
            val r = recorder ?: return unread.also { unread = null }
            recorder = null
            r.stop()
            context.stopService(Intent(context, RecordingService::class.java))
            return r.seconds()
        }

        /** Hands over the finished recording's stream, once. */
        fun takeStream(): PhoneStream? = stream.also { stream = null }

        /**
         * Keeps the service in the foreground while the memo is transcribed, so
         * the recognizer may go on with the screen off. Call while the app is in
         * front (a microphone service can't start from the background); false if
         * the system would not start it.
         */
        fun hold(context: Context): Boolean {
            if (recorder != null) return true
            holding = true
            return runCatching { context.startForegroundService(Intent(context, RecordingService::class.java)) }
                .onFailure { holding = false }
                .isSuccess
        }

        /** Transcription is over: let the service go. */
        fun release(context: Context) {
            if (!holding) return
            holding = false
            if (recorder == null) context.stopService(Intent(context, RecordingService::class.java))
        }

        /** Hands over a recording that ended at the time limit, once. */
        fun takeUnread(): Double? = unread.also { unread = null }
    }

    private var wake: PowerManager.WakeLock? = null

    private val limit = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            if (r.elapsedMs < Recorder.MAX_MS) {
                main.postDelayed(this, 5_000)
                return
            }
            recorder = null
            r.stop()
            unread = r.seconds()
            // A service may not open a screen from the background: leave a notification
            // instead; the screen picks the recording up when it opens (onResume).
            getSystemService(NotificationManager::class.java).notify(DONE, done())
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (recorder == null && !holding) {
            // Restarted by the system after the process died: nothing is recording any more.
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        // The recorder thread must keep reading with the screen off.
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rusidian:recording")
            .apply { acquire(Recorder.MAX_MS + 60_000) }
        main.removeCallbacks(limit)
        main.postDelayed(limit, 5_000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(limit)
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        // Killed some other way (not through stop()): keep what was recorded.
        recorder?.let {
            recorder = null
            it.stop()
            unread = it.seconds()
        }
        super.onDestroy()
    }

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).setAction(ACTION_SHOW),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun done(): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("녹음이 끝났어요")
            .setContentText("최대 길이가 되어 멈췄어요. 탭하면 글로 바꿔요")
            .setContentIntent(open())
            .setAutoCancel(true)
            .build()

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "녹음 중", NotificationManager.IMPORTANCE_LOW))
        nm.cancel(DONE)
        if (recorder == null) {
            return Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("글로 바꾸는 중")
                .setContentText("다 되면 찾은 일정을 보여 드려요")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(open())
                .build()
        }
        val open = open()
        val stop = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("녹음 중")
            .setContentText("끝내면 글로 바꿔 일정을 찾아요")
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis() - elapsedMs)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "끝내기", stop).build())
            .build()
    }
}

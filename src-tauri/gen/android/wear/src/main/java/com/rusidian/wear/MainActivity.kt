package com.rusidian.wear

import com.rusidian.memo.*
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognizerIntent
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * The whole watch app: one screen that records, transcribes, shows what it
 * found and sends it to the phone.
 *
 * Opening it starts recording at once, so with the side button's
 * double press set to this app (Galaxy Watch: 설정 → 고급 기능 → 버튼(키)
 * 사용자 지정 → 두 번 누르기 → Rusidian 메모) one double press starts a memo and
 * another one (or a tap) ends it.
 */
class MainActivity : Activity() {
    private enum class Stage { IDLE, RECORDING, TRANSCRIBING, REVIEW, SENDING, SENT, ERROR }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private var stage = Stage.IDLE

    private val pcm by lazy { RecordingService.file(this) }
    private var transcript = ""
    private var items: List<Extracted> = emptyList()
    private val picked = mutableSetOf<Int>()
    private var memoId: String? = null

    // Views of the current screen that change while it is up.
    private var timerView: TextView? = null
    private var dotView: View? = null
    private var liveText: TextView? = null
    private var statusView: TextView? = null

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        // Notifications may be refused: the recording then just has no "끝내기" there.
        val mic = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        if (mic >= 0 && grantResults.getOrNull(mic) == PackageManager.PERMISSION_GRANTED) startRecording()
        else showError("마이크 권한을 허용해야 녹음할 수 있어요")
    }

    /** The system's own voice input: for watches that can't read a recorded file. */
    @Deprecated("Activity result API of the platform; this app has no androidx activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VOICE) return
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (resultCode == RESULT_OK && !text.isNullOrBlank()) onText(text) else showError("말을 알아듣지 못했어요", voice = true)
    }

    private val ackListener = MessageClient.OnMessageReceivedListener { event ->
        val id = memoId ?: return@OnMessageReceivedListener
        if (event.path == Phone.ACK_PATH && String(event.data, Charsets.UTF_8) == id) {
            runOnUiThread { statusView?.text = "폰에 도착했어요 ✓\nRusidian을 열면 일정에 들어가요" }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (stage != Stage.RECORDING) return
            if (!RecordingService.isRecording) {
                // Ended at the time limit.
                RecordingService.takeUnread()?.let { finishedRecording(it) }
                return
            }
            val s = RecordingService.elapsedMs / 1000
            timerView?.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
            main.postDelayed(this, 250)
        }
    }

    private val autoClose = Runnable { if (stage == Stage.SENT) finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        if (!debugHook(intent)) arrive(intent)
    }

    /**
     * The app opened: by the side button (pressed twice), by the recording
     * notification, or by its "끝내기". The button starts a memo, or ends the
     * one that is recording.
     */
    private fun arrive(intent: Intent?) {
        val action = intent?.action
        if (RecordingService.isRecording) {
            if (action == RecordingService.ACTION_SHOW) showRecordingNow() else stopRecording()
            return
        }
        // Ended at the time limit while the screen was away.
        RecordingService.takeUnread()?.let {
            finishedRecording(it)
            return
        }
        when {
            // A notification of a recording that is already over.
            action == RecordingService.ACTION_STOP || action == RecordingService.ACTION_SHOW ->
                if (stage == Stage.IDLE) finish()
            stage == Stage.SENT || stage == Stage.ERROR || stage == Stage.IDLE || stage == Stage.RECORDING -> begin()
            else -> {}
        }
    }

    /**
     * Debug builds only, for testing on an emulator that has no Korean
     * microphone: `adb shell am start -n com.rusidian.app/com.rusidian.wear.MainActivity
     * --es debug_text "내일 오후 3시 치과"` skips the recognizer, and `--ez debug_record true`
     * records even where no recognizer can read the file, and `--ez debug_transcribe true`
     * reads the last recording (cache/memo.pcm) again. Release builds ignore them.
     */
    private fun debugHook(intent: Intent?): Boolean {
        if (intent == null || applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return false
        intent.getStringExtra("debug_text")?.let {
            if (RecordingService.isRecording) RecordingService.stop(this)
            onText(it)
            return true
        }
        if (intent.getBooleanExtra("debug_transcribe", false) && pcm.exists()) {
            transcribe(pcm.length() / (Recorder.RATE * 2.0))
            return true
        }
        if (intent.getBooleanExtra("debug_record", false)) {
            memoId = null
            startRecording()
            return true
        }
        return false
    }

    /** The side button pressed twice again while the app is open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!debugHook(intent)) arrive(intent)
    }

    override fun onResume() {
        super.onResume()
        Wearable.getMessageClient(this).addListener(ackListener)
        if (stage == Stage.RECORDING) main.post(tick)
    }

    override fun onPause() {
        Wearable.getMessageClient(this).removeListener(ackListener)
        super.onPause()
    }

    // No onStop: the recording goes on with the screen off (RecordingService).

    override fun onDestroy() {
        RecordingService.onLevel = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- flow -------------------------------------------------------------------

    private fun begin() {
        main.removeCallbacks(autoClose)
        memoId = null
        if (!Transcriber.canReadFiles(this)) {
            listenWithSystem()
            return
        }
        val wanted = listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null,
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) startRecording() else requestPermissions(wanted.toTypedArray(), REQ_MIC)
    }

    private fun listenWithSystem() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Transcriber.LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, Transcriber.LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "일정이나 할 일을 말하세요")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOICE)
        } catch (e: ActivityNotFoundException) {
            showError("이 워치에는 음성 인식이 없어요")
        }
    }

    /** Recording runs in [RecordingService] until it is ended, screen on or off. */
    private fun startRecording() {
        try {
            RecordingService.start(this, ScheduleJson.memoId(LocalDateTime.now()))
        } catch (e: Exception) {
            showError(e.message ?: "녹음을 시작하지 못했어요")
            return
        }
        buzz()
        showRecordingNow()
    }

    private fun showRecordingNow() {
        stage = Stage.RECORDING
        RecordingService.onLevel = { level ->
            dotView?.apply {
                alpha = 0.45f + 0.55f * level
                scaleX = 1f + 0.35f * level
                scaleY = 1f + 0.35f * level
            }
        }
        showRecording()
        main.removeCallbacks(tick)
        main.post(tick)
    }

    private fun stopRecording() {
        main.removeCallbacks(tick)
        RecordingService.onLevel = null
        val seconds = RecordingService.stop(this) ?: return
        buzz()
        finishedRecording(seconds)
    }

    private fun finishedRecording(seconds: Double) {
        val stream = RecordingService.takeStream()
        if (seconds < 0.8) {
            stream?.cancel(pcm)
            showError("녹음이 너무 짧아요")
            return
        }
        // A long memo (a meeting, feedback, a call) is the phone's to transcribe and note:
        // it already has most of the audio, and the watch's screen need not stay on.
        if (stream != null && !stream.broken && seconds >= MemoLink.PHONE_SECONDS) {
            handToPhone(stream, seconds)
            return
        }
        stream?.cancel(pcm)
        transcribe(seconds)
    }

    private fun handToPhone(stream: PhoneStream, seconds: Double) {
        stage = Stage.SENDING
        showMessage("폰으로 넘기는 중…", progress = true)
        stream.finish(pcm, phoneKeeps = true) { whole ->
            main.post {
                if (stage != Stage.SENDING) return@post
                if (whole) showPhoneHasIt(seconds)
                else transcribe(seconds) // the phone could not take it: do it here
            }
        }
    }

    private fun showPhoneHasIt(seconds: Double) {
        stage = Stage.SENT
        buzz()
        val minutes = (seconds / 60).toInt()
        screen {
            addView(label("✓", 34f, GREEN, bold = true))
            addView(label("폰이 받았어요", 16f, bold = true))
            addView(label(
                "${if (minutes > 0) "${minutes}분 " else ""}녹음을 폰에서 글로 바꾸고 노트·할 일·일정으로 정리해요",
                12f, GRAY,
            ).apply { setPadding(0, dp(6f), 0, 0) })
            addView(button("새 메모", CARD) { begin() })
        }
        main.postDelayed(autoClose, 12_000)
    }

    private fun transcribe(seconds: Double) {
        if (Build.VERSION.SDK_INT < 33) {
            listenWithSystem()
            return
        }
        stage = Stage.TRANSCRIBING
        showTranscribing()
        RecordingService.hold(this)
        // With the screen off the watch dozes and the recognizer stops mid-memo
        // (even a foreground service's wake lock is disabled), so keep it on.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Transcriber(this).transcribe(pcm, seconds, onPartial = { liveText?.text = "“$it”" }) { text, error ->
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            RecordingService.release(this)
            if (stage != Stage.TRANSCRIBING) return@transcribe
            if (text.isNullOrBlank()) showError(error ?: "말을 알아듣지 못했어요", voice = true) else onText(text)
        }
    }

    private fun onText(text: String) {
        transcript = text.trim()
        items = Extractor.extract(transcript, LocalDate.now(), LocalDateTime.now())
        picked.clear()
        picked.addAll(items.indices)
        showReview()
    }

    private fun register(chosen: List<Extracted>) {
        if (chosen.isEmpty()) return
        val id = ScheduleJson.memoId(LocalDateTime.now())
        memoId = id
        stage = Stage.SENDING
        showMessage("폰으로 보내는 중…", progress = true)
        Phone.send(this, id, ScheduleJson.build(chosen, id, OffsetDateTime.now())) { ok, error ->
            if (!ok) {
                showError("보내지 못했어요: ${error ?: "알 수 없는 오류"}")
                return@send
            }
            Phone.connected(this) { connected -> showSent(chosen.size, connected) }
        }
    }

    // ---- screens -----------------------------------------------------------------

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(24f).toFloat()
    }

    private fun button(text: String, color: Int, onClick: () -> Unit) = label(text, 15f, bold = true).apply {
        background = pill(color)
        setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6f) }
    }

    /** A centered column, inset for round screens; scrolls (also with the bezel) when long. */
    private fun screen(scroll: Boolean = false, build: LinearLayout.() -> Unit) {
        timerView = null; dotView = null; liveText = null; statusView = null
        val side = (resources.displayMetrics.widthPixels * 0.13f).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(side, dp(if (scroll) 28f else 12f), side, dp(if (scroll) 36f else 12f))
            build()
        }
        root.removeAllViews()
        if (scroll) {
            val sv = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                // Short content sits in the middle, away from the round screen's clipped edges.
                isFillViewport = true
                isFocusable = true
                isFocusableInTouchMode = true
                addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            root.addView(sv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            sv.requestFocus() // rotary bezel / crown scrolls the focused view
        } else {
            root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun showRecording() = screen {
        val dot = View(this@MainActivity).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED) }
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply { bottomMargin = dp(10f) }
        }
        dotView = dot
        addView(dot)
        addView(label("녹음 중 · 화면이 꺼져도 계속", 12f, GRAY))
        timerView = label("0:00", 30f, bold = true).also { addView(it) }
        // A button, not the whole screen: a long recording meets a sleeve or a palm.
        addView(button("끝내기", RED) { stopRecording() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8f) }
            setPadding(dp(28f), dp(10f), dp(28f), dp(10f))
        })
        addView(label("버튼 두 번으로도 끝나요", 11f, GRAY).apply { setPadding(0, dp(6f), 0, 0) })
    }

    private fun showTranscribing() = screen {
        addView(ProgressBar(this@MainActivity).apply { isIndeterminate = true })
        addView(label("글로 바꾸는 중…", 15f).apply { setPadding(0, dp(8f), 0, 0) })
        liveText = label("", 12f, GRAY).apply { maxLines = 4; setPadding(0, dp(6f), 0, 0) }.also { addView(it) }
    }

    private fun showMessage(text: String, progress: Boolean = false) = screen {
        if (progress) addView(ProgressBar(this@MainActivity).apply { isIndeterminate = true })
        addView(label(text, 15f).apply { setPadding(0, dp(8f), 0, 0) })
    }

    private val weekdays = "월화수목금토일"
    private val hm = DateTimeFormatter.ofPattern("HH:mm")

    private fun describe(e: Extracted): String {
        val day = e.date?.let { "${it.monthValue}/${it.dayOfMonth}(${weekdays[it.dayOfWeek.value - 1]})" }
        val time = e.start?.let { s -> s.format(hm) + (e.end?.let { "–" + it.format(hm) } ?: "") }
        val where = e.location?.let { " @$it" } ?: ""
        return when (e.kind) {
            Kind.EVENT -> "📅 ${listOfNotNull(day, time).joinToString(" ")}\n${e.title}$where"
            Kind.TASK -> "☑ ${e.title}$where" + (day?.let { "\n${listOfNotNull(it, time).joinToString(" ")}까지" } ?: "")
        }
    }

    private fun showReview() {
        stage = Stage.REVIEW
        // Dimmed while every card is struck out, so a tap that sends nothing is no surprise.
        var send: View? = null
        fun refresh() {
            send?.alpha = if (picked.isEmpty()) 0.35f else 1f
        }
        screen(scroll = true) {
            if (items.isEmpty()) {
                addView(label("일정을 찾지 못했어요", 15f, bold = true))
            } else {
                addView(label("찾은 일정·할 일 ${items.size}개", 14f, GRAY))
                addView(label("탭하면 빼기", 11f, GRAY))
            }
            items.forEachIndexed { i, e ->
                val card = label(describe(e), 14f).apply {
                    gravity = Gravity.START
                    background = pill(CARD)
                    setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6f) }
                }
                fun paint() {
                    val on = i in picked
                    card.alpha = if (on) 1f else 0.4f
                    card.paintFlags = if (on) card.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv() else card.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                }
                card.setOnClickListener {
                    if (!picked.remove(i)) picked.add(i)
                    paint()
                    refresh()
                }
                paint()
                addView(card)
            }
            addView(label("“$transcript”", 12f, GRAY).apply { setPadding(0, dp(10f), 0, dp(4f)) })
            if (items.isNotEmpty()) {
                send = button("등록", BLUE) { register(items.filterIndexed { i, _ -> i in picked }) }.also { addView(it) }
            } else {
                // Nothing recognized as a schedule: keep the memo as one to-do to look at later.
                addView(button("할 일로 등록", BLUE) {
                    val title = transcript.take(80)
                    register(listOf(Extracted(Kind.TASK, title, null, keywords = Extractor.keywords(transcript), confidence = 0.3)))
                })
            }
            addView(button("다시 녹음", CARD) { begin() })
        }
    }

    private fun showSent(count: Int, connected: Boolean) {
        stage = Stage.SENT
        buzz()
        screen {
            addView(label("✓", 34f, GREEN, bold = true))
            addView(label("${count}개 보냈어요", 16f, bold = true))
            statusView = label(
                if (connected) "폰에 전달하는 중…" else "폰과 연결되면 자동으로 전달돼요",
                12f, GRAY,
            ).apply { setPadding(0, dp(6f), 0, 0) }.also { addView(it) }
            addView(button("새 메모", CARD) { begin() })
        }
        main.postDelayed(autoClose, 12_000)
    }

    private fun showError(text: String, voice: Boolean = false) {
        stage = Stage.ERROR
        if (RecordingService.isRecording) RecordingService.stop(this)
        screen(scroll = true) {
            addView(label(text, 15f))
            addView(button("다시 녹음", BLUE) { begin() })
            if (voice) addView(button("직접 말하기", CARD) { listenWithSystem() })
            addView(button("닫기", CARD) { finish() })
        }
    }

    private fun buzz() {
        val v = getSystemService(Vibrator::class.java) ?: return
        runCatching { v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    private companion object {
        const val REQ_MIC = 1
        const val REQ_VOICE = 2
        val RED = Color.rgb(0xE5, 0x39, 0x35)
        val BLUE = Color.rgb(0x3D, 0x7B, 0xF0)
        val GREEN = Color.rgb(0x4C, 0xC3, 0x6A)
        val GRAY = Color.rgb(0xA8, 0xA8, 0xA8)
        val CARD = Color.rgb(0x26, 0x28, 0x2D)
    }
}

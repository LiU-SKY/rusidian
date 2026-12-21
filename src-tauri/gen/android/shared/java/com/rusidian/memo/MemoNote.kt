package com.rusidian.memo

import androidx.annotation.RequiresApi
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * A long memo from the watch (a meeting, feedback after a talk, a call) as a
 * vault note: when and how long, the to-dos and schedules found in it (they
 * also go to the received-schedules note, and from there to the calendar),
 * and the whole text. Written by the phone app (`WatchMemos.kt`).
 */
@RequiresApi(26)
object MemoNote {
    const val FOLDER = "녹음"
    private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm")
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    private val TITLE = DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm")
    private val DAY = DateTimeFormatter.ofPattern("M월 d일")
    private val ID_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    /** When the memo started, from its id ([ScheduleJson.memoId]); null if it isn't one. */
    fun startOf(memoId: String): LocalDateTime? =
        runCatching { LocalDateTime.parse(memoId.substring(1, 15), ID_STAMP) }.getOrNull()

    /** The note's path in the vault. */
    fun path(start: LocalDateTime): String = "$FOLDER/${start.format(FILE_STAMP)} 워치 녹음.md"

    fun duration(seconds: Double): String {
        val s = seconds.toLong().coerceAtLeast(1)
        return when {
            s < 60 -> "${s}초"
            s < 3600 -> "${s / 60}분" + if (s % 60 != 0L) " ${s % 60}초" else ""
            else -> "${s / 3600}시간" + if (s % 3600 / 60 != 0L) " ${s % 3600 / 60}분" else ""
        }
    }

    fun render(start: LocalDateTime, seconds: Double, text: String, items: List<Extracted>, memoId: String): String {
        val out = StringBuilder()
        out.append("---\n")
        out.append("created: ${start.format(ISO)}\n")
        out.append("source: rusidian-watch\n")
        out.append("memo: $memoId\n")
        out.append("duration: ${duration(seconds)}\n")
        out.append("tags: [녹음]\n")
        out.append("---\n\n")
        out.append("# 워치 녹음 · ${start.format(TITLE)}\n\n")
        out.append("${duration(seconds)} 녹음을 글로 바꿨어요.\n\n")

        val tasks = items.filter { it.kind == Kind.TASK }
        val events = items.filter { it.kind == Kind.EVENT }
        if (events.isNotEmpty()) {
            out.append("## 앞으로의 일정\n\n")
            for (e in events) out.append("- ${when_(e)}${e.title}${e.location?.let { " @$it" } ?: ""}\n")
            out.append("\n")
        }
        if (tasks.isNotEmpty()) {
            out.append("## 해야 할 일\n\n")
            for (t in tasks) out.append("- ${t.title}${t.date?.let { " (${it.format(DAY)}까지)" } ?: ""}\n")
            out.append("\n")
        }
        if (items.isNotEmpty()) {
            out.append("> 위 일정과 할 일은 [[일정/받은 일정]]에도 넣었어요.\n\n")
        }

        out.append("## 전문\n\n")
        for (p in paragraphs(text)) out.append(p).append("\n\n")
        return out.toString().trimEnd() + "\n"
    }

    private fun when_(e: Extracted): String {
        val day = e.date?.format(DAY) ?: return ""
        val time = e.start?.let { " ${"%02d:%02d".format(it.hour, it.minute)}" } ?: ""
        return "$day$time "
    }

    /** A few sentences to a paragraph, so a long transcript can be read. */
    fun paragraphs(text: String, sentences: Int = 4): List<String> {
        val parts = text.trim().split(Regex("(?<=[.?!])\\s+")).filter { it.isNotBlank() }
        if (parts.size <= 1) {
            // No punctuation from the recognizer: cut by length instead.
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return words.chunked(40).map { it.joinToString(" ") }.ifEmpty { listOf("") }
        }
        return parts.chunked(sentences).map { it.joinToString(" ") }
    }

    /** What the Claude app is asked when the user hands it the memo. */
    fun claudePrompt(start: LocalDateTime, text: String): String =
        "아래는 ${start.format(TITLE)}에 녹음한 내용을 글로 옮긴 거야. " +
            "중요한 내용을 요약하고, 결정된 것, 해야 할 일(누가·언제까지), 앞으로의 일정을 정리해 줘. " +
            "일정은 구글 캘린더에 등록해 줘.\n\n" + text
}

package com.rusidian.memo

import androidx.annotation.RequiresApi
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * Items in the format of docs/SCHEDULE_API.md (v1), as one JSON array per
 * memo. Plain string building: no JSON library is needed for this, and it
 * keeps the class testable on the JVM.
 */
@RequiresApi(26)
object ScheduleJson {
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    private val HM = DateTimeFormatter.ofPattern("HH:mm")
    private val REMIND = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    /** Events with a time get a reminder this long before. */
    private const val REMIND_BEFORE_MIN = 30L

    /** `w20261215101500a3f9`: unique per memo, valid as a Rusidian id. */
    fun memoId(at: LocalDateTime, random: Random = Random.Default): String =
        "w" + at.format(STAMP) + random.nextInt(0x10000).toString(16).padStart(4, '0')

    private fun q(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) {
            when {
                c == '"' -> b.append("\\\"")
                c == '\\' -> b.append("\\\\")
                c == '\n' -> b.append("\\n")
                c == '\r' -> b.append("\\r")
                c == '\t' -> b.append("\\t")
                c < ' ' -> b.append("\\u%04x".format(c.code))
                else -> b.append(c)
            }
        }
        return b.append('"').toString()
    }

    /** One line, no longer than [max] characters. */
    private fun line(s: String, max: Int) = s.replace(Regex("\\s+"), " ").trim().take(max)

    fun item(e: Extracted, id: String, memoId: String, created: OffsetDateTime): String {
        val f = mutableListOf(
            "\"v\":1",
            "\"id\":${q(id)}",
            "\"kind\":${q(if (e.kind == Kind.TASK) "task" else "event")}",
            "\"title\":${q(line(e.title, 200).ifEmpty { "음성 메모" })}",
        )
        e.date?.let { f += "\"date\":${q(it.toString())}" }
        if (e.date != null) {
            e.start?.let { f += "\"start\":${q(it.format(HM))}" }
            e.end?.let { f += "\"end\":${q(it.format(HM))}" }
            if (e.kind == Kind.EVENT && e.start != null) {
                f += "\"remind\":${q(e.date.atTime(e.start).minusMinutes(REMIND_BEFORE_MIN).format(REMIND))}"
            }
        }
        e.location?.let { f += "\"location\":${q(line(it, 200))}" }
        val kws = e.keywords.map { line(it, 40) }.filter { it.isNotEmpty() }.take(20)
        if (kws.isNotEmpty()) f += "\"keywords\":[${kws.joinToString(",") { q(it) }}]"
        f += "\"confidence\":${"%.2f".format(java.util.Locale.US, e.confidence.coerceIn(0.0, 1.0))}"
        f += "\"source\":{\"app\":\"rusidian-watch\",\"device\":\"galaxy-watch\",\"created\":${q(created.withNano(0).toString())},\"ref\":${q(memoId)}}"
        return "{" + f.joinToString(",") + "}"
    }

    fun build(items: List<Extracted>, memoId: String, created: OffsetDateTime): String =
        items.mapIndexed { i, e -> item(e, "$memoId-${i + 1}", memoId, created) }.joinToString(",", "[", "]")
}

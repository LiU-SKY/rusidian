package com.rusidian.wear

import com.rusidian.memo.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleJsonTest {
    private val created = OffsetDateTime.of(2026, 12, 15, 10, 0, 0, 0, ZoneOffset.ofHours(9))

    @Test
    fun memoIdIsAValidRusidianId() {
        val id = ScheduleJson.memoId(LocalDateTime.of(2026, 12, 15, 10, 0, 5), Random(1))
        assertTrue(id, Regex("^w20261215100005[0-9a-f]{4}$").matches(id))
    }

    @Test
    fun eventAndTask() {
        val items = Extractor.extract("내일 오후 3시에 치과 예약 있어 그리고 우유 사야 돼", LocalDate.of(2026, 12, 15))
        val json = ScheduleJson.build(items, "w1", created)
        assertEquals(
            "[{\"v\":1,\"id\":\"w1-1\",\"kind\":\"event\",\"title\":\"치과 예약\",\"date\":\"2026-12-16\",\"start\":\"15:00\"," +
                "\"remind\":\"2026-12-16T14:30\",\"keywords\":[\"치과\",\"예약\"],\"confidence\":0.95," +
                "\"source\":{\"app\":\"rusidian-watch\",\"device\":\"galaxy-watch\",\"created\":\"2026-12-15T10:00+09:00\",\"ref\":\"w1\"}}," +
                "{\"v\":1,\"id\":\"w1-2\",\"kind\":\"task\",\"title\":\"우유 사기\",\"keywords\":[\"우유\"],\"confidence\":0.60," +
                "\"source\":{\"app\":\"rusidian-watch\",\"device\":\"galaxy-watch\",\"created\":\"2026-12-15T10:00+09:00\",\"ref\":\"w1\"}}]",
            json,
        )
    }

    @Test
    fun escapes() {
        val e = Extracted(Kind.TASK, "따옴표 \" 와 \\ 백슬래시\n줄", null)
        assertTrue(ScheduleJson.item(e, "a", "m", created).contains("\"title\":\"따옴표 \\\" 와 \\\\ 백슬래시 줄\""))
    }
}

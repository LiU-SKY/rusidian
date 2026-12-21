package com.rusidian.wear

import com.rusidian.memo.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractorTest {
    /** A Tuesday. */
    private val today = LocalDate.of(2026, 12, 15)
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)

    private fun one(text: String): Extracted {
        val all = Extractor.extract(text, today, now)
        assertEquals("$text → $all", 1, all.size)
        return all[0]
    }

    private fun t(s: String) = LocalTime.parse(s)
    private fun d(s: String) = LocalDate.parse(s)

    @Test
    fun appointmentTomorrowAfternoon() {
        val e = one("내일 오후 3시에 치과 예약 있어")
        assertEquals(Kind.EVENT, e.kind)
        assertEquals("치과 예약", e.title)
        assertEquals(d("2026-12-16"), e.date)
        assertEquals(t("15:00"), e.start)
        assertTrue(e.confidence >= 0.6)
        assertEquals(listOf("치과", "예약"), e.keywords)
    }

    @Test
    fun deadlineTodo() {
        val e = one("금요일까지 보고서 제출해야 돼")
        assertEquals(Kind.TASK, e.kind)
        assertEquals("보고서 제출하기", e.title)
        assertEquals(d("2026-12-18"), e.date)
        assertNull(e.start)
        assertEquals(listOf("보고서"), e.keywords)
    }

    @Test
    fun todoWithoutDate() {
        val e = one("우유 사야 돼")
        assertEquals(Kind.TASK, e.kind)
        assertEquals("우유 사기", e.title)
        assertNull(e.date)
    }

    @Test
    fun nextWeekHalfPast() {
        val e = one("다음 주 월요일 10시 반에 팀 회의")
        assertEquals(Kind.EVENT, e.kind)
        assertEquals("팀 회의", e.title)
        assertEquals(d("2026-12-21"), e.date)
        assertEquals(t("10:30"), e.start)
    }

    @Test
    fun rangeAndPlace() {
        val e = one("12월 24일 저녁 7시부터 9시까지 강남역에서 친구 만나기")
        assertEquals(Kind.EVENT, e.kind)
        assertEquals("친구 만나기", e.title)
        assertEquals(d("2026-12-24"), e.date)
        assertEquals(t("19:00"), e.start)
        assertEquals(t("21:00"), e.end)
        assertEquals("강남역", e.location)
    }

    @Test
    fun smallTalkIsSkipped() {
        assertEquals(emptyList<Extracted>(), Extractor.extract("음 오늘 날씨 진짜 좋네", today, now))
    }

    @Test
    fun twoThingsInOneMemo() {
        val all = Extractor.extract("내일 3시에 회의 있고 그리고 엄마한테 전화해야 돼", today, now)
        assertEquals(all.toString(), 2, all.size)
        assertEquals(Kind.EVENT, all[0].kind)
        assertEquals("회의", all[0].title)
        assertEquals(t("15:00"), all[0].start)
        assertEquals(d("2026-12-16"), all[0].date)
        assertEquals(Kind.TASK, all[1].kind)
        assertEquals("엄마한테 전화하기", all[1].title)
        assertEquals(listOf("엄마"), all[1].keywords)
    }

    @Test
    fun monthAlreadyPassedMeansNextYear() {
        val e = one("1월 5일 시험")
        assertEquals(d("2027-01-05"), e.date)
        assertEquals("시험", e.title)
    }

    @Test
    fun daysLater() {
        val e = one("3일 뒤에 택배 보내야 해")
        assertEquals(Kind.TASK, e.kind)
        assertEquals("택배 보내기", e.title)
        assertEquals(d("2026-12-18"), e.date)
    }

    @Test
    fun numbersSaidAsWords() {
        val e = one("모레 두 시 삼십 분에 미팅")
        assertEquals(d("2026-12-17"), e.date)
        assertEquals(t("14:30"), e.start)
        assertEquals("미팅", e.title)
        assertEquals(d("2026-12-25"), one("십이월 이십오일에 가족 모임 있어").date)
    }

    @Test
    fun dontForget() {
        val e = one("잊지 말고 약 챙겨야 돼")
        assertEquals(Kind.TASK, e.kind)
        assertEquals("약 챙기기", e.title)
    }

    /** Found on the emulator: "X 잊지 말고 Y" is two to-dos, not one. */
    @Test
    fun dontForgetThenAnother() {
        val all = Extractor.extract("우유 사는 거 잊지 말고 모레까지 과제 내야 해", today, now)
        assertEquals("$all", 2, all.size)
        assertEquals(Kind.TASK, all[0].kind)
        assertEquals("우유 사기", all[0].title)
        assertNull(all[0].date)
        assertEquals(Kind.TASK, all[1].kind)
        assertEquals("과제 내기", all[1].title)
        assertEquals(d("2026-12-17"), all[1].date)
        assertEquals("빨래 널기", one("빨래 너는 거 까먹지 마").title)
        assertEquals("케이크 만들기", one("케이크 만드는 거 잊지 마").title)
    }

    @Test
    fun inAnHour() {
        val e = one("한 시간 뒤에 빨래 꺼내야 돼")
        assertEquals(Kind.TASK, e.kind)
        assertEquals(t("11:00"), e.start)
        assertEquals(d("2026-12-15"), e.date)
        assertEquals("빨래 꺼내기", e.title)
        // Found on the emulator: "예약" made this an appointment.
        val r = one("삼십 분 뒤에 회의실 예약 확인해야 돼")
        assertEquals(Kind.TASK, r.kind)
        assertEquals(t("10:30"), r.start)
        assertEquals("회의실 예약 확인하기", r.title)
    }

    @Test
    fun verbForms() {
        assertEquals("제출하기", Extractor.toGi("제출해"))
        assertEquals("가기", Extractor.toGi("가"))
        assertEquals("챙기기", Extractor.toGi("챙겨"))
        assertEquals("먹기", Extractor.toGi("먹어"))
        assertEquals("사오기", Extractor.toGi("사와"))
        assertEquals("보기", Extractor.toGi("봐"))
        assertEquals("쓰기", Extractor.toGi("써"))
    }

    @Test
    fun sinoNumbers() {
        assertEquals(25, Extractor.sino("이십오"))
        assertEquals(12, Extractor.sino("십이"))
        assertEquals(10, Extractor.sino("십"))
        assertEquals(3, Extractor.sino("삼"))
        assertNull(Extractor.sino("십십"))
    }
}

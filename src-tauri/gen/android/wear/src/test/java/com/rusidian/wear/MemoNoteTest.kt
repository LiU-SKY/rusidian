package com.rusidian.wear

import com.rusidian.memo.Extractor
import com.rusidian.memo.MemoLink
import com.rusidian.memo.MemoNote
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoNoteTest {
    private val start = LocalDateTime.of(2026, 12, 21, 15, 3, 28)

    @Test
    fun startComesFromTheMemoId() {
        assertEquals(start, MemoNote.startOf("w20261221150328a3f9"))
        assertNull(MemoNote.startOf("x"))
    }

    @Test
    fun pathAndDuration() {
        assertEquals("녹음/2026-12-21 15.03 워치 녹음.md", MemoNote.path(start))
        assertEquals("45초", MemoNote.duration(45.2))
        assertEquals("4분 48초", MemoNote.duration(288.0))
        assertEquals("10분", MemoNote.duration(600.0))
        assertEquals("1시간 5분", MemoNote.duration(3900.0))
    }

    @Test
    fun noteListsWhatWasFoundAndTheWholeText() {
        val text = "발표 잘 들었어요. 다음 주 금요일까지 보고서 제출하세요. 내일 오후 3시에 다시 회의해요."
        val items = Extractor.extract(text, start.toLocalDate(), start)
        val note = MemoNote.render(start, 600.0, text, items, "w20261221150328a3f9")
        assertTrue(note.startsWith("---\ncreated: 2026-12-21T15:03\n"))
        assertTrue(note, note.contains("# 워치 녹음 · 2026년 12월 21일 15:03"))
        assertTrue(note, note.contains("## 앞으로의 일정\n\n- 12월 22일 15:00 "))
        assertTrue(note, note.contains("## 해야 할 일\n\n- "))
        assertTrue(note, note.contains("[[일정/받은 일정]]"))
        assertTrue(note, note.contains("## 전문\n\n발표 잘 들었어요."))
    }

    @Test
    fun nothingFoundMeansJustTheText() {
        val note = MemoNote.render(start, 30.0, "그냥 생각나는 대로 말해 봤어요.", emptyList(), "w1")
        assertTrue(!note.contains("## 해야 할 일") && !note.contains("받은 일정"))
        assertTrue(note.endsWith("## 전문\n\n그냥 생각나는 대로 말해 봤어요.\n"))
    }

    @Test
    fun longTextWithoutPunctuationIsStillBrokenUp() {
        val words = (1..100).joinToString(" ") { "말$it" }
        assertEquals(3, MemoNote.paragraphs(words).size)
        val sentences = (1..9).joinToString(" ") { "문장 $it 이에요." }
        assertEquals(3, MemoNote.paragraphs(sentences).size)
    }

    @Test
    fun endMessageRoundTrips() {
        val end = MemoLink.parseEnd(MemoLink.endMessage("w20261221150328a3f9", 9_216_000, phone = true))!!
        assertEquals("w20261221150328a3f9", end.id)
        assertEquals(9_216_000L, end.bytes)
        assertTrue(end.phone)
        assertEquals(false, MemoLink.parseEnd(MemoLink.endMessage("w1", 10, phone = false))!!.phone)
        assertNull(MemoLink.parseEnd("../x 1 phone".toByteArray().copyOf(3)))
        assertEquals("x", MemoLink.parseEnd("../x 1 phone".toByteArray())!!.id)
    }
}

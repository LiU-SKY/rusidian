package com.rusidian.memo

import androidx.annotation.RequiresApi
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

enum class Kind { EVENT, TASK }

/** One schedule or to-do found in a spoken memo. */
@RequiresApi(26)
data class Extracted(
    val kind: Kind,
    val title: String,
    /** An event's day; a to-do's due day (may be absent). */
    val date: LocalDate?,
    val start: LocalTime? = null,
    val end: LocalTime? = null,
    val location: String? = null,
    val keywords: List<String> = emptyList(),
    /** 0..1: how sure the rules are (below 0.6 Rusidian tags it #확인필요). */
    val confidence: Double = 0.5,
    /** The part of the memo it came from (shown on the watch only). */
    val sentence: String = "",
)

/**
 * Korean speech → schedules and to-dos, by rules (no network, no model).
 *
 * The memo is cut into clauses ("그리고", "…있고", sentence ends). In each,
 * date words (오늘/내일/모레, 다음 주 금요일, 12월 24일, 3일 뒤 …), times
 * (오후 3시 반, 7시부터 9시까지, 15:30, 두 시 삼십 분 …) and a place ("…에서")
 * are taken out; what remains is the title. Obligations ("…해야 돼",
 * "잊지 말고") make a to-do, appointments (약속, 회의, 예약, 병원 …) or a
 * time make an event; a clause with neither is small talk and is skipped.
 */
@RequiresApi(26)
object Extractor {
    // ---- numbers said as words -------------------------------------------------

    private val NATIVE = mapOf(
        "한" to 1, "두" to 2, "세" to 3, "네" to 4, "다섯" to 5, "여섯" to 6,
        "일곱" to 7, "여덟" to 8, "아홉" to 9, "열" to 10, "열한" to 11, "열두" to 12,
    )
    private const val SINO_CHARS = "일이삼사오육칠팔구십"

    /** 이십오 → 25, 십이 → 12, 삼 → 3 (up to 99). */
    internal fun sino(word: String): Int? {
        if (word.isEmpty() || word.any { it !in SINO_CHARS }) return null
        val digit = { c: Char -> "일이삼사오육칠팔구".indexOf(c) + 1 }
        val ten = word.indexOf('십')
        if (ten < 0) return if (word.length == 1) digit(word[0]) else null
        if (word.count { it == '십' } > 1 || ten > 1) return null
        val tens = if (ten == 0) 1 else digit(word[0]).takeIf { it > 0 } ?: return null
        val rest = word.substring(ten + 1)
        val ones = when (rest.length) {
            0 -> 0
            1 -> digit(rest[0]).takeIf { it > 0 } ?: return null
            else -> return null
        }
        return tens * 10 + ones
    }

    private val SINO = "[$SINO_CHARS]{1,3}"
    private val NATIVE_HOUR = Regex("(?<![가-힣])(열두|열한|다섯|여섯|일곱|여덟|아홉|열|한|두|세|네)\\s*시(?=$|[\\s간반에부까쯤경정이0-9~-])")
    private val SINO_MINUTE = Regex("(\\d{1,2}\\s*시)\\s*($SINO)\\s*분")
    private val SINO_MONTH = Regex("(?<![가-힣])($SINO)\\s*월(?![요가-힣])")
    private val SINO_DAY = Regex("(\\d{1,2}\\s*월)\\s*($SINO)\\s*일")
    private val SINO_AFTER = Regex("(?<![가-힣])($SINO)\\s*(일|주|시간|분)\\s*(뒤|후|있다가)")

    /** Spoken numbers as digits, single spaces. */
    internal fun normalize(text: String): String {
        var t = text.replace(Regex("\\s+"), " ").trim()
        t = t.replace(Regex("(?<![가-힣])시월(?![가-힣])"), "10월").replace(Regex("(?<![가-힣])유월(?![가-힣])"), "6월")
        t = NATIVE_HOUR.replace(t) { "${NATIVE[it.groupValues[1]]}시" }
        t = SINO_MINUTE.replace(t) { m -> sino(m.groupValues[2])?.let { "${m.groupValues[1]} ${it}분" } ?: m.value }
        t = SINO_MONTH.replace(t) { m -> sino(m.groupValues[1])?.takeIf { it in 1..12 }?.let { "${it}월" } ?: m.value }
        t = SINO_DAY.replace(t) { m -> sino(m.groupValues[2])?.takeIf { it in 1..31 }?.let { "${m.groupValues[1]} ${it}일" } ?: m.value }
        t = SINO_AFTER.replace(t) { m -> sino(m.groupValues[1])?.let { "$it${m.groupValues[2]} ${m.groupValues[3]}" } ?: m.value }
        return t
    }

    // ---- clauses ------------------------------------------------------------------

    private val SPLIT = Regex(
        "[.!?。\\n]+" +
            "|\\s*,?\\s*(?<![가-힣])(?:그리고\\s*나서|그리고|그\\s*다음에?|그러고\\s*나서|아\\s*참|또)(?![가-힣])\\s*,?\\s*" +
            "|(?<=있고|이고|하고서|있구)\\s+" +
            // "우유 사는 거 잊지 말고 과제 내야 해": two to-dos. Only with something before
            // it, so "잊지 말고 약 챙겨" stays one.
            "|(?<=[가-힣]\\s(?:잊지|까먹지)\\s?말고)\\s+"
    )

    internal fun clauses(text: String): List<String> =
        text.split(SPLIT).map { it.trim(' ', ',') }.filter { it.isNotBlank() }

    // ---- dates ----------------------------------------------------------------------

    /** A particle after a date or time; 까지/안에/내로 make it a deadline. */
    private const val AFTER = "(\\s*(?:에는|에|까지는|까지|안에|내로|내에|부터|날|쯤에?|경에?|중에?|중으로)(?![가-힣]))?"
    private const val WD = "월화수목금토일"

    private class Found(val date: LocalDate, val deadline: Boolean, val sure: Boolean = true)

    private fun deadline(particle: String?) = particle != null && Regex("까지|안에|내로|내에|중으로").containsMatchIn(particle)

    private fun thisWeekMonday(today: LocalDate) = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    private fun weekOffset(word: String) = when (word.replace(" ", "")) {
        "다다음" -> 14L
        "다음", "담" -> 7L
        else -> 0L // 이번, 금, 요번
    }

    private fun safeDate(y: Int, m: Int, d: Int): LocalDate? = runCatching { LocalDate.of(y, m, d) }.getOrNull()

    private class DateRule(val regex: Regex, val make: (MatchResult, LocalDate) -> Found?)

    private val DATE_RULES = listOf(
        DateRule(Regex("(\\d{4})\\s*년\\s*(\\d{1,2})\\s*월\\s*(\\d{1,2})\\s*일$AFTER")) { m, _ ->
            val g = m.groupValues
            safeDate(g[1].toInt(), g[2].toInt(), g[3].toInt())?.let { Found(it, deadline(g[4])) }
        },
        DateRule(Regex("(\\d{1,2})\\s*월\\s*(\\d{1,2})\\s*일$AFTER")) { m, today ->
            val g = m.groupValues
            val d = safeDate(today.year, g[1].toInt(), g[2].toInt()) ?: return@DateRule null
            Found(if (d.isBefore(today)) d.plusYears(1) else d, deadline(g[3]))
        },
        DateRule(Regex("(?<![\\d:])(\\d{1,2})\\s*/\\s*(\\d{1,2})(?![\\d:])$AFTER")) { m, today ->
            val g = m.groupValues
            val d = safeDate(today.year, g[1].toInt(), g[2].toInt()) ?: return@DateRule null
            Found(if (d.isBefore(today)) d.plusYears(1) else d, deadline(g[3]))
        },
        DateRule(Regex("(다음|담|이번|요번)\\s*달\\s*(\\d{1,2})\\s*일$AFTER")) { m, today ->
            val g = m.groupValues
            val month = if (g[1] == "다음" || g[1] == "담") today.plusMonths(1) else today
            safeDate(month.year, month.monthValue, g[2].toInt())?.let { Found(it, deadline(g[3])) }
        },
        DateRule(Regex("(\\d{1,3})\\s*(일|주|달|개월)\\s*(?:뒤|후|있다가)$AFTER")) { m, today ->
            val n = m.groupValues[1].toLong()
            val d = when (m.groupValues[2]) {
                "일" -> today.plusDays(n)
                "주" -> today.plusWeeks(n)
                else -> today.plusMonths(n)
            }
            Found(d, deadline(m.groupValues[3]))
        },
        DateRule(Regex("(?<![가-힣])(내일\\s*모레|모레|글피|내일|낼|오늘)(?:은|도)?$AFTER")) { m, today ->
            val n = when (m.groupValues[1].replace(" ", "")) {
                "오늘" -> 0L
                "내일", "낼" -> 1L
                "내일모레", "모레" -> 2L
                else -> 3L // 글피
            }
            Found(today.plusDays(n), deadline(m.groupValues[2]))
        },
        DateRule(Regex("(다다음|다음|담|이번|요번|금)\\s*주\\s*(?:([$WD])요일|(주말))$AFTER")) { m, today ->
            val g = m.groupValues
            val idx = if (g[3].isNotEmpty()) 5 else WD.indexOf(g[2][0])
            Found(thisWeekMonday(today).plusDays(weekOffset(g[1]) + idx), deadline(g[4]))
        },
        DateRule(Regex("(다다음|다음|담|이번|요번)\\s*주(?:\\s*(?:중|안))?(까지|중으로|안에|내로)")) { m, today ->
            // "다음 주까지": by the end of that work week.
            Found(thisWeekMonday(today).plusDays(weekOffset(m.groupValues[1]) + 4), true, sure = false)
        },
        DateRule(Regex("(?<![가-힣])([$WD])요일$AFTER")) { m, today ->
            val dow = DayOfWeek.of(WD.indexOf(m.groupValues[1][0]) + 1)
            Found(today.with(TemporalAdjusters.next(dow)), deadline(m.groupValues[2]))
        },
        DateRule(Regex("(?<![가-힣])주말$AFTER")) { m, today ->
            val d = if (today.dayOfWeek >= DayOfWeek.SATURDAY) today else today.with(TemporalAdjusters.next(DayOfWeek.SATURDAY))
            Found(d, deadline(m.groupValues[1]))
        },
        DateRule(Regex("(?<![\\d가-힣])(\\d{1,2})\\s*일(?=$|\\s|에|까지|날|쯤|경|부터)$AFTER")) { m, today ->
            val day = m.groupValues[1].toInt()
            val d = safeDate(today.year, today.monthValue, day) ?: return@DateRule null
            Found(if (d.isBefore(today)) d.plusMonths(1).withDayOfMonth(minOf(day, d.plusMonths(1).lengthOfMonth())) else d, deadline(m.groupValues[2]), sure = false)
        },
    )

    // ---- times ----------------------------------------------------------------------

    private const val T = "(?:(오전|오후|아침|낮|점심|저녁|밤|새벽)\\s*)?(\\d{1,2})(?:\\s*시(?!간)\\s*(?:(\\d{1,2})\\s*분|(반))?|:(\\d{2}))"
    private val RANGE = Regex("$T\\s*(?:부터|에서|~|-)\\s*$T(?:\\s*까지)?$AFTER")
    private val SINGLE = Regex("$T(?:\\s*정각)?$AFTER")
    private val NOON = Regex("(?<![가-힣])(정오|자정)$AFTER")
    private val IN_DURATION = Regex("(\\d{1,3})\\s*(시간|분)\\s*(?:뒤|후|있다가)$AFTER")

    private class Clock(val time: LocalTime, val ambiguous: Boolean)

    private fun clock(meridiem: String?, hourText: String, minText: String?, half: Boolean, colon: String?): Clock? {
        var hour = hourText.toIntOrNull() ?: return null
        val minute = colon?.toIntOrNull() ?: minText?.toIntOrNull() ?: if (half) 30 else 0
        if (hour > 24 || minute > 59) return null
        var ambiguous = false
        when (meridiem) {
            "오후", "저녁" -> if (hour < 12) hour += 12
            "밤" -> if (hour in 6..11) hour += 12 else if (hour == 12) hour = 0
            "낮", "점심" -> if (hour in 1..6) hour += 12
            "오전", "아침", "새벽" -> if (hour == 12) hour = 0
            else -> if (colon == null) {
                // Said without 오전/오후: 1–6 o'clock is nearly always the afternoon.
                if (hour in 1..6) { hour += 12; ambiguous = true } else if (hour in 7..11) ambiguous = true
            }
        }
        if (hour == 24) hour = 0
        return Clock(LocalTime.of(hour, minute), ambiguous)
    }

    private fun MatchResult.clockAt(first: Int): Clock? {
        val g = groupValues
        val mer = g[first].ifEmpty { null }
        return clock(mer, g[first + 1], g[first + 2].ifEmpty { null }, g[first + 3].isNotEmpty(), g[first + 4].ifEmpty { null })
    }

    // ---- what kind of clause ----------------------------------------------------------

    private val OBLIGATION = Regex(
        "(\\S+?)야\\s*(?:돼요?|되는데|된다|됨|해요?|함|한다|하는데|하거든|하니까|겠다|겠어|겠네|지|할\\s*것)(?=\\s|$)" +
            "|(\\S+?해)야(?=\\s|$)|(\\S+?)야지(?=\\s|$)"
    )
    private val TASK_CUE = Regex(
        "(?:잊지|까먹지)\\s*(?:말|마)|챙기|할\\s*일|하기(?=\\s|$)|기억해|메모해|(?:하|보|가|사|먹|내|만나|치|쓰|읽|사오|보내|정리하)자(?=\\s|$)|해야|마감"
    )
    private val EVENT_CUE = Regex(
        "약속|회의|미팅|모임|예약|수업|강의|시험|발표|면접|진료|병원|치과|검진|상담|생일|결혼식|돌잔치|장례|행사|세미나|스터디|" +
            "출장|여행|만나|만남|데이트|회식|파티|공연|콘서트|경기|예배|미사|레슨|학원|운동|헬스|일정|기로\\s*했|있어|있음|있다|있대|있네|있고|잡혔|잡혀"
    )

    private val FILLERS = setOf(
        "음", "어", "아", "에", "그", "저", "저기", "그러니까", "일단", "혹시", "나", "내가", "나는", "난", "우리", "우리는",
        "꼭", "반드시", "좀", "그냥", "아마", "진짜", "정말", "이제", "그럼", "자", "뭐", "막",
    )

    /** 제출해 → 제출하기, 가 → 가기, 챙겨 → 챙기기, 먹어 → 먹기, 사와 → 사오기. */
    internal fun toGi(stem: String): String {
        if (stem.isEmpty()) return stem
        val last = stem.last()
        val rest = stem.dropLast(1)
        if (last !in '가'..'힣') return stem + "기"
        val code = last - '가'
        val ini = code / 588
        val med = (code % 588) / 28
        if (code % 28 != 0) return stem + "기"
        if (last == '해') return rest + "하기"
        if (ini == 11 && (med == 0 || med == 4) && rest.isNotEmpty()) return rest + "기" // 먹어, 받아
        val newMed = when {
            med == 9 -> 8 // ㅘ → ㅗ (봐 → 보)
            med == 14 -> 13 // ㅝ → ㅜ (줘 → 주)
            med == 6 -> 20 // ㅕ → ㅣ (챙겨 → 챙기)
            med == 10 -> 11 // ㅙ → ㅚ (돼 → 되)
            med == 4 && ini in setOf(1, 4, 10) -> 18 // 꺼, 떠, 써 → 끄, 뜨, 쓰
            else -> med
        }
        return rest + ('가' + ini * 588 + newMed * 28) + "기"
    }

    private val EVENT_END = Regex(
        "\\s*(?:(?<=\\S)[이가]\\s+)?(?:있어요?|있음|있다|있대|있네|있거든|있습니다|있고|있구|잡혔어요?|잡혔다|잡힘|잡혀\\s*있어요?)$"
    )
    private val COPULA_END = Regex("(?<=[가-힣]{2})(?:이야|예요|이에요|입니다|이다|이고|야|임)$")
    private val DECIDED = Regex("기로\\s*(?:했어요?|했다|함|했음|했거든|했고)$")
    private val LET_US = Regex("(하|보|가|사|먹|내|만나|치|쓰|읽|사오|보내|정리하)자$")
    private val FORGET = Regex("(?:잊지|까먹지)\\s*(?:말고|말기|마|말자|마라|말아야지|말\\s*것)")
    private val THE_THING = Regex("(?<=^|\\s)([가-힣]+?)는\\s*(?:거|것)$")
    /** Verbs that drop their ㄹ before 는: 너는 → 널다, 만드는 → 만들다, 거는 → 걸다. */
    private val RIEUL = mapOf("너" to "널", "드" to "들", "노" to "놀", "여" to "열", "파" to "팔", "거" to "걸")
    private val LEAD_PARTICLE =Regex("^(?:에는|에서|에|까지|부터|쯤|경|은|는|도)(?:\\s+|$)")
    private val PLACE = Regex("(?<![가-힣])([가-힣A-Za-z0-9]+?)\\s*(?:에서|에\\s*가서)(?=\\s|$)")
    private val PLACE_STOP = setOf("거기", "여기", "저기", "그거", "회의", "집에")

    // ---- keywords -----------------------------------------------------------------

    private val PARTICLES = listOf(
        "에서는", "에게서", "한테서", "으로는", "에서", "에게", "한테", "까지", "부터", "으로", "이랑", "하고", "처럼", "보다",
        "은", "는", "이", "가", "을", "를", "에", "의", "도", "로", "랑", "와", "과", "께",
    )
    private val STOP = FILLERS + setOf("것", "거", "때", "등", "수", "일", "날", "오늘", "내일", "모레", "주말", "이번", "다음", "하기", "있어")

    internal fun stripParticle(token: String): String {
        for (p in PARTICLES) {
            if (token.endsWith(p) && token.length - p.length >= 2) return token.dropLast(p.length)
        }
        return token
    }

    /** Content words, in order of first appearance, at most [max]. */
    fun keywords(text: String, max: Int = 5): List<String> =
        text.split(' ')
            .map { stripParticle(it.trim(',', '.', '?', '!', '~')) }
            .filter { it.length >= 2 && it !in STOP && it.any { c -> c in '가'..'힣' || c.isLetter() } && !it.all { c -> c.isDigit() } }
            .distinct()
            .take(max)

    // ---- one clause → one item ----------------------------------------------------------

    private class Work(var text: String) {
        /** Take the first match out of the text. */
        fun take(regex: Regex): MatchResult? {
            val m = regex.find(text) ?: return null
            text = (text.substring(0, m.range.first) + " " + text.substring(m.range.last + 1)).replace(Regex("\\s+"), " ").trim()
            return m
        }
    }

    private fun parseClause(clause: String, today: LocalDate, now: LocalDateTime): Extracted? {
        val w = Work(clause)
        var conf = 0.45

        // Times first: "3시에서 5시" must not read as a place, "15:30" not as a date.
        var start: LocalTime? = null
        var end: LocalTime? = null
        var ambiguous = false
        var timeDeadline = false
        var relativeDate: LocalDate? = null
        var inDuration = false
        w.take(IN_DURATION)?.let { m ->
            inDuration = true
            val n = m.groupValues[1].toLong()
            val at = if (m.groupValues[2] == "시간") now.plusHours(n) else now.plusMinutes(n)
            start = at.toLocalTime().withSecond(0).withNano(0)
            relativeDate = at.toLocalDate()
        }
        if (start == null) {
            w.take(RANGE)?.let { m ->
                val a = m.clockAt(1)
                var b = m.clockAt(6)
                if (a != null && b != null && m.groupValues[6].isEmpty()) {
                    // "저녁 7시부터 9시까지": the end shares the start's 오전/오후.
                    b = m.clockAt(6)?.let { raw ->
                        val inherit = clock(m.groupValues[1].ifEmpty { null }, m.groupValues[7], m.groupValues[8].ifEmpty { null }, m.groupValues[9].isNotEmpty(), m.groupValues[10].ifEmpty { null })
                        if (inherit != null && !inherit.time.isBefore(a.time)) inherit else raw
                    }
                }
                if (a != null) {
                    start = a.time
                    end = b?.time?.takeIf { it.isAfter(a.time) }
                    ambiguous = a.ambiguous && m.groupValues[1].isEmpty()
                }
            }
        }
        if (start == null) {
            w.take(SINGLE)?.let { m ->
                m.clockAt(1)?.let {
                    start = it.time
                    ambiguous = it.ambiguous
                    timeDeadline = deadline(m.groupValues[6])
                }
            }
        }
        if (start == null) {
            w.take(NOON)?.let { m -> start = if (m.groupValues[1] == "정오") LocalTime.NOON else LocalTime.MIDNIGHT }
        }

        var date: LocalDate? = relativeDate
        var dateDeadline = false
        var dateSure = true
        if (date == null) {
            for (rule in DATE_RULES) {
                val m = rule.regex.find(w.text) ?: continue
                val found = rule.make(m, today) ?: continue
                w.take(rule.regex)
                date = found.date
                dateDeadline = found.deadline
                dateSure = found.sure
                break
            }
        }
        // A deadline said after the time ("3시까지 내야 돼") is still a deadline.
        val due = dateDeadline || timeDeadline

        val location = w.take(PLACE)?.groupValues?.get(1)?.takeIf { it !in PLACE_STOP && it.length >= 2 }

        // Classify on what is left (dates and times are out of the way).
        val rest = w.text
        val obligation = OBLIGATION.find(rest)
        val isTask = obligation != null || TASK_CUE.containsMatchIn(rest) || due
        val isEvent = EVENT_CUE.containsMatchIn(rest) || start != null
        val kind = when {
            // "3시에 병원 가야 돼" is an appointment; "1시간 뒤에 빨래 꺼내야 돼" and
            // "30분 뒤에 예약 확인해야 돼" are to-dos (a reminder, not a meeting).
            isTask && (inDuration || !(EVENT_CUE.containsMatchIn(rest) && start != null && !due)) -> Kind.TASK
            isEvent && (date != null || start != null) -> Kind.EVENT
            isEvent && EVENT_CUE.containsMatchIn(rest) && Regex("약속|예약|회의|미팅|면접|시험").containsMatchIn(rest) -> Kind.EVENT
            else -> return null
        }
        if (kind == Kind.EVENT && date == null) {
            date = if (start != null && start.isBefore(now.toLocalTime())) today.plusDays(1) else today
            conf -= 0.1
        }

        // ---- the title -----------------------------------------------------------------
        var title = rest
        title = FORGET.replace(title, " ").trim()
        // "우유 사는 거" → "우유 사기", "빨래 너는 거" → "빨래 널기".
        THE_THING.find(title)?.let { m ->
            val stem = m.groupValues[1]
            val fixed = RIEUL.entries.firstOrNull { stem.endsWith(it.key) }?.let { stem.dropLast(1) + it.value } ?: stem
            title = title.substring(0, m.range.first) + fixed + "기"
        }
        OBLIGATION.find(title)?.let { m ->
            val stem = (m.groups[1] ?: m.groups[2] ?: m.groups[3])!!.value
            title = title.substring(0, m.range.first) + toGi(stem)
        }
        title = DECIDED.replace(title.trim(), "기")
        LET_US.find(title.trim())?.let { m ->
            if (m.range.last == title.trim().length - 1) title = title.trim().dropLast(1) + "기"
        }
        title = EVENT_END.replace(title.trim(), "")
        title = COPULA_END.replace(title.trim(), "")
        val words = title.split(' ').filter { it.isNotBlank() }.toMutableList()
        while (words.isNotEmpty() && (words.first() in FILLERS || LEAD_PARTICLE.matches(words.first()))) words.removeAt(0)
        while (words.isNotEmpty() && words.last() in FILLERS) words.removeAt(words.size - 1)
        title = words.joinToString(" ").replace(LEAD_PARTICLE, "").trim(' ', ',', '.')
        if (title.length < 2) {
            title = keywords(clause, 3).joinToString(" ").ifEmpty { clause.take(40) }
            conf -= 0.2
        }

        // ---- how sure -----------------------------------------------------------------
        if (date != null) conf += if (dateSure) 0.2 else 0.1
        if (start != null) conf += if (ambiguous) 0.05 else 0.15
        if (obligation != null || EVENT_CUE.containsMatchIn(rest)) conf += 0.15
        if (kind == Kind.EVENT && start == null) conf -= 0.05

        val kws = keywords(listOfNotNull(location, title).joinToString(" "))
            .filterNot { kind == Kind.TASK && it.endsWith("기") && title.endsWith(it) }
        return Extracted(
            kind = kind,
            title = title.take(200),
            date = date,
            start = start,
            end = end,
            location = location,
            keywords = kws,
            confidence = conf.coerceIn(0.2, 0.95),
            sentence = clause,
        )
    }

    /** Every schedule and to-do in [text], in the order they were said. */
    fun extract(text: String, today: LocalDate, now: LocalDateTime = today.atTime(LocalTime.NOON)): List<Extracted> =
        clauses(normalize(text)).mapNotNull { parseClause(it, today, now) }
}

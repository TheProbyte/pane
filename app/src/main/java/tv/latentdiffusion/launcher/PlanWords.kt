package tv.latentdiffusion.launcher

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/**
 * Plans the way you'd say them: "dinner friday 7pm", "dentist jan 5 at 10 for 2 hours", "movie tomorrow night".
 * Finds the day, the time and how long, and what's left is what it's called. No Android in here.
 */
object PlanWords {

    /** [time] is null for all day. [said]: whether a day or time was really in the words. */
    class Found(val title: String, val day: LocalDate, val time: LocalTime?, val minutes: Int, val said: Boolean)

    private const val DAYS = "mon(?:day)?|tue(?:s|sday)?|wed(?:nesday)?|thu(?:r|rs|rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?"
    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private const val END = "(?![\\w.])"

    private val LENGTH = Regex("\\bfor\\s+(\\d+(?:\\.\\d+)?|an?|half\\s+an)\\s*(hours?|hrs?|h|minutes?|mins?|m)$END")
    private val SPAN = Regex("(?:\\b(?:from|at)\\s+)?\\b(\\d{1,2})(?::(\\d\\d))?\\s*(am|pm|a|p)?\\s*(?:-|–|to|until|till)\\s*(\\d{1,2})(?::(\\d\\d))?\\s*(am|pm|a|p)$END")
    private val CLOCK = Regex("(?:\\bat\\s+|@\\s*)?\\b(\\d{1,2})(?::(\\d\\d))?\\s*(am|pm)$END")
    private val AT = Regex("(?:\\bat\\s+|@\\s*)(\\d{1,2})(?::(\\d\\d))?$END(?!\\s*(?:am|pm|people|of|%))")
    private val COLON = Regex("\\b(\\d{1,2}):(\\d\\d)$END")
    private val AFTER_DAY = Regex("\\b($DAYS|today|tonight|tomorrow|tmrw|tmr)\\s+(\\d{1,2})\\s*$")
    private val NAMED = Regex("(?:\\bat\\s+)?\\b(noon|midnight|midday)$END")

    private val NEAR = Regex("\\b(?:on\\s+)?(today|tonight|tomorrow|tmrw|tmr)$END(?:\\s+(morning|afternoon|evening|night)$END)?")
    private val PART = Regex("\\bthis\\s+(morning|afternoon|evening)$END")
    private val WEEKDAY = Regex("\\b(?:on\\s+)?(?:(this|next)\\s+)?($DAYS)$END(?:\\s+(morning|afternoon|evening|night)$END)?")
    private val MONTH_DAY = Regex("\\b(?:on\\s+)?($MONTHS)\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?$END(?:,?\\s+(\\d{4})$END)?")
    private val DAY_MONTH = Regex("\\b(?:on\\s+)?(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?($MONTHS)$END(?:,?\\s+(\\d{4})$END)?")
    private val SLASH = Regex("\\b(?:on\\s+)?(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}|\\d\\d))?$END(?!/)")
    private val ON_THE = Regex("\\bon\\s+the\\s+(\\d{1,2})(?:st|nd|rd|th)$END")
    private val IN_DAYS = Regex("\\bin\\s+(\\d{1,2}|an?|two|three)\\s+(days?|weeks?)$END")

    /** A plan in [text], or null if there's nothing to call it. [base]: the day it's for when the words don't say. */
    fun read(text: String, base: LocalDate? = null, today: LocalDate = LocalDate.now(), now: LocalTime = LocalTime.now()): Found? {
        var rest = " $text "
        // Cuts what matched out of the words, and gives its groups.
        fun take(r: Regex): List<String>? {
            val m = r.find(rest.lowercase(Locale.ROOT)) ?: return null
            rest = rest.substring(0, m.range.first) + " " + rest.substring(m.range.last + 1)
            return m.groupValues
        }

        val late = Regex("\\b(dinner|drinks|party|movie|show|concert|game|date|supper|bar)\\b").containsMatchIn(rest.lowercase(Locale.ROOT))
        var minutes = 60
        var time: LocalTime? = null
        var sure = false // am or pm was said, or a 24 hour time
        var day: LocalDate? = null
        var part = ""

        take(LENGTH)?.let { g ->
            val n = when { g[1].startsWith("half") -> 0.5; g[1].startsWith("a") -> 1.0; else -> g[1].toDoubleOrNull() ?: 1.0 }
            minutes = (if (g[2].startsWith("h")) n * 60 else n).toInt().coerceIn(5, 24 * 60)
        }
        val before = rest
        val span = take(SPAN)
        if (span != null) {
            val to = clock(span[4], span[5], span[6])
            var from = clock(span[1], span[2], span[3].ifEmpty { span[6] })
            // "11-1pm" starts in the morning.
            if (from != null && to != null && span[3].isEmpty() && !from.isBefore(to)) from = clock(span[1], span[2], "am")
            if (from != null && to != null) {
                time = from
                sure = true
                minutes = ((to.toSecondOfDay() - from.toSecondOfDay()) / 60).let { if (it <= 0) it + 24 * 60 else it }
            } else rest = before
        }
        if (time == null) take(CLOCK)?.let { g -> clock(g[1], g[2], g[3])?.let { time = it; sure = true } }
        if (time == null) take(NAMED)?.let { g -> time = if (g[1] == "midnight") LocalTime.MIDNIGHT else LocalTime.NOON; sure = true }
        if (time == null) (take(AT) ?: take(COLON))?.let { g ->
            time = clock(g[1], g[2], "")
            sure = (g[1].toIntOrNull() ?: 0) !in 1..12
        }
        // "dinner friday 7": a bare number at the end, right after the day, is the time.
        if (time == null) AFTER_DAY.find(rest.lowercase(Locale.ROOT))?.let { m ->
            clock(m.groupValues[2], "", "")?.let { t ->
                time = t
                sure = t.hour !in 1..12
                rest = rest.substring(0, m.groups[2]!!.range.first)
            }
        }

        take(NEAR)?.let { g ->
            day = if (g[1].startsWith("tod") || g[1].startsWith("ton")) today else today.plusDays(1)
            part = if (g[1] == "tonight") "night" else g[2]
        }
        if (day == null) take(PART)?.let { g -> day = today; part = g[1] }
        if (day == null) (take(MONTH_DAY)?.let { g -> date(monthOf(g[1]), g[2], g[3], today) }
            ?: take(DAY_MONTH)?.let { g -> date(monthOf(g[2]), g[1], g[3], today) }
            ?: take(SLASH)?.let { g -> date(g[1].toInt(), g[2], g[3], today) })?.let { day = it }
        if (day == null) take(ON_THE)?.let { g ->
            val n = g[1].toInt()
            var m = today
            if (n < today.dayOfMonth) m = today.plusMonths(1)
            if (n in 1..m.lengthOfMonth()) day = m.withDayOfMonth(n)
        }
        if (day == null) take(IN_DAYS)?.let { g ->
            val n = when (g[1]) { "a", "an" -> 1; "two" -> 2; "three" -> 3; else -> g[1].toInt() }
            day = today.plusDays(if (g[2].startsWith("w")) n * 7L else n.toLong())
        }
        val sunny = time == null && Regex("^\\s*(?:sun|sat|mon|wed)\\s", RegexOption.IGNORE_CASE).containsMatchIn(rest) // "sun cream" isn't Sunday
        if (day == null && !sunny) take(WEEKDAY)?.let { g ->
            val want = DayOfWeek.entries.first { it.name.lowercase(Locale.ROOT).startsWith(g[2].take(3)) }
            var on = today.plusDays(((want.value - today.dayOfWeek.value + 7) % 7).toLong())
            part = g[3]
            if (g[1] == "next") {
                // Next Friday, said on a Wednesday, is the one in next week.
                if (on == today) on = on.plusDays(7)
                else if (on.dayOfWeek.value > today.dayOfWeek.value) on = on.plusDays(7)
            } else if (on == today && time?.let { settle(it, sure, part, late).isBefore(now) } == true) on = on.plusDays(7)
            day = on
        }

        val said = day != null || time != null
        if (time != null) time = settle(time!!, sure, part, late)
        else if (part.isNotEmpty()) time = when (part) {
            "morning" -> LocalTime.of(9, 0)
            "afternoon" -> LocalTime.of(14, 0)
            "evening" -> LocalTime.of(18, 0)
            else -> LocalTime.of(19, 0)
        }
        // A time gone by today, with no day said, is tomorrow's.
        val on = day ?: base ?: if (time != null && time!!.isBefore(now)) today.plusDays(1) else today

        var name = rest.replace(Regex("\\s+"), " ").trim()
        name = name.replace(Regex("^(?:add|schedule|new event|event|plan|calendar)\\b[:\\s]*", RegexOption.IGNORE_CASE), "")
        name = name.replace(Regex("(?:^|\\s)(?:on|at|from|for|the|,|-|@)$", RegexOption.IGNORE_CASE), "").trim(' ', ',', '-', '.')
        if (name.count { it.isLetter() } < 2) return null
        return Found(name.replaceFirstChar { it.uppercase() }, on, time, minutes, said)
    }

    /** 7 without am or pm: the evening's, unless it sounds like the morning. */
    private fun settle(t: LocalTime, sure: Boolean, part: String, late: Boolean): LocalTime {
        if (sure || t.hour !in 1..11) return t
        val pm = when (part) {
            "morning" -> false
            "afternoon", "evening", "night" -> true
            else -> t.hour in 1..6 || late
        }
        return if (pm) t.plusHours(12) else t
    }

    private fun clock(h: String, m: String, half: String): LocalTime? {
        var hour = h.toIntOrNull() ?: return null
        val min = if (m.isEmpty()) 0 else m.toIntOrNull() ?: return null
        if (min > 59) return null
        if (half.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (half.startsWith("p")) 12 else 0
        }
        return if (hour in 0..23) LocalTime.of(hour, min) else null
    }

    private fun monthOf(s: String) = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec").indexOf(s.take(3)) + 1

    /** The next time that date comes round, unless a year was said. */
    private fun date(month: Int, dayOfMonth: String, year: String, today: LocalDate): LocalDate? = try {
        val n = dayOfMonth.toInt()
        if (year.isNotEmpty()) LocalDate.of(year.toInt().let { if (it < 100) it + 2000 else it }, month, n)
        else LocalDate.of(today.year, month, n).let { if (it.isBefore(today)) it.plusYears(1) else it }
    } catch (e: Exception) { null }

    /** "note buy milk", "remember to call the bank": what to keep, or null. */
    fun note(text: String): String? =
        Regex("^\\s*(?:note|notes|remember|jot|jot down|write down)(?:\\s+(?:to|that)\\b)?[:\\s]\\s*(\\S.*)$", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim()?.replaceFirstChar { it.uppercase() }?.takeIf { it.length >= 2 }

    /** "call mom", "text sam running late": (true to text, who and maybe what to say), or null. */
    fun reach(text: String): Pair<Boolean, String>? {
        val m = Regex("^\\s*(call|phone|ring|dial|text|message|msg|sms)\\s+(\\S.*)$", RegexOption.IGNORE_CASE).find(text) ?: return null
        val texting = m.groupValues[1].lowercase(Locale.ROOT) in setOf("text", "message", "msg", "sms")
        return texting to m.groupValues[2].trim()
    }
}

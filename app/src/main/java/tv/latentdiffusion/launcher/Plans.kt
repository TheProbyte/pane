package tv.latentdiffusion.launcher

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Putting a plan on the phone's calendar from home: "+ Add something" on the calendar pane (a card to type it in,
 * the way you'd say it), and search ("dinner friday 7pm"). It goes in the calendar you picked last, with a
 * reminder 30 minutes before when it has a time, and the pill's Undo takes it back out.
 */
class Plans(
    private val ctx: Context,
    private val store: Store,
    private val ask: Ask,
    private val pill: (String, (() -> Unit)?) -> Unit,
    /** Asks Android for the calendar; what was being added carries on once it's allowed. */
    private val askPermission: () -> Unit,
    /** Something was added (that day) or taken out (null). */
    private val changed: (LocalDate?) -> Unit,
) {
    private class Cal(val id: Long, val name: String, val account: String, val color: Int)

    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val main = Handler(Looper.getMainLooper())
    private var waiting: (() -> Unit)? = null

    private fun allowed() = ctx.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun whenAllowed(then: () -> Unit) {
        if (allowed()) then() else { waiting = then; askPermission() }
    }

    fun permissionAnswered() {
        val w = waiting
        waiting = null
        if (allowed()) w?.invoke() else pill("Adding plans needs calendar access.", null)
    }

    /** "Friday, 7 PM", "Jan 5, all day". */
    fun whenWords(f: PlanWords.Found): String {
        val today = LocalDate.now()
        val away = today.until(f.day, java.time.temporal.ChronoUnit.DAYS)
        val day = when {
            away == 0L -> "Today"
            away == 1L -> "Tomorrow"
            away in 2..6 -> f.day.format(DateTimeFormatter.ofPattern("EEEE", Locale.getDefault()))
            f.day.year == today.year || away in 0..180 -> f.day.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
            else -> f.day.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.getDefault()))
        }
        val t = f.time ?: return "$day, all day"
        return if (f.minutes == 60) "$day, ${clock(t)}" else "$day, ${clock(t)} to ${clock(t.plusMinutes(f.minutes.toLong()))}"
    }

    private fun clock(t: LocalTime): String = when {
        android.text.format.DateFormat.is24HourFormat(ctx) -> t.format(DateTimeFormatter.ofPattern("H:mm"))
        t.minute == 0 -> t.format(DateTimeFormatter.ofPattern("h a", Locale.getDefault()))
        else -> t.format(DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault()))
    }

    // ---------------------------------------------------------------- adding

    /** Straight in, from search. */
    fun add(f: PlanWords.Found) = whenAllowed { put(f, null) }

    private fun put(f: PlanWords.Found, calId: Long?) {
        WORKER.execute {
            val cals = calendars()
            val cal = cals.firstOrNull { it.id == calId } ?: chosen(cals)
            val id = if (cal == null) null else insert(f, cal.id)
            main.post {
                if (id == null) {
                    // No calendar here to write in: the calendar app takes it from here.
                    openApp(f)
                    return@post
                }
                changed(f.day)
                val name = if (f.title.length > 20) f.title.take(19).trimEnd() + "…" else f.title
                pill("$name: ${whenWords(f)}") {
                    WORKER.execute {
                        try { ctx.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null) } catch (e: Exception) { }
                        main.post { changed(null) }
                    }
                }
            }
        }
    }

    private fun insert(f: PlanWords.Found, calId: Long): Long? = try {
        val v = ContentValues()
        v.put(CalendarContract.Events.CALENDAR_ID, calId)
        v.put(CalendarContract.Events.TITLE, f.title)
        val t = f.time
        if (t == null) {
            // All day is kept as midnight to midnight in UTC, whatever zone you're in.
            v.put(CalendarContract.Events.ALL_DAY, 1)
            v.put(CalendarContract.Events.DTSTART, f.day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            v.put(CalendarContract.Events.DTEND, f.day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            v.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
        } else {
            val from = f.day.atTime(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            v.put(CalendarContract.Events.DTSTART, from)
            v.put(CalendarContract.Events.DTEND, from + f.minutes * 60_000L)
            v.put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
        }
        val id = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)?.let { ContentUris.parseId(it) }
        if (id != null && t != null) try {
            ctx.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, id)
                put(CalendarContract.Reminders.MINUTES, 30)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
        } catch (e: Exception) { }
        id
    } catch (e: Exception) { null }

    /** The calendars on this phone you can write in, your own main one first. */
    private fun calendars(): List<Cal> {
        val out = ArrayList<Pair<Int, Cal>>()
        try {
            ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(
                CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.CALENDAR_COLOR, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.OWNER_ACCOUNT,
            ), "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR} AND ${CalendarContract.Calendars.VISIBLE} = 1",
                null, null)?.use { c ->
                while (c.moveToNext()) {
                    val account = c.getString(2) ?: ""
                    val mine = c.getInt(4) != 0 || c.getString(5) == account
                    out.add((if (mine) 0 else 1) to Cal(c.getLong(0), c.getString(1)?.takeIf { it.isNotBlank() } ?: account, account, c.getInt(3) or 0xFF000000.toInt()))
                }
            }
        } catch (e: Exception) { }
        return out.sortedBy { it.first }.map { it.second }
    }

    private fun chosen(cals: List<Cal>): Cal? = cals.firstOrNull { it.id == store.addCalendar } ?: cals.firstOrNull()

    /** The calendar app's own page for a new event, filled in. */
    private fun openApp(f: PlanWords.Found) {
        val zone = ZoneId.systemDefault()
        val from = f.day.atTime(f.time ?: LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        try {
            ctx.startActivity(Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, f.title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, from)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, from + f.minutes * 60_000L)
                .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, f.time == null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { pill("No calendar app to add it with.", null) }
    }

    // ---------------------------------------------------------------- the card

    /** A card for [day]: type the plan, see when it lands as you type, pick the calendar. */
    fun card(day: LocalDate) = whenAllowed { WORKER.execute { val cals = calendars(); main.post { build(day, cals) } } }

    /** Screenshots only: the card with two made-up calendars and a plan typed. */
    internal fun debugCard(day: LocalDate) {
        build(day, listOf(Cal(-7L, "Personal", "", 0), Cal(-8L, "Church", "", 0)), "Setup at 8am for 2 hours")
    }

    private fun build(day: LocalDate, cals: List<Cal>, typed: String = "") {
        var cal = chosen(cals)?.id
        val field = ask.field("Dinner at 7", typed)
        val whenLine = ask.words("")
        val dayWord = day.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault()))
        fun found() = PlanWords.read(field.text.toString(), base = day)
        fun paint() {
            val f = found()
            whenLine.text = if (f == null) "Say a time with it, or leave it out for all day." else whenWords(f)
            whenLine.setTextColor(if (f == null) Retro.DIM else Retro.RING[1])
        }
        fun keep(): Boolean {
            val f = found() ?: return false
            put(f, cal)
            return true
        }
        ask.show(dayWord, buttons = listOf(
            Ask.Button("More options") { openApp(found() ?: PlanWords.Found(field.text.toString().trim(), day, LocalTime.of(9, 0), 60, false)); true },
            Ask.Button("Add", main = true) { keep() },
        )) { box ->
            ask.add(box, field, 6)
            ask.add(box, whenLine, 10)
            if (cals.size > 1) ask.add(box, calendarRow(cals, { cal }) { cal = it }, 12)
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) = paint()
        })
        field.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { if (keep()) ask.hide(); true } else false }
        paint()
        ask.type(field)
    }

    /** Your calendars as pills, the one it goes in lit; the pick is kept for next time. */
    private fun calendarRow(cals: List<Cal>, now: () -> Long?, pick: (Long) -> Unit): HorizontalScrollView {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val pills = ArrayList<Pair<Long, TextView>>()
        fun paint() {
            for ((id, t) in pills) if (id == now()) Lens.main(t) else Lens.plain(t)
        }
        for (c in cals) {
            val t = TextView(ctx).apply {
                text = c.name
                gravity = Gravity.CENTER
                typeface = Fonts.bodyMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isSingleLine = true
                maxWidth = dp(220)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(16), 0, dp(16), 0)
                setOnClickListener { store.addCalendar = c.id; pick(c.id); paint() }
            }
            pills.add(c.id to t)
            row.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply { rightMargin = dp(8) })
        }
        paint()
        return HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            addView(row)
        }
    }

    private companion object { val WORKER = Executors.newSingleThreadExecutor() }
}

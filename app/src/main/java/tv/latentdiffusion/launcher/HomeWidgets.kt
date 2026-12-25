package tv.latentdiffusion.launcher

import android.content.res.Resources
import org.json.JSONArray
import org.json.JSONObject

/**
 * Your own home screen layout (Settings → Home widgets): a list of pieces — the clock, the date,
 * the weather, the color bar, the battery, glucose, music, a countdown, the verse… — each with a spot
 * (as a share of the screen, so it fits any size), which way it lines up, a size and its own style.
 * Pieces are added from a library and removed again; the list order is the drawing order.
 * With nothing saved, the home screen uses its own tidy (or classic) layout.
 */
object HomeWidgets {
    const val CLOCK = 0
    const val DATE = 1
    const val WEATHER = 2
    const val STRIPE = 3
    const val BATTERY = 4
    const val GLUCOSE = 5
    const val MUSIC = 6
    const val COUNTDOWN = 7
    const val NOW = 8
    const val VERSE = 9
    const val NEXT_EVENT = 10
    const val WEEK = 11
    const val WEATHER_DETAIL = 12
    const val ALARM = 13
    const val GLUCOSE_GRAPH = 14
    const val PLAYER = 15
    const val TEXT = 16
    const val MOON = 17
    const val SUN = 18
    const val BUTTONS = 19
    const val STEPS = 20
    const val APPWIDGET = 21
    const val DIVIDER = 22
    const val SPACER = 23
    const val PORTRAIT = 24
    const val DOODLE = 25

    /** What a piece can be resized by: its corner (size) always; some also stretch wider or taller. */
    const val GROW_SCALE = 0
    const val GROW_WIDE = 1
    const val GROW_BOTH = 2
    const val GROW_TALL = 3

    class Kind(
        val type: Int,
        val name: String,
        val blurb: String,
        val group: String,
        val grow: Int = GROW_SCALE,
        val minScale: Float = 0.5f,
        val maxScale: Float = 3f,
        /** Has words, so font, case and color apply. */
        val text: Boolean = true,
        /** Default width / height (dp) for pieces that stretch. */
        val defW: Float = 0f,
        val defH: Float = 0f,
        val minW: Float = 60f,
        val minH: Float = 24f,
    )

    val KINDS = arrayListOf(
        Kind(CLOCK, "Clock", "Digits, words, a dial, flip cards…", "Time", minScale = 0.3f, maxScale = 2.4f, minW = 120f),
        Kind(DATE, "Date", "The day and date", "Time"),
        Kind(WEEK, "Week", "Seven days, busy ones dotted", "Time", grow = GROW_WIDE, defW = 300f, minW = 180f),
        Kind(NEXT_EVENT, "Next event", "What's coming up on your calendar", "Time"),
        Kind(ALARM, "Next alarm", "When your alarm goes off", "Time"),
        Kind(WEATHER, "Weather", "Now, in a few words", "Weather & sky"),
        Kind(WEATHER_DETAIL, "Weather detail", "High, low, rain and sunset", "Weather & sky"),
        Kind(MOON, "Moon", "Tonight's phase", "Weather & sky"),
        Kind(SUN, "Sun arc", "Where the sun is between rise and set", "Weather & sky", grow = GROW_WIDE, defW = 170f, minW = 110f),
        Kind(BATTERY, "Battery", "A small pill and its level", "Status"),
        Kind(GLUCOSE, "Glucose", "Your Dexcom number and trend", "Status"),
        Kind(GLUCOSE_GRAPH, "Glucose graph", "The last three hours", "Status", grow = GROW_BOTH, text = false, defW = 180f, defH = 56f, minW = 100f, minH = 32f),
        Kind(STEPS, "Steps", "Today's steps (Health Connect)", "Status"),
        Kind(PORTRAIT, "Today's portrait", "A quiet note until today's Daily Portrait is in", "Status"),
        Kind(MUSIC, "Music", "What's playing", "Now"),
        Kind(PLAYER, "Mini player", "The song, with play and skip", "Now"),
        Kind(COUNTDOWN, "Countdown", "The day you've pinned", "Now"),
        Kind(NOW, "Music + countdown", "One line that takes turns", "Now"),
        Kind(VERSE, "Verse", "Today's verse", "Words", grow = GROW_WIDE, minScale = 0.6f, maxScale = 2.2f, defW = 0f, minW = 120f),
        Kind(TEXT, "Your words", "Anything you like", "Words", grow = GROW_WIDE, minScale = 0.4f, maxScale = 4f, minW = 60f),
        Kind(DOODLE, "Drawing", "Something you drew on the pad", "Words", minScale = 0.15f, maxScale = 3f, text = false),
        Kind(BUTTONS, "Quick buttons", "Flashlight, Do Not Disturb…", "Controls", text = false),
        Kind(APPWIDGET, "Android widget", "Any app's widget, in a glass frame", "Widgets", grow = GROW_BOTH, text = false, defW = 220f, defH = 110f, minW = 80f, minH = 48f, minScale = 0.5f, maxScale = 1.6f),
        Kind(STRIPE, "Color bar", "The little retro stripe", "Layout", grow = GROW_WIDE, text = false, defW = 120f, minW = 24f),
        Kind(DIVIDER, "Divider", "A line between things", "Layout", grow = GROW_WIDE, text = false, defW = 200f, minW = 24f),
        Kind(SPACER, "Spacer", "Invisible room to snap to", "Layout", grow = GROW_BOTH, text = false, defW = 120f, defH = 40f, minW = 12f, minH = 8f),
    )

    /** How a piece can be stretched (a clock in words wraps, so it gets wider too). */
    fun growOf(p: Piece): Int =
        if (p.type == CLOCK && p.opt.optInt("face", 0) == FACE_WORDS) GROW_WIDE else kind(p.type).grow

    // Clock faces
    const val FACE_DIGITS = 0
    const val FACE_WORDS = 1
    const val FACE_DIAL = 2
    const val FACE_FLIP = 3
    const val FACE_STACKED = 4
    const val FACE_RING = 5
    val FACES = arrayOf("Digits", "Words", "Dial", "Flip cards", "Stacked", "Seconds ring")

    /** Quick buttons, in the order they can appear. */
    val BUTTON_KEYS = arrayOf("torch", "dnd", "wifi", "volume")
    val BUTTON_NAMES = arrayOf("Flashlight", "Do not disturb", "Wi-Fi", "Volume")
    val DIVIDER_LINES = arrayOf("Line", "Dashed", "Dots", "Fade")
    val DIVIDER_WEIGHTS = arrayOf("Hairline", "Thin", "Bold")
    val WEEK_STARTS = arrayOf("Today", "Sunday", "Monday")
    val STEP_GOALS = intArrayOf(5000, 8000, 10000, 12000)

    fun kind(type: Int): Kind = KINDS.firstOrNull { it.type == type } ?: KINDS[0]

    val STYLES = arrayOf("Plain", "Pill", "Glass")
    val ALIGNS = arrayOf("Left", "Center", "Right")
    val FONTS = arrayOf("Default", "Soft serif", "Retro", "Grotesk", "Mono", "Thin", "Sans", "Italic")
    val COLORS = arrayOf("Default", "Cream", "Soft", "Orange", "Mustard", "Teal", "Brick", "Avocado")
    val CASES = arrayOf("As is", "UPPER", "lower")
    val TURNS = arrayOf("Auto", "Upright", "Turned up", "Turned down")
    val VALIGNS = arrayOf("Down", "Up")
    /** Letter spacing, added to each piece's own: tight, normal, wide, wider. */
    val SPACING_NAMES = arrayOf("Tight", "Normal", "Wide", "Wider")
    val SPACINGS = floatArrayOf(-0.03f, 0f, 0.08f, 0.18f)
    /** Ways to write the date (the first is the usual). */
    val DATE_PATTERNS = arrayOf("EEEE, MMMM d", "EEE, MMM d", "MMMM d", "EEEE", "EEE d", "M/d", "d MMMM")

    /** Can be turned on its side (real Android widgets and spacers can't). */
    fun turnable(type: Int) = type != APPWIDGET && type != SPACER

    /**
     * [x]: the anchor across the screen (0–1): its left edge, middle or right edge, per [align];
     * [y]: its top (0–1 down the screen). [scale] sizes the whole piece; [w]/[h] (dp, 0 = its own)
     * stretch the ones that can. [opt] holds anything particular to one kind.
     */
    class Piece(
        var uid: Int,
        var type: Int,
        var x: Float,
        var y: Float,
        var align: Int = 0,
        var style: Int = 0,
        var scale: Float = 1f,
        var w: Float = 0f,
        var h: Float = 0f,
        var font: Int = 0,
        var color: Int = 0,
        var opacity: Float = 1f,
        var case: Int = 0,
        var opt: JSONObject = JSONObject(),
    ) {
        /** Only while moving an old layout over: sit just after this piece (uid), [afterGap] dp along. */
        var after = 0
        var afterGap = 0f
        /** An exact size for its pill or glass (dp, on screen); 0 = fit what's inside. */
        var bw = 0f
        var bh = 0f
        /** Pieces with the same group share one pill and move together; 0 = on its own. */
        var group = 0
        /** Room inside its pill, sides and top/bottom (dp); below 0 = the usual amount for its size. */
        var padX = -1f
        var padY = -1f
        /** Which way it reads: 0 auto (turns to fit a tall pill), 1 upright, 2 turned up, 3 turned down. */
        var turn = 0
        /** How strong its soft shadow is on a bright photo when it has no pill (1 = the usual). */
        var shade = 1f
        /** Which way it grows up and down: 0 down from its top, 2 up from its bottom ([y] is that edge). */
        var vAlign = 0
        /** An exact pill's [y] is its top edge (less the padding), not the middle of what's inside (older layouts). */
        var topV2 = false

        fun copy(): Piece = Piece(uid, type, x, y, align, style, scale, w, h, font, color, opacity, case, JSONObject(opt.toString()))
            .also {
                it.after = after; it.afterGap = afterGap; it.bw = bw; it.bh = bh; it.group = group; it.padX = padX; it.padY = padY
                it.turn = turn; it.shade = shade; it.vAlign = vAlign; it.topV2 = topV2
            }

        fun sameAs(o: Piece) = uid == o.uid && type == o.type && x == o.x && y == o.y && align == o.align &&
            style == o.style && scale == o.scale && w == o.w && h == o.h && font == o.font && color == o.color &&
            opacity == o.opacity && case == o.case && opt.toString() == o.opt.toString() && bw == o.bw && bh == o.bh &&
            group == o.group && padX == o.padX && padY == o.padY && turn == o.turn && shade == o.shade &&
            vAlign == o.vAlign && topV2 == o.topV2

        /** Has an exact pill size. */
        val fixed get() = style != 0 && bw > 0f && bh > 0f

        fun toJson(): JSONObject = JSONObject()
            .put("u", uid).put("t", type).put("x", x.toDouble()).put("y", y.toDouble()).put("a", align)
            .put("s", style).put("k", scale.toDouble()).put("w", w.toDouble()).put("h", h.toDouble())
            .put("f", font).put("c", color).put("o", opacity.toDouble()).put("cs", case).put("opt", opt)
            .also {
                if (after != 0) it.put("after", after).put("ag", afterGap.toDouble())
                if (bw > 0f && bh > 0f) it.put("bw", bw.toDouble()).put("bh", bh.toDouble())
                if (group != 0) it.put("g", group)
                if (padX >= 0f) it.put("px", padX.toDouble())
                if (padY >= 0f) it.put("py", padY.toDouble())
                if (turn != 0) it.put("tn", turn)
                if (shade != 1f) it.put("sh", shade.toDouble())
                if (vAlign != 0) it.put("va", vAlign)
                if (topV2) it.put("t2", 1)
            }

        companion object {
            fun from(o: JSONObject) = Piece(
                o.optInt("u"), o.optInt("t"), o.optDouble("x", 0.08).toFloat(), o.optDouble("y", 0.1).toFloat(),
                o.optInt("a", 0), o.optInt("s", 0), o.optDouble("k", 1.0).toFloat(), o.optDouble("w", 0.0).toFloat(),
                o.optDouble("h", 0.0).toFloat(), o.optInt("f", 0), o.optInt("c", 0), o.optDouble("o", 1.0).toFloat(),
                o.optInt("cs", 0), o.optJSONObject("opt") ?: JSONObject(),
            ).also {
                it.after = o.optInt("after", 0)
                it.afterGap = o.optDouble("ag", 0.0).toFloat()
                it.bw = o.optDouble("bw", 0.0).toFloat()
                it.bh = o.optDouble("bh", 0.0).toFloat()
                it.group = o.optInt("g", 0)
                it.padX = o.optDouble("px", -1.0).toFloat()
                it.padY = o.optDouble("py", -1.0).toFloat()
                it.turn = o.optInt("tn", 0)
                it.shade = o.optDouble("sh", 1.0).toFloat()
                it.vAlign = o.optInt("va", 0)
                it.topV2 = o.optInt("t2", 0) == 1
            }
        }
    }

    private var parsedFrom: String? = null
    private var parsed: MutableList<Piece>? = null

    /** The saved layout, or null for the built-in one. The same list comes back until it's saved again. */
    fun load(store: Store): MutableList<Piece>? {
        val json = store.homeWidgetsJson
        if (json == parsedFrom) return parsed
        parsedFrom = json
        parsed = if (json.isBlank()) null else try {
            if (json.trimStart().startsWith("[")) migrate(JSONArray(json)) else {
                val a = JSONObject(json).getJSONArray("p")
                MutableList(a.length()) { Piece.from(a.getJSONObject(it)) }
            }
        } catch (e: Exception) {
            null
        }
        return parsed
    }

    /** The editing grid: 0 off, else its spacing in dp. */
    val GRIDS = intArrayOf(0, 8, 16, 24)
    val GRID_NAMES = arrayOf("Off", "Fine", "Medium", "Wide")
    /** How keenly things snap while arranging: how far each line reaches, against the usual. */
    val SNAP_NAMES = arrayOf("Off", "Light", "Normal", "Strong")
    val SNAP_REACH = floatArrayOf(0f, 0.6f, 1f, 1.6f)

    /** Pieces sharing [p]'s group (just [p] when it's on its own). */
    fun members(list: List<Piece>, p: Piece): List<Piece> =
        if (p.group == 0) listOf(p) else list.filter { it.group == p.group }

    fun nextGroup(list: List<Piece>) = (list.maxOfOrNull { it.group } ?: 0) + 1

    fun save(store: Store, pieces: List<Piece>) {
        val a = JSONArray()
        for (p in pieces) a.put(p.toJson())
        val json = JSONObject().put("v", 2).put("p", a).toString()
        if (json == parsedFrom) return
        parsed = if (pieces is MutableList<Piece>) pieces else pieces.toMutableList()
        parsedFrom = json
        store.homeWidgetsJson = json
    }

    /** Back to the built-in layout. */
    fun clear(store: Store) {
        store.homeWidgetsJson = ""
        parsedFrom = ""
        parsed = null
    }

    fun nextUid(pieces: List<Piece>) = (pieces.maxOfOrNull { it.uid } ?: 0) + 1

    /** A deep copy (for undo). */
    fun snapshot(pieces: List<Piece>?): List<Piece>? = pieces?.map { it.copy() }

    // The first version kept five combined widgets; split each into its own pieces, in the same spots.
    private val OLD_SCALE = floatArrayOf(0.78f, 1f, 1.24f)
    private val OLD_VERSE_W = floatArrayOf(0.58f, 0.74f, 0.86f)

    private fun migrate(a: JSONArray): MutableList<Piece>? {
        if (a.length() < 5) return null
        val dm = Resources.getSystem().displayMetrics
        val screenDp = dm.widthPixels / dm.density
        val out = ArrayList<Piece>()
        var uid = 1
        fun add(type: Int, o: JSONObject, scale: Float, dy: Float = 0f, after: Int = 0, gap: Float = 0f): Piece {
            val p = Piece(uid++, type, o.optDouble("x", 0.08).toFloat(), o.optDouble("y", 0.1).toFloat() + dy,
                o.optInt("align", 0), o.optInt("style", 0), scale)
            p.after = after
            p.afterGap = gap
            out.add(p)
            return p
        }
        val dpY = dm.density / dm.heightPixels
        for (i in 0 until 5) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("hidden", false)) continue
            val size = o.optInt("size", 1).coerceIn(0, 2)
            val k = OLD_SCALE[size]
            when (i) {
                0 -> add(CLOCK, o, k)
                1 -> { val dte = add(DATE, o, k); add(WEATHER, o, k, after = dte.uid, gap = 14f) }
                2 -> {
                    // The old row's box started 8dp above the stripe.
                    val st = add(STRIPE, o, k, dy = 8f * k * dpY)
                    val bat = add(BATTERY, o, k, after = st.uid, gap = 14f)
                    add(GLUCOSE, o, k, after = bat.uid, gap = 18f)
                }
                3 -> add(NOW, o, k)
                4 -> add(VERSE, o, 1f).w = OLD_VERSE_W[size] * (screenDp - 64f)
            }
        }
        return out
    }
}

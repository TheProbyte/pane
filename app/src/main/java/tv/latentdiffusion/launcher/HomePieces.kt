package tv.latentdiffusion.launcher

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.View
import tv.latentdiffusion.launcher.HomeWidgets.Piece
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Draws your own home screen layout: every piece at its spot and size, in its own style, with the
 * small animations (popping in when added, shrinking away when removed, lifting while dragged).
 * Each piece lays itself out at its own natural size and is then scaled into place, so it looks
 * the same at any size.
 */
class HomePieces(private val view: View, private val env: Env) {

    interface Env {
        val store: Store
        val glance: Glance
        val glucose: Glucose
        fun countdown(): Countdowns.Line?
        fun verse(): String?
        fun verseRef(): String?
        fun showWeather(): Boolean
        fun showBattery(): Boolean
        fun showMusic(): Boolean
        fun glucoseOn(): Boolean
        /** Today's Daily Portrait status (null: not installed, or not known yet). */
        fun portrait(): DailyPortrait.Today?
        fun glucoseColor(v: Int?): Int
        fun glassPanel(c: Canvas, r: RectF, rad: Float, a: Float)
        /** Glass in any shape (two pills flowing into one). */
        fun glassPath(c: Canvas, path: Path, bounds: RectF, a: Float)
        /** How much shade the photo needs behind [r] (screen coordinates); 0 for none. */
        fun shadeFor(uid: Int, r: RectF): Float
        fun drawShade(c: Canvas, s: Float, r: RectF)
        fun subjectOverClock(c: Canvas, a: Float, top: Float, bottom: Float)
        fun snapshotting(): Boolean
        fun redrawIn(ms: Long)
        fun layoutChanged()
    }

    /** What we know about one piece while it's on screen. */
    class Live {
        /** Where it shows (screen): its pill when it has one, else just what's inside. Snapping goes by this. */
        val box = RectF()
        /** Where what's inside sits (screen). */
        val content = RectF()
        /** A small visual offset that melts away, so hopping onto a snap line looks smooth (px). */
        var offX = 0f
        var offY = 0f
        /** Joined into a pill with others (springs 0 → 1, a little past, for the liquid look). */
        val joinA = Spring(0f, 240f, 0.62f)
        /** The group it just left, while its glass pulls away from it. */
        var oldGroup = 0
        /** Seen once already (so joined pills don't replay their merge every time Pane starts). */
        var started = false
        /** Its own size at scale 1 (px). */
        var nw = 0f
        var nh = 0f
        /** Below 1 when an exact pill is smaller than what's inside: it's drawn this much smaller to fit. */
        var fit = 1f
        /** Turned on its side: -90 reads upward, 90 downward, 0 upright. */
        var rot = 0
        /** The pill shape Auto last decided its turn for. */
        var autoKey = ""
        /** Nothing to show right now (it's just a placeholder while editing). */
        var empty = false
        val appear = Spring(1f, 260f, 0.62f)
        val lift = Spring(0f, 520f, 0.72f)
        var removing = false
        /** Music + countdown: which one is up now. */
        var showsMusic = false
        var day: java.time.LocalDate? = null
        var lay: StaticLayout? = null
        var layKey = ""
        var lay2: StaticLayout? = null
        /** Tap areas inside the piece (its own coordinates) and what each does. */
        val hits = ArrayList<RectF>()
        val keys = ArrayList<String>()
        var pressKey = ""
        var pressAt = 0L
        // Clock faces: what was showing before the minute changed, and when it changed.
        var shown = ""
        var prev = ""
        var changedAt = 0L
        var fadeShader: android.graphics.Shader? = null
        var fadeKey = ""
    }

    private val d = view.resources.displayMetrics.density
    val padX get() = 32f * d
    val topY get() = 84f * d
    private val live = HashMap<Int, Live>()
    fun live(uid: Int): Live = live.getOrPut(uid) { Live() }
    fun liveOrNull(uid: Int): Live? = live[uid]

    /** The layout being drawn (null: the built-in one). */
    var pieces: MutableList<Piece>? = null
        private set
    /** Editing: empty pieces show what they are, so you can still grab them. */
    var editing = false
    /** The piece being dragged (its subject cut-out is skipped while it moves). */
    var draggingUid = -1
    /** Everything moving with it (a joined pill moves together). */
    val dragSet = HashSet<Int>()
    fun isDragging(uid: Int) = uid == draggingUid || uid in dragSet
    /** A glucose number is urgently low (the host keeps redrawing for the pulse). */
    var urgent = false
        private set

    private val clockPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    // Numbers that change in place (the battery, glucose, steps) keep their width: tabular figures.
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { letterSpacing = 0.16f; fontFeatureSettings = "tnum" }
    private val versePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fm = Paint.FontMetrics()
    private val tmp = RectF()
    private val tmp2 = RectF()
    private val back = RectF()
    private val drop = Path()
    private val arc = RectF()
    private val bars = floatArrayOf(0.55f, 1f, 0.75f)
    private var italic: Typeface? = null
    private var italicOf: Typeface? = null
    private var frameNow = 0L

    private fun italicDisplay(): Typeface {
        if (italicOf !== Fonts.display || italic == null) {
            italicOf = Fonts.display
            italic = Typeface.create(Fonts.display, Typeface.ITALIC)
        }
        return italic!!
    }

    // ---------------------------------------------------------------- per-piece text style

    private fun face(p: Piece, def: Typeface): Typeface = when (p.font) {
        in 1..5 -> Fonts.clock(p.font - 1)
        6 -> Fonts.body
        7 -> italicDisplay()
        else -> def
    }

    private fun tint(p: Piece, def: Int): Int = when (p.color) {
        1 -> Retro.INK
        2 -> Retro.DIM
        in 3..7 -> Retro.RING[p.color - 3]
        else -> def
    }

    private fun cased(p: Piece, s: String): String = when (p.case) {
        1 -> s.uppercase()
        2 -> s.lowercase()
        else -> s
    }

    private fun style(tp: TextPaint, p: Piece, def: Typeface, size: Float) {
        tp.typeface = face(p, def)
        tp.textSize = size
        tp.letterSpacing = when {
            tp === small -> 0.16f
            p.case == 1 -> 0.06f
            else -> 0f
        } + HomeWidgets.SPACINGS.getOrElse(p.opt.optInt("ls", 1)) { 0f }
    }

    private val capR = Rect()

    /**
     * The baseline that puts [tp]'s capitals and figures in the middle of an [h]-tall line, so
     * pieces sit optically centred in their pills and line up with each other when joined.
     */
    private fun midBase(tp: TextPaint, h: Float): Float {
        tp.getTextBounds("H8", 0, 2, capR)
        return h / 2f - capR.exactCenterY()
    }

    // A date written your way (once a minute per way).
    private val dateFmts = HashMap<Int, SimpleDateFormat>()
    private val dateByFmt = HashMap<Int, String>()
    private var dateByKey = -1L

    private fun dateFor(p: Piece): String {
        val f = p.opt.optInt("fmt", 0)
        if (f <= 0 || f >= HomeWidgets.DATE_PATTERNS.size) return dateStr
        if (dateByKey != timeKey) { dateByKey = timeKey; dateByFmt.clear() }
        return dateByFmt.getOrPut(f) {
            dateFmts.getOrPut(f) { SimpleDateFormat(HomeWidgets.DATE_PATTERNS[f], Locale.getDefault()) }.format(Date())
        }
    }

    // ---------------------------------------------------------------- time (once a minute)

    private var timeKey = -1L
    private var timeStr = ""
    private var dateStr = ""
    private var timeFmt: SimpleDateFormat? = null
    private var timeFmt24 = false
    private var dateFmt: SimpleDateFormat? = null

    fun timeChanged() {
        timeFmt = null
        dateFmt = null
        timeKey = -1L
    }

    private fun refreshTime() {
        val ms = System.currentTimeMillis()
        val key = ms / 60000L
        if (key == timeKey) return
        timeKey = key
        val h24 = DateFormat.is24HourFormat(view.context)
        if (timeFmt == null || h24 != timeFmt24) {
            timeFmt = SimpleDateFormat(if (h24) "H:mm" else "h:mm", Locale.getDefault())
            timeFmt24 = h24
        }
        val df = dateFmt ?: SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).also { dateFmt = it }
        val date = Date(ms)
        timeStr = timeFmt!!.format(date)
        dateStr = df.format(date)
    }

    // ---------------------------------------------------------------- drawing

    /**
     * Draws every piece of [list] at alpha [a]. Returns true while something is animating.
     * Clocks go first so the photo's subject can sit over them, then the rest in list order.
     */
    fun draw(c: Canvas, list: MutableList<Piece>, a: Float, dt: Float, now: Long): Boolean {
        pieces = list
        frameNow = now
        urgent = false
        refreshTime()
        resolveFlow(list)
        var moving = false
        // Lay everything out first: joined pills need all their members' spots.
        for (p in list) {
            val lv = live(p.uid)
            if (!lv.started) {
                lv.started = true
                lv.joinA.snap(if (p.group != 0) 1f else 0f)
            }
            moving = lv.appear.step(dt, now) or moving
            moving = lv.lift.step(dt, now) or moving
            lv.joinA.to(if (p.group != 0) 1f else 0f)
            moving = lv.joinA.step(dt, now) or moving
            if (p.group != 0) lv.oldGroup = p.group else if (lv.joinA.value < 0.02f) lv.oldGroup = 0
            render(null, p, 1f, lv)
            place(p, lv)
        }
        drawnGroups.clear()
        for (pass in 0..1) {
            for (p in list) {
                if ((p.type == HomeWidgets.CLOCK) != (pass == 0)) continue
                val lv = live(p.uid)
                if (lv.nw <= 0f || lv.nh <= 0f) continue
                if (p.type == HomeWidgets.SPACER && !editing) continue
                val ap = lv.appear.value
                val alpha = a * p.opacity.coerceIn(0.05f, 1f) * ap.coerceIn(0f, 1f)
                if (alpha < 0.01f) continue
                val g = backGroup(p, lv)
                if (g != 0 && g !in drawnGroups) {
                    drawnGroups.add(g)
                    drawGroupBacking(c, list, g, a)
                }
                val b = lv.box
                val inner = lv.content
                val k = (0.72f + 0.28f * ap) * (1f + 0.025f * lv.lift.value)
                c.save()
                if (lv.offX != 0f || lv.offY != 0f) c.translate(lv.offX, lv.offY)
                if (k != 1f) c.scale(k, k, b.centerX(), b.centerY())
                val sh = if (g != 0) groupShade(c, p, lv, alpha) else backing(c, p, lv, alpha)
                if ((p.type == HomeWidgets.GLUCOSE || p.type == HomeWidgets.GLUCOSE_GRAPH) && p.opt.optBoolean("tint", false)) glucoseGlass(c, list, p, lv, g, alpha)
                if (sh > 0.01f) setShadows(sh)
                c.translate(inner.left, inner.top)
                when (lv.rot) {
                    -90 -> { c.translate(0f, inner.height()); c.rotate(-90f) }
                    90 -> { c.translate(inner.width(), 0f); c.rotate(90f) }
                }
                val es = p.scale * lv.fit
                c.scale(es, es)
                if (render(c, p, alpha, lv)) moving = true
                if (sh > 0.01f) clearShadows()
                c.restore()
                if (p.type == HomeWidgets.CLOCK && draggingUid != p.uid && ap > 0.98f)
                    env.subjectOverClock(c, a, inner.top - 22f * d, inner.bottom + 18f * d)
            }
        }
        // Pieces that finished shrinking away leave the layout.
        var gone = false
        val it = list.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val lv = live[p.uid] ?: continue
            if (lv.removing && lv.appear.value < 0.04f) {
                it.remove()
                live.remove(p.uid)
                gone = true
            }
        }
        if (gone) {
            // A pill left with only one piece in it isn't joined any more.
            for (p in list) if (p.group != 0 && list.count { it.group == p.group } < 2) p.group = 0
            HomeWidgets.save(env.store, list)
            env.layoutChanged()
        }
        return moving
    }

    private val drawnGroups = HashSet<Int>()
    private val groupPath = Path()
    private val onePath = Path()
    private val gr = RectF()
    private val gu = RectF()

    /** The pill [p] is drawn as part of: its group, or the one it's just pulling away from. */
    private fun backGroup(p: Piece, lv: Live): Int {
        if (p.group != 0) return p.group
        if (lv.oldGroup != 0 && lv.joinA.value > 0.02f) return lv.oldGroup
        return 0
    }

    /** One joined pill's outline (union of its members' pills) into [out]. */
    fun groupBox(list: List<Piece>, g: Int, out: RectF): Boolean {
        var any = false
        for (q in list) {
            if (q.group != g) continue
            val lv = live[q.uid] ?: continue
            if (lv.box.isEmpty || lv.removing) continue
            if (!any) out.set(lv.box) else out.union(lv.box)
            any = true
        }
        return any
    }

    private fun leader(list: List<Piece>, g: Int): Piece? =
        list.firstOrNull { it.group == g && it.style != 0 } ?: list.firstOrNull { it.group == g }
            // Just split up: the pieces pulling apart still lead their own pills back out.
            ?: list.firstOrNull { live[it.uid]?.oldGroup == g && it.style != 0 } ?: list.firstOrNull { live[it.uid]?.oldGroup == g }

    /**
     * A joined pill. Each member's own pill stretches toward the whole (with a little overshoot), so
     * two pills flow into one like liquid glass; one pulling away shrinks back out of it.
     */
    private fun drawGroupBacking(c: Canvas, list: List<Piece>, g: Int, a: Float) {
        val lead = leader(list, g) ?: return
        if (lead.style == 0) return
        val hasU = groupBox(list, g, gu)
        var all = hasU
        var alpha = 0f
        var ox = 0f
        var oy = 0f
        var k = 0f
        for (q in list) {
            val lv = live[q.uid] ?: continue
            if (backGroup(q, lv) != g || lv.box.isEmpty) continue
            val t = lv.joinA.value.coerceIn(0f, 1.08f)
            if (t < 0.995f || t > 1.005f) all = false
            alpha = max(alpha, a * q.opacity.coerceIn(0.05f, 1f) * lv.appear.value.coerceIn(0f, 1f))
            if (q.group == g) { ox = lv.offX; oy = lv.offY }
            // It pops in and lifts with its pieces.
            k = max(k, (0.72f + 0.28f * lv.appear.value) * (1f + 0.025f * lv.lift.value))
        }
        if (alpha < 0.01f || k <= 0f) return
        c.save()
        if (ox != 0f || oy != 0f) c.translate(ox, oy)
        if (hasU && k != 1f) c.scale(k, k, gu.centerX(), gu.centerY())
        val rad0 = 24f * d * lead.scale.coerceIn(0.7f, 1.6f)
        if (all) {
            // Settled into one: just the one rounded pill (no path work every frame).
            val rad = min(gu.height() / 2f, rad0)
            if (lead.style == 2) env.glassPanel(c, gu, rad, alpha) else pillRect(c, gu, rad, alpha)
            c.restore()
            return
        }
        groupPath.reset()
        var count = 0
        for (q in list) {
            val lv = live[q.uid] ?: continue
            if (backGroup(q, lv) != g || lv.box.isEmpty) continue
            val t = lv.joinA.value.coerceIn(0f, 1.08f)
            val src = lv.box
            if (hasU) {
                gr.set(src.left + (gu.left - src.left) * t, src.top + (gu.top - src.top) * t,
                    src.right + (gu.right - src.right) * t, src.bottom + (gu.bottom - src.bottom) * t)
            } else gr.set(src)
            val rad = min(gr.height() / 2f, rad0)
            onePath.reset()
            onePath.addRoundRect(gr, rad, rad, Path.Direction.CW)
            if (count == 0) groupPath.set(onePath) else groupPath.op(onePath, Path.Op.UNION)
            count++
        }
        if (count > 0) {
            groupPath.computeBounds(gr, true)
            if (lead.style == 2) env.glassPath(c, groupPath, gr, alpha) else {
                fill.color = Retro.withAlpha(Retro.BG, 0.42f * alpha)
                c.drawPath(groupPath, fill)
                stroke.color = Retro.withAlpha(Retro.INK, 0.13f * alpha)
                stroke.strokeWidth = 1f * d
                c.drawPath(groupPath, stroke)
            }
        }
        c.restore()
    }

    private fun pillRect(c: Canvas, r: RectF, rad: Float, a: Float) {
        fill.color = Retro.withAlpha(Retro.BG, 0.42f * a)
        c.drawRoundRect(r, rad, rad, fill)
        stroke.color = Retro.withAlpha(Retro.INK, 0.13f * a)
        stroke.strokeWidth = 1f * d
        c.drawRoundRect(r, rad, rad, stroke)
    }

    /** Pieces in a plain group keep their own soft shade. */
    /**
     * "Glass shows it": the pill this glucose sits in (or the whole joined pill) warms amber when
     * high and turns red when low, gently breathing when it's urgent.
     */
    private fun glucoseGlass(c: Canvas, list: List<Piece>, p: Piece, lv: Live, g: Int, a: Float) {
        val lead = if (g != 0) leader(list, g) else p
        if (lead == null || lead.style == 0 || !env.glucoseOn()) return
        val gl = env.glucose
        val v = gl.value ?: return
        if ((System.currentTimeMillis() - gl.takenAt) / 60000L >= 15) return
        val col = env.glucoseColor(v)
        if (col == Retro.INK) return
        val low = col == Retro.RETRO_RING[3]
        var k = if (low) 0.26f else 0.18f
        if (gl.urgent) {
            val ph = (frameNow % 1600L) / 1600f
            k *= 0.7f + 0.6f * (0.5f - 0.5f * cos(ph * 2.0 * Math.PI).toFloat())
            urgent = true
        }
        if (g != 0 && groupBox(list, g, tmp2)) Unit else tmp2.set(lv.box)
        val rad = min(tmp2.height() / 2f, 24f * d * lead.scale.coerceIn(0.7f, 1.6f))
        fill.color = Retro.withAlpha(col, k * a)
        c.drawRoundRect(tmp2, rad, rad, fill)
        stroke.color = Retro.withAlpha(col, 0.5f * a)
        stroke.strokeWidth = 1.2f * d
        c.drawRoundRect(tmp2, rad, rad, stroke)
    }

    private fun groupShade(c: Canvas, p: Piece, lv: Live, a: Float): Float {
        val list = pieces ?: return 0f
        val lead = leader(list, backGroup(p, lv)) ?: return 0f
        if (lead.style != 0 || lv.empty) return 0f
        val s = (env.shadeFor(p.uid, lv.content) * a * p.shade.coerceIn(0f, 2f)).coerceAtMost(1f)
        // Joined without a pill: each still gets the soft shade behind it, like on its own.
        if (s > 0.01f) {
            val b = lv.content
            tmp.set(b.left, b.top - 4f * d, b.right, b.bottom + 4f * d)
            env.drawShade(c, s, tmp)
        }
        return s
    }

    /** How much room a pill leaves around what's inside it (yours, or the usual amount for its size). */
    fun padH(p: Piece) = padHAt(p, p.scale)
    fun padV(p: Piece) = padVAt(p, p.scale)
    fun padHAt(p: Piece, s: Float) = if (p.padX >= 0f) p.padX * d else 14f * d * s.coerceIn(0.7f, 1.6f)
    fun padVAt(p: Piece, s: Float) = if (p.padY >= 0f) p.padY * d else 9f * d * s.coerceIn(0.7f, 1.6f)

    /** The width its pill would be at scale [s] (fitting what's inside), for resizing. */
    fun footW(p: Piece, nw: Float, s: Float): Float {
        if (p.fixed) return p.bw * d
        return nw * s + (if (p.style != 0) 2f * padHAt(p, s) else 0f)
    }

    fun footH(p: Piece, nh: Float, s: Float): Float {
        if (p.fixed) return p.bh * d
        return nh * s + (if (p.style != 0) 2f * padVAt(p, s) else 0f)
    }

    /** Moves [p] so its pill (or itself, when plain) has its top-left at (left, top). */
    fun moveBoxTo(p: Piece, lv: Live, left: Float, top: Float) {
        val dx = left - lv.box.left
        val dy = top - lv.box.top
        val w = view.width.toFloat().coerceAtLeast(1f)
        val h = view.height.toFloat().coerceAtLeast(1f)
        p.x += dx / w
        p.y += dy / h
        place(p, lv)
    }

    /** Works out where [p] is on screen from its anchor, alignment and size. */
    /** How [p] is turned right now (-90, 90 or 0). */
    fun rotationOf(p: Piece, lv: Live): Int {
        if (!HomeWidgets.turnable(p.type)) return 0
        return when (p.turn) {
            1 -> 0
            2 -> -90
            3 -> 90
            else -> {
                // Auto: a tall exact pill holding something wide turns it to read up the pill. Things that
                // stretch fill their pill instead, so they stay upright.
                if (!p.fixed || lv.nw <= 0f || lv.nh <= 0f || HomeWidgets.growOf(p) != HomeWidgets.GROW_SCALE) return 0
                // Decided once per pill shape, so a new song title or the next minute doesn't flip it.
                val key = "${p.bw}|${p.bh}|${p.scale}|${p.padX}|${p.padY}|${p.type}"
                if (lv.autoKey == key) return lv.rot
                lv.autoKey = key
                val aw = p.bw * d - 2f * padH(p)
                val ah = p.bh * d - 2f * padV(p)
                val w = lv.nw * p.scale
                val h = lv.nh * p.scale
                val upright = min(aw / w, ah / h)
                val side = min(aw / h, ah / w)
                // A little give either way, so it doesn't flip back and forth right at the line.
                val was = lv.rot == -90
                val tall = if (was) p.bh > p.bw else p.bh > p.bw * 1.15f
                val better = if (was) side >= upright else side > upright * 1.2f
                if (tall && better) -90 else 0
            }
        }
    }

    /** Its own width and height on screen (turned if it's on its side), before any shrinking to fit. */
    fun ownW(p: Piece, lv: Live) = (if (lv.rot != 0) lv.nh else lv.nw) * p.scale
    fun ownH(p: Piece, lv: Live) = (if (lv.rot != 0) lv.nw else lv.nh) * p.scale

    fun place(p: Piece, lv: Live) {
        lv.rot = rotationOf(p, lv)
        val cw = ownW(p, lv)
        val ch = ownH(p, lv)
        val ax = p.x * view.width
        val left = when (p.align) {
            1 -> ax - cw / 2f
            2 -> ax - cw
            else -> ax
        }
        // [y] is the top of what's inside, or its bottom for a piece that grows upward.
        val ay = p.y * view.height
        val up = p.vAlign == 2
        val top = if (up) ay - ch else ay
        lv.content.set(left, top, left + cw, top + ch)
        lv.fit = 1f
        if (!p.fixed) p.topV2 = true
        val c = lv.content
        when {
            p.style == 0 || c.isEmpty -> lv.box.set(c)
            p.fixed -> {
                val fw = p.bw * d
                val fh = p.bh * d
                val ph = padH(p)
                val pv = padV(p)
                // Exact pills once sat centred on what's inside, so they moved when it changed height (a turned
                // song title, a clock in words): now their top (or bottom) edge stays put. Older ones move over once.
                // (Only once the screen has its size, so the move works out right.)
                if (!p.topV2 && view.height > 0) {
                    p.y = (c.centerY() - fh / 2f + pv) / view.height.toFloat()
                    p.topV2 = true
                }
                val anchor = p.y * view.height
                val ft = when {
                    !p.topV2 -> c.centerY() - fh / 2f
                    up -> anchor + pv - fh
                    else -> anchor - pv
                }
                val fl = when (p.align) {
                    1 -> ax - fw / 2f
                    2 -> ax + ph - fw
                    else -> ax - ph
                }
                lv.box.set(fl, ft, fl + fw, ft + fh)
                // What's inside sits in it the way it grows (left, middle or right), centred up and down, and never
                // spills out: when the pill's smaller (a longer song title, 10:00 after 9:59, or you made it narrow),
                // it shrinks to fit. The pill stays exact.
                val aw = fw - 2f * ph
                val ah = fh - 2f * pv
                val f = min(1f, min(if (cw > 0f) aw / cw else 1f, if (ch > 0f) ah / ch else 1f)).coerceAtLeast(MIN_FIT)
                lv.fit = if (f < 0.999f) f else 1f
                val sw = cw * lv.fit
                val sh = ch * lv.fit
                val sl = when (p.align) {
                    1 -> lv.box.centerX() - sw / 2f
                    2 -> lv.box.right - ph - sw
                    else -> lv.box.left + ph
                }
                val st = lv.box.centerY() - sh / 2f
                lv.content.set(sl, st, sl + sw, st + sh)
            }
            else -> lv.box.set(c.left - padH(p), c.top - padV(p), c.right + padH(p), c.bottom + padV(p))
        }
    }

    /** Measures [p] (and places it) without drawing. */
    fun measure(p: Piece): Live {
        refreshTime()
        val lv = live(p.uid)
        render(null, p, 1f, lv)
        place(p, lv)
        return lv
    }

    /** Its backing (pill or glass), or for Plain a soft shade if the photo is bright behind it. Returns the halo strength. */
    private fun backing(c: Canvas, p: Piece, lv: Live, a: Float): Float {
        val b = lv.content
        val k = p.scale.coerceIn(0.7f, 1.6f)
        back.set(lv.box)
        val rad = min(back.height() / 2f, 24f * d * k)
        when (p.style) {
            1 -> pillRect(c, back, rad, a)
            2 -> env.glassPanel(c, back, rad, a)
            else -> {
                if (lv.empty) return 0f
                // Your own amount (Look → Shadow) on top of what the photo behind it calls for.
                val s = (env.shadeFor(p.uid, b) * a * p.shade.coerceIn(0f, 2f)).coerceAtMost(1f)
                if (s > 0.01f) {
                    tmp.set(b.left, b.top - 4f * d, b.right, b.bottom + 4f * d)
                    env.drawShade(c, s, tmp)
                    return s
                }
            }
        }
        return 0f
    }

    private var shadowS = 0f

    private fun setShadows(s: Float) {
        if (HomeBackdrop.soft) return // blurred halos stop the emulator the screenshots run on
        shadowS = s
        val col = Retro.withAlpha(Retro.BG, min(0.8f, s * 1.5f))
        text.setShadowLayer(7f * d, 0f, 1f * d, col)
        small.setShadowLayer(6f * d, 0f, 1f * d, col)
        versePaint.setShadowLayer(7f * d, 0f, 1f * d, col)
        // The clock's own paints too, so the Shadow amount reaches it.
        clockPaint.setShadowLayer(9f * d, 0f, 1.5f * d, col)
        faceText.setShadowLayer(8f * d, 0f, 1f * d, col)
    }

    /** A line that's fading takes its halo down with it (or the halo pops when it's gone). */
    private fun haloFade(f: Float) {
        if (shadowS <= 0.01f) return
        text.setShadowLayer(7f * d, 0f, 1f * d, Retro.withAlpha(Retro.BG, min(0.8f, shadowS * 1.5f) * f.coerceIn(0f, 1f)))
    }

    private fun clearShadows() {
        shadowS = 0f
        text.clearShadowLayer()
        small.clearShadowLayer()
        versePaint.clearShadowLayer()
        clockPaint.clearShadowLayer()
        faceText.clearShadowLayer()
    }

    /**
     * Lays out piece [p] at its own size into [lv] (nw, nh) and, given a canvas, draws it with its
     * top-left at the origin. Returns true while it's animating.
     */
    private fun render(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        lv.empty = false
        val g = env.glance
        when (p.type) {
            HomeWidgets.CLOCK -> return renderClock(c, p, a, lv)
            HomeWidgets.DATE -> {
                style(text, p, Fonts.body, 16f * d)
                val s = cased(p, dateFor(p))
                lv.nw = text.measureText(s)
                lv.nh = 17f * d
                if (c != null) {
                    text.color = Retro.withAlpha(tint(p, Retro.DIM), a)
                    c.drawText(s, 0f, midBase(text, lv.nh), text)
                }
            }
            HomeWidgets.WEATHER -> {
                val w = if (env.showWeather()) g.weather else null
                if (w == null) return placeholder(c, p, lv, a, "Weather")
                style(text, p, Fonts.body, 16f * d)
                val temp = w.substringBefore(' ')
                val words = w.substringAfter(' ', "")
                val s = cased(p, when (p.opt.optInt("fmt", 0)) {
                    1 -> temp
                    2 -> if (words.isEmpty()) w else "${words.replaceFirstChar { it.uppercase() }} · $temp"
                    else -> w
                })
                lv.nw = text.measureText(s)
                lv.nh = 17f * d
                if (c != null) {
                    val fresh = g.weatherAge < 2L * 60 * 60 * 1000
                    text.color = Retro.withAlpha(tint(p, Retro.INK), a * (if (fresh) 0.9f else 0.45f))
                    c.drawText(s, 0f, midBase(text, lv.nh), text)
                }
            }
            HomeWidgets.STRIPE -> {
                val tw = (if (p.w > 0f) p.w else 120f) * d
                lv.nw = tw
                lv.nh = 6f * d
                if (c != null) {
                    val n = Retro.STRIPE.size
                    for (k in 0 until n) {
                        fill.color = Retro.withAlpha(Retro.STRIPE[k], a)
                        c.drawRect(tw * k / n, 0f, tw * (k + 1) / n, 6f * d, fill)
                    }
                }
            }
            HomeWidgets.BATTERY -> {
                if (!env.showBattery() || g.batteryPct < 0) return placeholder(c, p, lv, a, "Battery")
                val look = p.opt.optInt("look", 0)
                val lowNow = g.batteryPct <= 15 && !g.charging
                val levelCol = when { g.charging -> Retro.RETRO_RING[2]; lowNow -> Retro.RETRO_RING[3]; else -> tint(p, Retro.INK) }
                if (look == 1) {
                    // Just the number.
                    style(text, p, Fonts.bodyMedium, 15f * d)
                    val pct = cased(p, g.batteryText)
                    lv.nw = text.measureText(pct)
                    lv.nh = 16f * d
                    if (c != null) {
                        text.color = Retro.withAlpha(if (lowNow || g.charging) levelCol else tint(p, Retro.INK), a)
                        c.drawText(pct, 0f, midBase(text, lv.nh), text)
                    }
                    return false
                }
                if (look == 3) {
                    // A ring that empties, the number inside.
                    val size = 30f * d
                    lv.nw = size
                    lv.nh = size
                    if (c != null) {
                        val r = size / 2f - 2f * d
                        stroke.strokeWidth = 2.4f * d
                        stroke.color = Retro.withAlpha(tint(p, Retro.INK), a * 0.18f)
                        c.drawCircle(size / 2f, size / 2f, r, stroke)
                        stroke.color = Retro.withAlpha(levelCol, a)
                        stroke.strokeCap = Paint.Cap.ROUND
                        arc.set(size / 2f - r, size / 2f - r, size / 2f + r, size / 2f + r)
                        c.drawArc(arc, -90f, 360f * (g.batteryPct / 100f).coerceIn(0.02f, 1f), false, stroke)
                        stroke.strokeCap = Paint.Cap.BUTT
                        style(small, p, Fonts.bodyMedium, 9.5f * d)
                        small.letterSpacing = 0f
                        val n = "${g.batteryPct}"
                        small.color = Retro.withAlpha(tint(p, Retro.INK), a)
                        small.getFontMetrics(fm)
                        c.drawText(n, (size - small.measureText(n)) / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, small)
                    }
                    return false
                }
                style(small, p, Fonts.bodyMedium, 12f * d)
                val pct = if (look == 2) "" else cased(p, g.batteryText)
                val bw = 22f * d
                val bh = 10f * d
                lv.nw = if (look == 2) bw + 3.5f * d else bw + 9f * d + small.measureText(pct)
                lv.nh = bh
                if (c != null) {
                    val low = lowNow
                    val col = when { g.charging -> Retro.RETRO_RING[2]; low -> Retro.RETRO_RING[3]; else -> tint(p, Retro.INK) }
                    val edge = tint(p, Retro.INK)
                    stroke.color = Retro.withAlpha(edge, a * 0.55f)
                    stroke.strokeWidth = 1.2f * d
                    tmp.set(0f, 0f, bw, bh)
                    c.drawRoundRect(tmp, 3f * d, 3f * d, stroke)
                    fill.color = Retro.withAlpha(edge, a * 0.55f)
                    tmp.set(bw + 1.5f * d, 3f * d, bw + 3.5f * d, bh - 3f * d)
                    c.drawRoundRect(tmp, 1f * d, 1f * d, fill)
                    fill.color = Retro.withAlpha(col, a)
                    val inner = (bw - 4f * d) * (g.batteryPct / 100f)
                    tmp.set(2f * d, 2f * d, 2f * d + max(1.5f * d, inner), bh - 2f * d)
                    c.drawRoundRect(tmp, 1.5f * d, 1.5f * d, fill)
                    if (pct.isNotEmpty()) {
                        small.color = Retro.withAlpha(tint(p, Retro.DIM), a)
                        c.drawText(pct, bw + 9f * d, bh - 0.5f * d, small)
                    }
                }
            }
            HomeWidgets.PORTRAIT -> {
                val t = env.portrait() ?: return placeholder(c, p, lv, a, "Daily Portrait")
                val showDone = p.opt.optBoolean("done", false)
                if (t.done && !showDone) return placeholder(c, p, lv, a, "Today's portrait (it's in)")
                style(text, p, Fonts.body, 15f * d)
                val txt = cased(p, when {
                    t.taken -> "Day ${"%,d".format(t.dayNumber)}"
                    t.skipped -> "Skipped today"
                    else -> "No portrait yet"
                })
                val r = 5.2f * d
                val cy = 8.5f * d
                val tx = 2f * r + 8f * d
                lv.nw = tx + text.measureText(txt)
                lv.nh = 17f * d
                if (c != null) {
                    // A little lens: open while it's waiting (warmer once it's getting late), filled in once it's in.
                    val hour = java.time.LocalTime.now().hour
                    val nudge = p.opt.optInt("nudge", 0)
                    val late = !t.done && nudge > 0 && hour >= nudge
                    val ring = when {
                        t.taken -> Retro.RETRO_RING[2]
                        late -> Retro.RETRO_RING[1]
                        else -> tint(p, Retro.DIM)
                    }
                    stroke.color = Retro.withAlpha(ring, a)
                    stroke.strokeWidth = 1.6f * d
                    c.drawCircle(r, cy, r, stroke)
                    fill.color = Retro.withAlpha(ring, a * (if (t.taken) 1f else 0.85f))
                    c.drawCircle(r, cy, if (t.taken) r * 0.55f else r * 0.28f, fill)
                    text.color = Retro.withAlpha(tint(p, Retro.INK), a * (if (t.done) 0.7f else 1f))
                    c.drawText(txt, tx, midBase(text, lv.nh), text)
                }
            }
            HomeWidgets.GLUCOSE -> {
                if (!env.glucoseOn()) return placeholder(c, p, lv, a, "Glucose")
                val gl = env.glucose
                val gv = gl.value
                val ageMin = if (gv == null) 0 else ((System.currentTimeMillis() - gl.takenAt) / 60000L).toInt()
                val stale = gv == null || ageMin >= 15
                style(text, p, Fonts.body, 15f * d)
                val txt = cased(p, glucoseText(gl, stale, ageMin))
                val noDrop = p.opt.optInt("look", 0) == 1
                val dr = 4.2f * d
                val cy = 8f * d + 1.7f * d // the drop's middle (its point reaches higher than its round)
                val tx = if (noDrop) 0f else 2f * dr + 7f * d
                lv.nw = tx + text.measureText(txt)
                lv.nh = 16f * d
                if (c != null) {
                    val warn = env.glucoseColor(gv)
                    val col = if (warn == Retro.INK) tint(p, Retro.INK) else warn
                    var ga = a * (if (stale) 0.45f else 1f)
                    var anim = false
                    if (gl.urgent) {
                        urgent = true
                        val ph = (frameNow % 1600L) / 1600f
                        val pulse = 0.5f - 0.5f * cos(ph * 2.0 * Math.PI).toFloat()
                        if (!noDrop) {
                            fill.color = Retro.withAlpha(Retro.RETRO_RING[3], a * 0.22f * (0.5f + 0.5f * pulse))
                            c.drawCircle(dr, cy, dr * (2.4f + 1.3f * pulse), fill)
                        }
                        ga *= 0.72f + 0.28f * pulse
                        anim = true
                    }
                    if (noDrop) {
                        text.color = Retro.withAlpha(col, ga)
                        c.drawText(txt, 0f, midBase(text, lv.nh), text)
                        return anim
                    }
                    drop.reset()
                    drop.addCircle(dr, cy + 1.2f * d, dr, Path.Direction.CW)
                    drop.moveTo(dr - dr * 0.86f, cy - 0.6f * d)
                    drop.lineTo(dr, cy - dr * 2.1f)
                    drop.lineTo(dr + dr * 0.86f, cy - 0.6f * d)
                    drop.close()
                    fill.color = Retro.withAlpha(col, ga)
                    c.drawPath(drop, fill)
                    text.color = Retro.withAlpha(col, ga)
                    c.drawText(txt, tx, midBase(text, lv.nh), text)
                    return anim
                }
            }
            HomeWidgets.MUSIC -> {
                if (!hasMusic()) return placeholder(c, p, lv, a, "Music shows here")
                lv.showsMusic = true
                lv.nw = musicLine(c, p, g, 15f * d, a)
                lv.nh = 19f * d
            }
            HomeWidgets.COUNTDOWN -> {
                val cd = env.countdown() ?: return placeholder(c, p, lv, a, "A pinned countdown shows here")
                lv.day = cd.day
                lv.showsMusic = false
                lv.nw = countdownLine(c, p, cd, 15f * d, a, 0f)
                lv.nh = 19f * d
            }
            HomeWidgets.NOW -> return renderNow(c, p, a, lv)
            HomeWidgets.VERSE -> {
                val v = env.verse() ?: return placeholder(c, p, lv, a, "Turn on the daily verse in Settings")
                val w = if (p.w > 0f) p.w * d else (view.width - 2f * padX) * 0.84f / max(1f, p.scale)
                style(versePaint, p, italicDisplay(), 15f * d)
                val quoted = p.opt.optBoolean("quotes", false)
                val noRef = p.opt.optInt("ref", 0) == 1
                val shown = cased(p, if (quoted) "\u201C$v\u201D" else v)
                val key = "$shown|${w.toInt()}|${p.align}|${System.identityHashCode(versePaint.typeface)}|${p.case}"
                var lay = lv.lay
                if (lay == null || lv.layKey != key) {
                    lay = StaticLayout.Builder.obtain(shown, 0, shown.length, versePaint, max(1, w.toInt()))
                        .setAlignment(when (p.align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL })
                        .setLineSpacing(3f * d, 1f)
                        .setMaxLines(6)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build()
                    lv.lay = lay
                    lv.layKey = key
                }
                val refBase = 2f * d + lay!!.height + 18f * d
                lv.nw = w
                lv.nh = if (noRef) 2f * d + lay.height + 4f * d else refBase + 4f * d
                if (c != null) {
                    versePaint.color = Retro.withAlpha(tint(p, Retro.INK), a * 0.78f)
                    c.save()
                    c.translate(0f, 2f * d)
                    lay.draw(c)
                    c.restore()
                    if (noRef) return false
                    style(small, p, Fonts.bodyMedium, 12f * d)
                    if (p.font == 7) small.typeface = Fonts.bodyMedium
                    val ref = when (p.case) { 2 -> (env.verseRef() ?: "").lowercase(); else -> env.verseRef() ?: "" }
                    val rw = small.measureText(ref)
                    val rx = when (p.align) { 1 -> (w - rw) / 2f; 2 -> w - rw; else -> 0f }
                    small.color = Retro.withAlpha(tint(p, Retro.DIM), a)
                    c.drawText(ref, rx, refBase, small)
                }
            }
            HomeWidgets.WEEK -> return renderWeek(c, p, a, lv)
            HomeWidgets.NEXT_EVENT -> return renderEvents(c, p, a, lv)
            HomeWidgets.ALARM -> return renderAlarm(c, p, a, lv)
            HomeWidgets.WEATHER_DETAIL -> return renderWeatherDetail(c, p, a, lv)
            HomeWidgets.MOON -> return renderMoon(c, p, a, lv)
            HomeWidgets.SUN -> return renderSun(c, p, a, lv)
            HomeWidgets.GLUCOSE_GRAPH -> return renderGlucoseGraph(c, p, a, lv)
            HomeWidgets.STEPS -> return renderSteps(c, p, a, lv)
            HomeWidgets.PLAYER -> return renderPlayer(c, p, a, lv)
            HomeWidgets.TEXT -> return renderText(c, p, a, lv)
            HomeWidgets.BUTTONS -> return renderButtons(c, p, a, lv)
            HomeWidgets.APPWIDGET -> return renderAppWidget(c, p, a, lv)
            HomeWidgets.DIVIDER -> return renderDivider(c, p, a, lv)
            HomeWidgets.SPACER -> return renderSpacer(c, p, a, lv)
            HomeWidgets.DOODLE -> {
                val w = p.opt.optDouble("w", 0.0).toFloat()
                val h = p.opt.optDouble("h", 0.0).toFloat()
                val doodle = Doodles.get(view.context, p.opt.optString("doodle")) { view.invalidate() }
                if (w <= 0f || h <= 0f) return placeholder(c, p, lv, a, "Drawing")
                lv.nw = w * d
                lv.nh = h * d
                if (c != null) doodle?.draw(c, d, p.scale * lv.fit, a, if (p.color == 0) null else tint(p, Retro.INK))
            }
            else -> return placeholder(c, p, lv, a, HomeWidgets.kind(p.type).name)
        }
        return false
    }

    /** An empty piece: nothing at all on the home screen; while editing, a faint note of what it is. */
    private fun placeholder(c: Canvas?, p: Piece, lv: Live, a: Float, label: String): Boolean {
        lv.empty = true
        if (!editing) {
            lv.nw = 0f
            lv.nh = 0f
            return false
        }
        style(text, p, Fonts.body, 14f * d)
        lv.nw = text.measureText(label)
        lv.nh = 19f * d
        if (c != null) {
            text.color = Retro.withAlpha(Retro.FAINT, a)
            c.drawText(label, 0f, 15f * d, text)
        }
        return false
    }

    private fun hasMusic(): Boolean {
        val g = env.glance
        // Paused music stays (dimmed) for ten minutes, so you can hold it to resume.
        val recently = g.playing || (g.pausedAt > 0L && System.currentTimeMillis() - g.pausedAt < 10L * 60 * 1000)
        return env.showMusic() && recently && !g.trackTitle.isNullOrBlank()
    }

    private val period = 8000L

    /** Music and the countdown on one line, rolling gently between them every few seconds. */
    private fun renderNow(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val g = env.glance
        val music = hasMusic()
        val cd = env.countdown()
        lv.nh = 19f * d
        if (!music && cd == null) return placeholder(c, p, lv, a, "Music and countdowns show here")
        lv.day = cd?.day
        if (!music || cd == null) {
            lv.showsMusic = music
            lv.nw = if (music) musicLine(c, p, g, 15f * d, a) else countdownLine(c, p, cd!!, 15f * d, a, 0f)
            return false
        }
        val now = System.currentTimeMillis()
        val curMusic = (now / period) % 2 == 0L
        val into = now % period
        val t = if (into < 560L) easeOut(into / 560f) else 1f
        lv.showsMusic = curMusic
        lv.nw = max(musicLine(null, p, g, 0f, 0f), countdownLine(null, p, cd, 0f, 0f, 0f))
        if (c == null) return false
        if (t < 1f) {
            if (curMusic) countdownLine(c, p, cd, 15f * d - 12f * d * t, a * (1f - t), 0f)
            else musicLine(c, p, g, 15f * d - 12f * d * t, a * (1f - t))
        } else if (!env.snapshotting()) {
            env.redrawIn(period - into)
        }
        if (curMusic) musicLine(c, p, g, 15f * d + 12f * d * (1f - t), a * t)
        else countdownLine(c, p, cd, 15f * d + 12f * d * (1f - t), a * t, 0f)
        return t < 1f
    }

    /** How long a line can run: to the screen's margin from where it starts (not past the edge). */
    private fun lineMax(p: Piece): Float {
        val w = view.width.toFloat()
        val room = when (p.align) {
            1 -> 2f * min(p.x, 1f - p.x) * w - 2f * padX
            2 -> p.x * w - padX
            else -> (1f - p.x) * w - padX
        }
        return max(80f * d, min(w - 2f * padX, room) / max(0.3f, p.scale) - 24f * d)
    }

    /** What's playing: little bars and the song. Returns its width. */
    private fun musicLine(c: Canvas?, p: Piece, g: Glance, y: Float, alpha: Float): Float {
        style(text, p, Fonts.body, 14f * d)
        val shown = ell(cased(p, g.trackLine), text, lineMax(p))
        val icons = p.opt.optBoolean("icons", true)
        val w = (if (icons) 22f * d else 0f) + text.measureText(shown)
        if (c == null || alpha <= 0.01f) return w
        haloFade(alpha)
        val ma = if (g.playing) 1f else 0.45f
        if (!icons) {
            text.color = Retro.withAlpha(tint(p, Retro.INK), alpha * 0.9f * (0.4f + 0.6f * ma))
            c.drawText(shown, 0f, y, text)
            haloFade(1f)
            return w
        }
        val accent = if (p.color == 0) Retro.RING[1] else tint(p, Retro.RING[1])
        for (k in bars.indices) {
            fill.color = Retro.withAlpha(accent, alpha * ma)
            val h = 12f * d * bars[k]
            tmp.set(k * 5f * d, y - h, k * 5f * d + 3f * d, y)
            c.drawRoundRect(tmp, 1.5f * d, 1.5f * d, fill)
        }
        text.color = Retro.withAlpha(tint(p, Retro.INK), alpha * 0.9f * (0.4f + 0.6f * ma))
        c.drawText(shown, 22f * d, y, text)
        haloFade(1f)
        return w
    }

    /** A pinned countdown: a small ring that fills as the day nears, and a quiet line. Returns its width. */
    private fun countdownLine(c: Canvas?, p: Piece, cd: Countdowns.Line, y: Float, alpha: Float, slide: Float): Float {
        style(text, p, Fonts.body, 14f * d)
        val shown = ell(cased(p, cd.text), text, lineMax(p))
        val icons = p.opt.optBoolean("icons", true)
        val tx = if (icons) 20f * d else 0f
        val w = tx + text.measureText(shown)
        if (c == null || alpha <= 0.01f) return w
        haloFade(alpha)
        if (!icons) {
            text.color = Retro.withAlpha(tint(p, Retro.INK), alpha * 0.84f)
            c.drawText(shown, 0f, y, text)
            haloFade(1f)
            return w
        }
        val rx = 6f * d
        val ry = y - 5.5f * d
        val rr = 5.5f * d * (1f - 0.4f * slide)
        stroke.strokeWidth = 1.6f * d
        stroke.color = Retro.withAlpha(Retro.INK, alpha * 0.22f)
        c.drawCircle(rx, ry, rr, stroke)
        stroke.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else tint(p, Retro.RING[1]), alpha)
        arc.set(rx - rr, ry - rr, rx + rr, ry + rr)
        c.drawArc(arc, -90f, 360f * max(0.04f, cd.progress) * (1f - slide), false, stroke)
        text.color = Retro.withAlpha(tint(p, Retro.INK), alpha * 0.84f)
        c.drawText(shown, 20f * d, y, text)
        haloFade(1f)
        return w
    }

    // The clock: when the minute changes, the digits that changed roll over like a flip counter.
    private var clockShown = ""
    private var clockPrev = ""
    private var clockRollAt = 0L

    /** Notices the minute changing (before layout, so the width can ease over too). */
    private fun noteClock() {
        val time = timeStr
        if (time != clockShown) {
            if (clockShown.isNotEmpty()) {
                clockPrev = clockShown
                clockRollAt = frameNow
            }
            clockShown = time
        }
    }

    /** 0→1 over a roll; 1 when the clock is still. */
    private fun clockRoll(): Float =
        if (clockPrev.isEmpty()) 1f else ((frameNow - clockRollAt) / ROLL_MS.toFloat()).coerceIn(0f, 1f)

    /**
     * The clock's halo at [f] of its strength. Android doesn't fade a see-through shadow with the text's
     * alpha, so a rolling digit fading out kept its full dark halo (a smudge sliding up) and the incoming
     * one's halo showed up before the digit did.
     */
    private fun clockHalo(f: Float) {
        if (shadowS <= 0.01f) return
        clockPaint.setShadowLayer(9f * d, 0f, 1.5f * d, Retro.withAlpha(Retro.BG, min(0.8f, shadowS * 1.5f) * f.coerceIn(0f, 1f)))
    }

    /**
     * Where digit [i] of [s] sits when the whole time is drawn in one go (kerning included), so the
     * digits drawn one by one during a roll land exactly where the still clock puts them: no nudge at the end.
     */
    private fun xAt(s: String, i: Int): Float = clockPaint.getRunAdvance(s, 0, s.length, 0, s.length, false, i)

    /** The same for the other clock faces' paint. */
    private fun faceHalo(f: Float) {
        if (shadowS <= 0.01f) return
        faceText.setShadowLayer(8f * d, 0f, 1f * d, Retro.withAlpha(Retro.BG, min(0.8f, shadowS * 1.5f) * f.coerceIn(0f, 1f)))
    }

    private fun drawClock(c: Canvas, base: Float, color: Int, a: Float, w: Float): Boolean {
        noteClock()
        val time = timeStr
        clockPaint.color = Retro.withAlpha(color, a)
        val el = frameNow - clockRollAt
        if (clockPrev.isEmpty() || el >= ROLL_MS) {
            c.drawText(time, 0f, base, clockPaint)
            return false
        }
        clockPaint.getFontMetrics(fm)
        val h = -fm.ascent * 0.92f
        val n = max(time.length, clockPrev.length)
        // Digits that stay put are drawn outside the clip, so their halo is never cut off mid-roll
        // (it used to pop back in when the minute finished).
        for (k in 0 until n) {
            val ni = k - (n - time.length)
            val oi = k - (n - clockPrev.length)
            if (ni >= 0 && oi >= 0 && time[ni] == clockPrev[oi]) c.drawText(time, ni, ni + 1, xAt(time, ni), base, clockPaint)
        }
        // Rolling digits stay inside the clock's band, with room for their halo.
        val pad = if (shadowS > 0.01f) 12f * d else 0f
        c.save()
        c.clipRect(-12f * d - pad, base + fm.ascent - 2f * d - pad, w + 80f * d, base + fm.descent + pad)
        for (k in 0 until n) {
            // Line both times up on the right, so "9:59" → "10:00" rolls the right digits.
            val ni = k - (n - time.length)
            val oi = k - (n - clockPrev.length)
            val nc = if (ni >= 0) time[ni] else ' '
            val oc = if (oi >= 0) clockPrev[oi] else ' '
            if (nc == oc) continue
            val nx = if (ni >= 0) xAt(time, ni) else 0f
            val ox = if (oi >= 0) xAt(clockPrev, oi) else 0f
            val delay = (n - 1 - k) * 90L
            val t = ((el - delay) / 430f).coerceIn(0f, 1f)
            val e = easeOutBack(t)
            if (oi >= 0 && oc != ' ') {
                clockPaint.color = Retro.withAlpha(color, a * (1f - t))
                clockHalo(1f - t)
                c.drawText(clockPrev, oi, oi + 1, ox, base - h * e, clockPaint)
            }
            if (ni >= 0 && nc != ' ') {
                val ia = min(1f, t * 1.6f)
                clockPaint.color = Retro.withAlpha(color, a * ia)
                clockHalo(ia)
                c.drawText(time, ni, ni + 1, nx, base + h * (1f - e), clockPaint)
            }
            clockPaint.color = Retro.withAlpha(color, a)
        }
        clockHalo(1f)
        c.restore()
        return true
    }

    // ================================================================ clock faces

    private val faceText = TextPaint(Paint.ANTI_ALIAS_FLAG)

    private fun renderClock(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val cf = env.store.clockFont
        val face = p.opt.optInt("face", HomeWidgets.FACE_DIGITS)
        val color = tint(p, Retro.INK)
        when (face) {
            HomeWidgets.FACE_WORDS -> {
                style(faceText, p, Fonts.display, 34f * d)
                val words = cased(p, clockWords())
                val w = if (p.w > 0f) p.w * d else 250f * d
                if (words != lv.shown) {
                    if (lv.shown.isNotEmpty()) { lv.prev = lv.shown; lv.changedAt = frameNow; lv.lay2 = lv.lay }
                    lv.shown = words
                    lv.lay = null
                }
                val key = "$words|${w.toInt()}|${p.align}|${System.identityHashCode(faceText.typeface)}"
                var lay = lv.lay
                if (lay == null || lv.layKey != key) {
                    lay = textLayout(words, faceText, w, p.align, 4)
                    lv.lay = lay
                    lv.layKey = key
                }
                lv.nw = w
                lv.nh = max(lay!!.height.toFloat(), lv.lay2?.height?.toFloat() ?: 0f)
                if (c == null) return false
                val t = ((frameNow - lv.changedAt) / 700f).coerceIn(0f, 1f)
                val e = easeOut(t)
                val old = lv.lay2
                if (t >= 1f) lv.lay2 = null
                if (t < 1f && old != null) {
                    faceText.color = Retro.withAlpha(color, a * (1f - e))
                    faceHalo(1f - e)
                    c.save(); c.translate(0f, -10f * d * e); old.draw(c); c.restore()
                }
                val na = if (old != null && t < 1f) e else 1f
                faceText.color = Retro.withAlpha(color, a * na)
                faceHalo(na)
                c.save(); c.translate(0f, 10f * d * (1f - (if (old != null) e else 1f))); lay.draw(c); c.restore()
                faceHalo(1f)
                return t < 1f && old != null
            }
            HomeWidgets.FACE_DIAL -> {
                val size = 120f * d
                lv.nw = size
                lv.nh = size
                if (c == null) return false
                val cx = size / 2f
                val cy = size / 2f
                val r = size / 2f - 3f * d
                stroke.strokeWidth = 1.5f * d
                stroke.color = Retro.withAlpha(color, a * 0.26f)
                c.drawCircle(cx, cy, r, stroke)
                stroke.strokeCap = Paint.Cap.ROUND
                for (k in 0 until 12) {
                    val ang = Math.toRadians(k * 30.0 - 90.0)
                    val major = k % 3 == 0
                    val r0 = r - (if (major) 11f else 7f) * d
                    stroke.strokeWidth = (if (major) 2.2f else 1.3f) * d
                    stroke.color = Retro.withAlpha(color, a * (if (major) 0.75f else 0.4f))
                    c.drawLine(cx + r0 * kotlin.math.cos(ang).toFloat(), cy + r0 * kotlin.math.sin(ang).toFloat(),
                        cx + (r - 3f * d) * kotlin.math.cos(ang).toFloat(), cy + (r - 3f * d) * kotlin.math.sin(ang).toFloat(), stroke)
                }
                val cal = java.util.Calendar.getInstance()
                val mins = cal.get(java.util.Calendar.MINUTE).toFloat()
                val hours = (cal.get(java.util.Calendar.HOUR) + mins / 60f)
                // The minute hand eases on to each new minute.
                if (timeStr != lv.shown) {
                    if (lv.shown.isNotEmpty()) lv.changedAt = frameNow
                    lv.shown = timeStr
                }
                val t = ((frameNow - lv.changedAt) / 600f).coerceIn(0f, 1f)
                val mAng = (mins - (1f - easeOutBack(t)).coerceIn(-0.2f, 1f)) * 6f
                hand(c, cx, cy, hours * 30f, r * 0.52f, 4.2f * d, Retro.withAlpha(color, a))
                hand(c, cx, cy, mAng, r * 0.8f, 2.6f * d, Retro.withAlpha(color, a * 0.92f))
                stroke.strokeCap = Paint.Cap.BUTT
                fill.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else color, a)
                c.drawCircle(cx, cy, 4f * d, fill)
                return t < 1f && lv.changedAt > 0L
            }
            HomeWidgets.FACE_FLIP -> {
                faceText.typeface = if (p.font == 0) Fonts.displayBig else face(p, Fonts.displayBig)
                faceText.textSize = 58f * d
                faceText.letterSpacing = 0f
                val parts = timeStr.split(':')
                val hh = parts.getOrElse(0) { "" }
                val mm = parts.getOrElse(1) { "" }
                val cw = faceText.measureText("88") + 22f * d
                val ch = 80f * d
                val gap = 8f * d
                lv.nw = cw * 2 + gap
                lv.nh = ch
                if (c == null) return false
                if (timeStr != lv.shown) {
                    if (lv.shown.isNotEmpty()) { lv.prev = lv.shown; lv.changedAt = frameNow }
                    lv.shown = timeStr
                }
                val old = lv.prev.split(':')
                val t = ((frameNow - lv.changedAt) / 520f).coerceIn(0f, 1f)
                var moving = false
                for (k in 0..1) {
                    val x0 = k * (cw + gap)
                    tmp.set(x0, 0f, x0 + cw, ch)
                    fill.color = Retro.withAlpha(Retro.BG, 0.5f * a)
                    c.drawRoundRect(tmp, 12f * d, 12f * d, fill)
                    stroke.strokeWidth = 1f * d
                    stroke.color = Retro.withAlpha(Retro.INK, 0.12f * a)
                    c.drawRoundRect(tmp, 12f * d, 12f * d, stroke)
                    val now = if (k == 0) hh else mm
                    val before = old.getOrElse(k) { now }
                    faceText.getFontMetrics(fm)
                    val base = ch / 2f - (fm.ascent + fm.descent) / 2f
                    c.save()
                    c.clipRect(tmp)
                    if (before != now && t < 1f && lv.changedAt > 0L) {
                        val e = easeOutBack(t)
                        faceText.color = Retro.withAlpha(color, a * (1f - t))
                        faceHalo(1f - t)
                        c.drawText(before, x0 + (cw - faceText.measureText(before)) / 2f, base - ch * 0.6f * e, faceText)
                        faceText.color = Retro.withAlpha(color, a * min(1f, t * 1.6f))
                        faceHalo(min(1f, t * 1.6f))
                        c.drawText(now, x0 + (cw - faceText.measureText(now)) / 2f, base + ch * 0.6f * (1f - e), faceText)
                        faceHalo(1f)
                        moving = true
                    } else {
                        faceText.color = Retro.withAlpha(color, a)
                        c.drawText(now, x0 + (cw - faceText.measureText(now)) / 2f, base, faceText)
                    }
                    c.restore()
                    // The fold across the middle.
                    fill.color = Retro.withAlpha(Retro.BG, 0.55f * a)
                    c.drawRect(x0, ch / 2f - 0.8f * d, x0 + cw, ch / 2f + 0.8f * d, fill)
                }
                return moving
            }
            HomeWidgets.FACE_STACKED -> {
                faceText.typeface = if (p.font == 0) Fonts.clock(cf) else face(p, Fonts.displayBig)
                faceText.textSize = 80f * d
                faceText.letterSpacing = -0.02f
                val parts = timeStr.split(':')
                val hh = parts.getOrElse(0) { "" }.padStart(2, '0')
                val mm = parts.getOrElse(1) { "" }
                val asc = faceText.textSize * 0.74f
                val step = faceText.textSize * 0.84f
                val wh = faceText.measureText(hh)
                val wm = faceText.measureText(mm)
                lv.nw = max(wh, wm)
                lv.nh = asc + step + 2f * d
                if (c == null) return false
                fun x(w: Float) = when (p.align) { 1 -> (lv.nw - w) / 2f; 2 -> lv.nw - w; else -> 0f }
                faceText.color = Retro.withAlpha(color, a)
                c.drawText(hh, x(wh), asc, faceText)
                faceText.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else color, a)
                c.drawText(mm, x(wm), asc + step, faceText)
                return false
            }
            HomeWidgets.FACE_RING -> {
                val size = 124f * d
                lv.nw = size
                lv.nh = size
                if (c == null) return false
                val cx = size / 2f
                val cy = size / 2f
                val r = size / 2f - 4f * d
                stroke.strokeWidth = 3f * d
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.color = Retro.withAlpha(color, a * 0.15f)
                c.drawCircle(cx, cy, r, stroke)
                val ms = System.currentTimeMillis()
                val sec = (ms / 1000L % 60L).toInt()
                stroke.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else color, a)
                arc.set(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(arc, -90f, 6f * max(0.5f, sec.toFloat()), false, stroke)
                stroke.strokeCap = Paint.Cap.BUTT
                faceText.typeface = if (p.font == 0) Fonts.clock(cf) else face(p, Fonts.displayBig)
                faceText.textSize = 36f * d
                faceText.letterSpacing = 0f
                faceText.color = Retro.withAlpha(color, a)
                faceText.getFontMetrics(fm)
                c.drawText(timeStr, cx - faceText.measureText(timeStr) / 2f, cy - (fm.ascent + fm.descent) / 2f, faceText)
                // Ticks over once a second; nothing redraws in between.
                if (!env.snapshotting()) env.redrawIn(1000L - ms % 1000L + 5L)
                return false
            }
            else -> {
                val idx = if (p.font == 0) cf else p.font - 1
                clockPaint.typeface = if (p.font == 0) Fonts.clock(cf) else face(p, Fonts.displayBig)
                clockPaint.textSize = (if (idx == 1 || idx == 3) 76f else 88f) * d
                val asc = clockPaint.textSize * 0.74f
                noteClock()
                // "9:59" → "10:00" is wider: ease the width (and the shade behind it) over with the roll instead of jumping.
                val newW = clockPaint.measureText(timeStr)
                val r = clockRoll()
                lv.nw = if (r < 1f) {
                    val oldW = clockPaint.measureText(clockPrev)
                    oldW + (newW - oldW) * easeOut(min(1f, r * 1.6f))
                } else newW
                lv.nh = asc + 2f * d
                if (c != null) return drawClock(c, asc, color, a, lv.nw)
                return false
            }
        }
    }

    private fun hand(c: Canvas, cx: Float, cy: Float, deg: Float, len: Float, w: Float, col: Int) {
        val ang = Math.toRadians(deg - 90.0)
        stroke.strokeWidth = w
        stroke.color = col
        stroke.strokeCap = Paint.Cap.ROUND
        c.drawLine(cx - len * 0.12f * kotlin.math.cos(ang).toFloat(), cy - len * 0.12f * kotlin.math.sin(ang).toFloat(),
            cx + len * kotlin.math.cos(ang).toFloat(), cy + len * kotlin.math.sin(ang).toFloat(), stroke)
    }

    private val ONES = arrayOf("", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven",
        "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val TENS = arrayOf("", "", "twenty", "thirty", "forty", "fifty")

    private fun num(n: Int): String = if (n < 20) ONES[n] else TENS[n / 10] + (if (n % 10 != 0) "-" + ONES[n % 10] else "")

    /** "quarter past nine", "twenty-one to ten", "nine o'clock". */
    private fun clockWords(): String {
        val cal = java.util.Calendar.getInstance()
        val h = cal.get(java.util.Calendar.HOUR)
        val m = cal.get(java.util.Calendar.MINUTE)
        fun hour(x: Int) = num(((x % 12) + 12) % 12).ifEmpty { "twelve" }
        return when {
            m == 0 -> "${hour(h)} o'clock"
            m == 15 -> "quarter past ${hour(h)}"
            m == 30 -> "half past ${hour(h)}"
            m == 45 -> "quarter to ${hour(h + 1)}"
            m < 30 -> "${num(m)} past ${hour(h)}"
            else -> "${num(60 - m)} to ${hour(h + 1)}"
        }
    }

    private fun textLayout(text: String, tp: TextPaint, w: Float, align: Int, lines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, tp, max(1, w.toInt()))
            .setAlignment(when (align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL })
            .setLineSpacing(2f * d, 1f)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    // ================================================================ calendar pieces

    private fun calReady(): Boolean {
        val ctx = view.context
        if (!PieceData.hasCalendar(ctx)) return false
        PieceData.ensureCalendar(ctx, env.store) { view.invalidate() }
        return true
    }

    private var timeOnlyFmt: java.time.format.DateTimeFormatter? = null
    private var timeOnly24 = false
    /** Times of day, made once per 12/24-hour setting (not every frame). */
    private val timeOnly: java.time.format.DateTimeFormatter
        get() {
            val h24 = DateFormat.is24HourFormat(view.context)
            val f = timeOnlyFmt
            if (f != null && h24 == timeOnly24) return f
            timeOnly24 = h24
            return java.time.format.DateTimeFormatter.ofPattern(if (h24) "H:mm" else "h:mm a").also { timeOnlyFmt = it }
        }

    private fun eventWhen(e: PieceData.Ev): String {
        val now = System.currentTimeMillis()
        val today = java.time.LocalDate.now()
        val day = e.day()
        val dayName = when (day) {
            today -> "Today"
            today.plusDays(1) -> "Tomorrow"
            else -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE", Locale.getDefault()))
        }
        if (e.allDay) return dayName
        if (now >= e.begin && now < e.end) return "Now"
        val t = java.time.Instant.ofEpochMilli(e.begin).atZone(java.time.ZoneId.systemDefault()).format(timeOnly)
        return if (day == today) t else "$dayName $t"
    }

    private fun renderEvents(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        if (!calReady()) return placeholder(c, p, lv, a, "Open the calendar page once to allow events")
        val n = p.opt.optInt("n", 1).coerceIn(1, 3)
        val evs = PieceData.upcoming(n)
        if (evs.isEmpty()) return placeholder(c, p, lv, a, "Nothing coming up this week")
        style(text, p, Fonts.body, 14f * d)
        val lineH = 24f * d
        var w = 0f
        val maxW = lineMax(p)
        if (c != null) { lv.hits.clear(); lv.keys.clear() }
        for ((i, e) in evs.withIndex()) {
            val y = 15f * d + i * lineH
            val whenS = cased(p, eventWhen(e))
            val ww = text.measureText(whenS)
            val title = ell(cased(p, e.title), text, max(40f * d, maxW - ww - 22f * d))
            val lw = 16f * d + ww + 7f * d + text.measureText(title)
            w = max(w, lw)
            if (c != null) {
                fill.color = Retro.withAlpha(e.color, a)
                c.drawCircle(5f * d, y - 5f * d, 3.6f * d, fill)
                text.color = Retro.withAlpha(tint(p, Retro.DIM), a)
                c.drawText(whenS, 16f * d, y, text)
                text.color = Retro.withAlpha(tint(p, Retro.INK), a * 0.92f)
                c.drawText(title, 16f * d + ww + 7f * d, y, text)
                lv.hits.add(RectF(-6f * d, y - 18f * d, lw + 6f * d, y + 6f * d))
                lv.keys.add("day:${e.day()}")
            }
        }
        lv.nw = w
        lv.nh = 19f * d + (evs.size - 1) * lineH
        return false
    }

    private fun weekStart(p: Piece): java.time.LocalDate {
        val today = java.time.LocalDate.now()
        return when (p.opt.optInt("start", 0)) {
            1 -> today.minusDays((today.dayOfWeek.value % 7).toLong())
            2 -> today.minusDays((today.dayOfWeek.value - 1).toLong())
            else -> today
        }
    }

    private fun renderWeek(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val w = (if (p.w > 0f) p.w else 300f) * d
        lv.nw = w
        lv.nh = 54f * d
        if (c == null) return false
        calReady()
        lv.hits.clear(); lv.keys.clear()
        val start = weekStart(p)
        val today = java.time.LocalDate.now()
        val col = w / 7f
        val busy = PieceData.busy
        for (k in 0 until 7) {
            val day = start.plusDays(k.toLong())
            val cx = col * k + col / 2f
            val past = day.isBefore(today)
            val da = a * (if (past) 0.45f else 1f)
            style(small, p, Fonts.bodyMedium, 10.5f * d)
            small.letterSpacing = 0.1f
            val letter = cased(p, day.dayOfWeek.getDisplayName(java.time.format.TextStyle.NARROW, Locale.getDefault()))
            small.color = Retro.withAlpha(tint(p, Retro.DIM), da)
            c.drawText(letter, cx - small.measureText(letter) / 2f, 11f * d, small)
            val numS = day.dayOfMonth.toString()
            if (day == today) {
                fill.color = Retro.withAlpha(tint(p, Retro.INK), a * 0.92f)
                c.drawCircle(cx, 28f * d, 13.5f * d, fill)
                style(text, p, Fonts.bodyMedium, 15f * d)
                text.color = Retro.withAlpha(Retro.BG, a)
            } else {
                style(text, p, Fonts.body, 15f * d)
                text.color = Retro.withAlpha(tint(p, Retro.INK), da * 0.9f)
            }
            text.getFontMetrics(fm)
            c.drawText(numS, cx - text.measureText(numS) / 2f, 28f * d - (fm.ascent + fm.descent) / 2f, text)
            val n = min(3, busy[day] ?: 0)
            if (n > 0) {
                fill.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else tint(p, Retro.RING[1]), da)
                val x0 = cx - (n - 1) * 2.75f * d
                for (j in 0 until n) c.drawCircle(x0 + j * 5.5f * d, 49f * d, 1.7f * d, fill)
            }
            lv.hits.add(RectF(col * k, -6f * d, col * (k + 1), 58f * d))
            lv.keys.add("day:$day")
        }
        return false
    }

    // ================================================================ time and sky

    private fun renderAlarm(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val at = PieceData.nextAlarm(view.context) ?: return placeholder(c, p, lv, a, "No alarm set")
        val z = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
        val day = z.toLocalDate()
        val today = java.time.LocalDate.now()
        val t = z.format(timeOnly)
        val label = cased(p, when (day) {
            today, today.plusDays(1) -> t
            else -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE", Locale.getDefault())) + " " + t
        })
        style(text, p, Fonts.body, 15f * d)
        lv.nw = 22f * d + text.measureText(label)
        lv.nh = 18f * d
        if (c == null) return false
        val col = tint(p, Retro.INK)
        // A little alarm clock: a round face with two bells on top.
        val cx = 8f * d
        val cy = 10f * d
        stroke.strokeWidth = 1.5f * d
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = Retro.withAlpha(col, a * 0.85f)
        c.drawCircle(cx, cy, 6f * d, stroke)
        c.drawLine(cx, cy, cx, cy - 3.2f * d, stroke)
        c.drawLine(cx, cy, cx + 2.4f * d, cy + 1.4f * d, stroke)
        c.drawLine(cx - 6.4f * d, cy - 5.4f * d, cx - 3.6f * d, cy - 7.6f * d, stroke)
        c.drawLine(cx + 6.4f * d, cy - 5.4f * d, cx + 3.6f * d, cy - 7.6f * d, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
        text.color = Retro.withAlpha(col, a * 0.9f)
        c.drawText(label, 22f * d, 14.5f * d, text)
        return false
    }

    private fun sunTimes(): Pair<Float, Float> {
        val st = env.store
        return Night.sunTimes(st.lastLat, st.lastLon, java.util.Calendar.getInstance())
    }

    private fun minutesLabel(m: Float): String {
        val mm = ((m % 1440f) + 1440f) % 1440f
        val t = java.time.LocalTime.of((mm / 60f).toInt() % 24, (mm % 60f).toInt())
        return t.format(timeOnly)
    }

    private fun nowMinutes(): Float {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60f + cal.get(java.util.Calendar.MINUTE)
    }

    private fun renderWeatherDetail(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val g = env.glance
        val w = if (env.showWeather()) g.weather else null
        if (w == null) return placeholder(c, p, lv, a, "Weather detail")
        val temp = w.substringBefore("°", "") + "°"
        val word = cased(p, g.nowWord.ifEmpty { w.substringAfter("° ", "") })
        val hl = cased(p, listOfNotNull(g.high?.let { "H $it°" }, g.low?.let { "L $it°" }).joinToString("  ·  "))
        val rain = g.hours.drop(1).firstOrNull { it.rain >= 30 }
        val (rise, sunset) = sunTimes()
        val nowM = nowMinutes()
        val sun = when {
            nowM < rise -> "Sunrise ${minutesLabel(rise)}"
            nowM < sunset -> "Sunset ${minutesLabel(sunset)}"
            else -> "Sunrise ${minutesLabel(rise)}"
        }
        val bottom = cased(p, (if (rain != null) "Rain ${rain.rain}% around ${rain.label}" else "No rain soon") + "  ·  " + sun)
        faceText.typeface = face(p, Fonts.display)
        faceText.textSize = 46f * d
        faceText.letterSpacing = 0f
        val tw = faceText.measureText(temp)
        val asc = faceText.textSize * 0.74f
        style(text, p, Fonts.body, 15f * d)
        val wordW = text.measureText(word)
        style(small, p, Fonts.bodyMedium, 11.5f * d)
        val hlW = small.measureText(hl)
        val bw = small.measureText(bottom)
        lv.nw = max(tw + 12f * d + max(wordW, hlW), bw)
        lv.nh = asc + 26f * d
        if (c == null) return false
        val fresh = g.weatherAge < 2L * 60 * 60 * 1000
        val fa = a * (if (fresh) 1f else 0.5f)
        faceText.color = Retro.withAlpha(tint(p, Retro.INK), fa)
        c.drawText(temp, 0f, asc, faceText)
        style(text, p, Fonts.body, 15f * d)
        text.color = Retro.withAlpha(tint(p, Retro.INK), fa * 0.92f)
        c.drawText(word, tw + 12f * d, asc * 0.48f, text)
        style(small, p, Fonts.bodyMedium, 11.5f * d)
        small.color = Retro.withAlpha(tint(p, Retro.DIM), fa)
        c.drawText(hl, tw + 12f * d, asc, small)
        c.drawText(bottom, 0f, asc + 22f * d, small)
        return false
    }

    private val moonPath = Path()

    private fun renderMoon(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val age = PieceData.moonAge()
        val showName = p.opt.optBoolean("label", true)
        val r = 13f * d
        val name = cased(p, PieceData.moonName(age))
        val lit = cased(p, "${(PieceData.moonLit(age) * 100).toInt()}% lit")
        style(text, p, Fonts.body, 14f * d)
        val nw = text.measureText(name)
        style(small, p, Fonts.bodyMedium, 11f * d)
        val lw = small.measureText(lit)
        lv.nw = 2f * r + (if (showName) 11f * d + max(nw, lw) else 0f)
        lv.nh = 2f * r
        if (c == null) return false
        val col = tint(p, Retro.INK)
        val cx = r
        val cy = r
        fill.color = Retro.withAlpha(col, a * 0.1f)
        c.drawCircle(cx, cy, r, fill)
        stroke.strokeWidth = 1f * d
        stroke.color = Retro.withAlpha(col, a * 0.28f)
        c.drawCircle(cx, cy, r, stroke)
        // The lit part: a half disc on the lit side, closed off by the terminator (an ellipse).
        val theta = 2.0 * Math.PI * age / 29.530588853
        val waxing = age < 29.530588853 / 2.0
        val th = if (waxing) theta else 2.0 * Math.PI - theta
        val rx = (r * kotlin.math.cos(th)).toFloat()
        moonPath.reset()
        arc.set(cx - r, cy - r, cx + r, cy + r)
        moonPath.arcTo(arc, -90f, 180f, true)
        tmp.set(cx - kotlin.math.abs(rx), cy - r, cx + kotlin.math.abs(rx), cy + r)
        if (rx >= 0f) moonPath.arcTo(tmp, 90f, -180f) else moonPath.arcTo(tmp, 90f, 180f)
        moonPath.close()
        c.save()
        if (!waxing) c.scale(-1f, 1f, cx, cy)
        fill.color = Retro.withAlpha(col, a * 0.92f)
        c.drawPath(moonPath, fill)
        c.restore()
        if (showName) {
            style(text, p, Fonts.body, 14f * d)
            text.color = Retro.withAlpha(col, a * 0.9f)
            c.drawText(name, 2f * r + 11f * d, 11.5f * d, text)
            style(small, p, Fonts.bodyMedium, 11f * d)
            small.color = Retro.withAlpha(tint(p, Retro.DIM), a)
            c.drawText(lit, 2f * r + 11f * d, 25f * d, small)
        }
        return false
    }

    private val sunDash = android.graphics.DashPathEffect(floatArrayOf(3f, 5f), 0f)
    private val dividerDash by lazy { android.graphics.DashPathEffect(floatArrayOf(7f * d, 5f * d), 0f) }

    private fun renderSun(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val w = (if (p.w > 0f) p.w else 170f) * d
        lv.nw = w
        lv.nh = 62f * d
        if (c == null) return false
        val (rise, sunset) = sunTimes()
        val nowM = nowMinutes()
        val col = tint(p, Retro.INK)
        val accent = if (p.color == 0) Retro.RING[1] else col
        val horizon = 44f * d
        val rx = w / 2f - 6f * d
        val ry = 34f * d
        val cx = w / 2f
        arc.set(cx - rx, horizon - ry, cx + rx, horizon + ry)
        stroke.strokeWidth = 1.4f * d
        stroke.pathEffect = sunDash
        stroke.color = Retro.withAlpha(col, a * 0.32f)
        c.drawArc(arc, 180f, 180f, false, stroke)
        stroke.pathEffect = null
        stroke.color = Retro.withAlpha(col, a * 0.18f)
        c.drawLine(0f, horizon, w, horizon, stroke)
        val day = nowM in rise..sunset
        if (day) {
            val f = ((nowM - rise) / max(1f, sunset - rise)).coerceIn(0f, 1f)
            stroke.color = Retro.withAlpha(accent, a * 0.75f)
            stroke.strokeWidth = 2f * d
            c.drawArc(arc, 180f, 180f * f, false, stroke)
            val ang = Math.PI * (1.0 - f)
            val sx = cx + rx * kotlin.math.cos(ang).toFloat()
            val sy = horizon - ry * kotlin.math.sin(ang).toFloat()
            fill.color = Retro.withAlpha(accent, a * 0.22f)
            c.drawCircle(sx, sy, 10f * d, fill)
            fill.color = Retro.withAlpha(accent, a)
            c.drawCircle(sx, sy, 5f * d, fill)
        } else {
            // Night: the sun waits just under the horizon on the side it'll rise.
            fill.color = Retro.withAlpha(accent, a * 0.35f)
            c.drawCircle(cx - rx, horizon + 4f * d, 4f * d, fill)
        }
        style(small, p, Fonts.bodyMedium, 11f * d)
        small.color = Retro.withAlpha(tint(p, Retro.DIM), a)
        val rs = cased(p, minutesLabel(rise))
        val ss = cased(p, minutesLabel(sunset))
        c.drawText(rs, 0f, 60f * d, small)
        c.drawText(ss, w - small.measureText(ss), 60f * d, small)
        return false
    }

    // ================================================================ status

    private val graph = Path()

    private fun renderGlucoseGraph(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        if (!env.glucoseOn()) return placeholder(c, p, lv, a, "Glucose graph")
        val w = (if (p.w > 0f) p.w else 180f) * d
        val h = (if (p.h > 0f) p.h else 56f) * d
        lv.nw = w
        lv.nh = h
        if (c == null) return false
        val gl = env.glucose
        val gv = gl.value
        val ageMin = if (gv == null) 0 else ((System.currentTimeMillis() - gl.takenAt) / 60000L).toInt()
        val stale = gv == null || ageMin >= 15
        style(text, p, Fonts.bodyMedium, 16f * d)
        val label = glucoseText(gl, stale, ageMin)
        val lw = text.measureText(label)
        val gx1 = w - lw - 12f * d
        val hist = gl.history
        val now = System.currentTimeMillis()
        val t0 = now - 3L * 60 * 60 * 1000
        var vmin = (gl.low - 20).toFloat()
        var vmax = (gl.high + 20).toFloat()
        for ((t, v) in hist) { if (t < t0) continue; vmin = min(vmin, v - 10f); vmax = max(vmax, v + 10f) }
        fun yOf(v: Float) = h - 4f * d - (v - vmin) / (vmax - vmin) * (h - 8f * d)
        fun xOf(t: Long) = (t - t0).toFloat() / (now - t0) * gx1
        // Your in-range band.
        fill.color = Retro.withAlpha(Retro.RING[2], a * 0.13f)
        c.drawRect(0f, yOf(gl.high.toFloat()), gx1, yOf(gl.low.toFloat()), fill)
        graph.reset()
        var first = true
        var lx = 0f
        var ly = 0f
        for ((t, v) in hist) {
            if (t < t0) continue
            val x = xOf(t)
            val y = yOf(v.toFloat())
            if (first) graph.moveTo(x, y) else graph.lineTo(x, y)
            first = false
            lx = x; ly = y
        }
        val col = env.glucoseColor(gv)
        if (!first) {
            stroke.strokeWidth = 2f * d
            stroke.strokeJoin = Paint.Join.ROUND
            stroke.color = Retro.withAlpha(tint(p, Retro.INK), a * 0.8f)
            c.drawPath(graph, stroke)
            fill.color = Retro.withAlpha(col, a)
            c.drawCircle(lx, ly, 3.4f * d, fill)
        }
        text.color = Retro.withAlpha(if (col == Retro.INK) tint(p, Retro.INK) else col, a * (if (stale) 0.5f else 1f))
        text.getFontMetrics(fm)
        c.drawText(label, w - lw, h / 2f - (fm.ascent + fm.descent) / 2f, text)
        return false
    }

    private fun renderSteps(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val ctx = view.context
        if (!PieceData.stepsSupported()) return placeholder(c, p, lv, a, "Steps need Android 14 or newer")
        style(text, p, Fonts.body, 15f * d)
        val granted = PieceData.hasSteps(ctx)
        if (granted) PieceData.ensureSteps(ctx) { view.invalidate() }
        val n = PieceData.steps
        val goal = p.opt.optInt("goal", 8000).coerceAtLeast(1000)
        val label = cased(p, when {
            !granted -> "Tap to show your steps"
            n == null -> "Steps…"
            else -> String.format(Locale.getDefault(), "%,d steps", n)
        })
        lv.nw = 24f * d + text.measureText(label)
        lv.nh = 18f * d
        if (c == null) return false
        val col = tint(p, Retro.INK)
        val accent = if (p.color == 0) Retro.RING[1] else col
        val rr = 7f * d
        stroke.strokeWidth = 2f * d
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = Retro.withAlpha(col, a * 0.2f)
        c.drawCircle(rr + 1f * d, 9f * d, rr, stroke)
        if (n != null) {
            stroke.color = Retro.withAlpha(accent, a)
            arc.set(1f * d, 9f * d - rr, 1f * d + 2f * rr, 9f * d + rr)
            c.drawArc(arc, -90f, 360f * (n.toFloat() / goal).coerceIn(0.02f, 1f), false, stroke)
        }
        stroke.strokeCap = Paint.Cap.BUTT
        text.color = Retro.withAlpha(col, a * (if (granted) 0.9f else 0.6f))
        c.drawText(label, 24f * d, 14.5f * d, text)
        return false
    }

    // ================================================================ music and controls

    /** A press on a button inside a piece: it dips and springs back. */
    private fun pressScale(lv: Live, key: String): Float {
        if (lv.pressKey != key) return 1f
        val t = ((frameNow - lv.pressAt) / 300f).coerceIn(0f, 1f)
        if (t >= 1f) return 1f
        return 1f - 0.16f * kotlin.math.sin(t * Math.PI).toFloat()
    }

    private fun pressing(lv: Live) = lv.pressKey.isNotEmpty() && frameNow - lv.pressAt < 320L

    private fun renderPlayer(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val g = env.glance
        if (!g.hasPlayer || g.trackTitle.isNullOrBlank()) return placeholder(c, p, lv, a, "Mini player (shows when music plays)")
        val w = 268f * d
        val h = 50f * d
        lv.nw = w
        lv.nh = h
        if (c == null) return false
        lv.hits.clear(); lv.keys.clear()
        val bx0 = w - 3 * 40f * d
        style(text, p, Fonts.bodyMedium, 14f * d)
        val title = ell(cased(p, g.trackTitle ?: ""), text, bx0 - 10f * d)
        text.color = Retro.withAlpha(tint(p, Retro.INK), a * (if (g.playing) 1f else 0.7f))
        c.drawText(title, 0f, 20f * d, text)
        val artist = g.trackArtist
        if (!artist.isNullOrBlank()) {
            style(small, p, Fonts.body, 12f * d)
            small.letterSpacing = 0f
            small.color = Retro.withAlpha(tint(p, Retro.DIM), a)
            c.drawText(ell(cased(p, artist), small, bx0 - 10f * d), 0f, 38f * d, small)
        }
        val keys = arrayOf("prev", "play", "next")
        for (k in 0..2) {
            val cx = bx0 + k * 40f * d + 20f * d
            val cy = h / 2f
            val s = pressScale(lv, keys[k])
            c.save()
            c.scale(s, s, cx, cy)
            if (k == 1) {
                fill.color = Retro.withAlpha(tint(p, Retro.INK), a)
                c.drawCircle(cx, cy, 17f * d, fill)
            }
            mediaGlyph(c, k, cx, cy, if (k == 1) Retro.withAlpha(Retro.BG, a) else Retro.withAlpha(tint(p, Retro.INK), a * 0.85f), g.playing)
            c.restore()
            lv.hits.add(RectF(cx - 20f * d, -4f * d, cx + 20f * d, h + 4f * d))
            lv.keys.add(keys[k])
        }
        return pressing(lv)
    }

    private val glyph = Path()

    /** 0 previous, 1 play/pause, 2 next. */
    private fun mediaGlyph(c: Canvas, kind: Int, cx: Float, cy: Float, col: Int, playing: Boolean) {
        fill.color = col
        val s = 6f * d
        glyph.reset()
        when (kind) {
            1 -> if (playing) {
                c.drawRoundRect(cx - s * 0.75f, cy - s, cx - s * 0.2f, cy + s, 1.2f * d, 1.2f * d, fill)
                c.drawRoundRect(cx + s * 0.2f, cy - s, cx + s * 0.75f, cy + s, 1.2f * d, 1.2f * d, fill)
                return
            } else {
                glyph.moveTo(cx - s * 0.55f, cy - s); glyph.lineTo(cx + s, cy); glyph.lineTo(cx - s * 0.55f, cy + s); glyph.close()
            }
            0 -> {
                glyph.moveTo(cx + s * 0.8f, cy - s * 0.8f); glyph.lineTo(cx - s * 0.4f, cy); glyph.lineTo(cx + s * 0.8f, cy + s * 0.8f); glyph.close()
                c.drawRect(cx - s * 0.85f, cy - s * 0.8f, cx - s * 0.45f, cy + s * 0.8f, fill)
            }
            else -> {
                glyph.moveTo(cx - s * 0.8f, cy - s * 0.8f); glyph.lineTo(cx + s * 0.4f, cy); glyph.lineTo(cx - s * 0.8f, cy + s * 0.8f); glyph.close()
                c.drawRect(cx + s * 0.45f, cy - s * 0.8f, cx + s * 0.85f, cy + s * 0.8f, fill)
            }
        }
        c.drawPath(glyph, fill)
    }

    private fun renderButtons(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val items = buttonItems(p)
        val size = 42f * d
        val gap = 10f * d
        lv.nw = items.size * size + (items.size - 1).coerceAtLeast(0) * gap
        lv.nh = size
        if (items.isEmpty()) return placeholder(c, p, lv, a, "Pick some buttons")
        if (c == null) return false
        lv.hits.clear(); lv.keys.clear()
        val ctx = view.context
        for ((i, key) in items.withIndex()) {
            val cx = i * (size + gap) + size / 2f
            val cy = size / 2f
            val on = when (key) { "torch" -> PieceData.torchOn; "dnd" -> PieceData.dndOn(ctx); else -> false }
            val s = pressScale(lv, key)
            c.save()
            c.scale(s, s, cx, cy)
            if (on) {
                fill.color = Retro.withAlpha(if (p.color == 0) Retro.RING[1] else tint(p, Retro.RING[1]), a)
                c.drawCircle(cx, cy, size / 2f, fill)
            } else {
                fill.color = Retro.withAlpha(Retro.BG, a * 0.4f)
                c.drawCircle(cx, cy, size / 2f, fill)
                stroke.strokeWidth = 1f * d
                stroke.color = Retro.withAlpha(Retro.INK, a * 0.2f)
                c.drawCircle(cx, cy, size / 2f - 0.5f * d, stroke)
            }
            buttonGlyph(c, key, cx, cy, if (on) Retro.withAlpha(Retro.BG, a) else Retro.withAlpha(tint(p, Retro.INK), a * 0.9f))
            c.restore()
            lv.hits.add(RectF(cx - size / 2f - gap / 2f, -6f * d, cx + size / 2f + gap / 2f, size + 6f * d))
            lv.keys.add(key)
        }
        return pressing(lv)
    }

    fun buttonItems(p: Piece): List<String> =
        p.opt.optString("items", "torch,dnd").split(',').map { it.trim() }.filter { it in HomeWidgets.BUTTON_KEYS }

    private fun buttonGlyph(c: Canvas, key: String, cx: Float, cy: Float, col: Int) {
        stroke.color = col
        stroke.strokeWidth = 1.7f * d
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        fill.color = col
        val u = d
        when (key) {
            "torch" -> {
                glyph.reset()
                glyph.moveTo(cx - 5f * u, cy - 8f * u); glyph.lineTo(cx + 5f * u, cy - 8f * u)
                glyph.lineTo(cx + 3f * u, cy - 3f * u); glyph.lineTo(cx + 3f * u, cy + 8f * u)
                glyph.lineTo(cx - 3f * u, cy + 8f * u); glyph.lineTo(cx - 3f * u, cy - 3f * u); glyph.close()
                c.drawPath(glyph, stroke)
                c.drawLine(cx, cy, cx, cy + 2.5f * u, stroke)
            }
            "dnd" -> {
                glyph.reset()
                tmp.set(cx - 7f * u, cy - 7f * u, cx + 7f * u, cy + 7f * u)
                glyph.addArc(tmp, 0f, 360f)
                c.drawCircle(cx, cy, 7f * u, stroke)
                c.drawLine(cx - 3.8f * u, cy, cx + 3.8f * u, cy, stroke)
            }
            "wifi" -> {
                for (k in 1..3) {
                    val r = k * 3.6f * u
                    tmp.set(cx - r, cy + 4f * u - r, cx + r, cy + 4f * u + r)
                    c.drawArc(tmp, 225f, 90f, false, stroke)
                }
                c.drawCircle(cx, cy + 4f * u, 1.4f * u, fill)
            }
            else -> {
                glyph.reset()
                glyph.moveTo(cx - 7f * u, cy - 2.5f * u); glyph.lineTo(cx - 4f * u, cy - 2.5f * u); glyph.lineTo(cx, cy - 6f * u)
                glyph.lineTo(cx, cy + 6f * u); glyph.lineTo(cx - 4f * u, cy + 2.5f * u); glyph.lineTo(cx - 7f * u, cy + 2.5f * u); glyph.close()
                c.drawPath(glyph, stroke)
                tmp.set(cx - 2f * u, cy - 5f * u, cx + 6f * u, cy + 5f * u)
                c.drawArc(tmp, -50f, 100f, false, stroke)
            }
        }
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeJoin = Paint.Join.MITER
    }

    // ================================================================ words, widgets, layout

    private fun renderText(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val raw = p.opt.optString("text", "").ifBlank { "Your words" }
        style(faceText, p, Fonts.display, 22f * d)
        val shown = cased(p, raw)
        val w = if (p.w > 0f) p.w * d else {
            var mw = 0f
            for (line in shown.split('\n')) mw = max(mw, faceText.measureText(line))
            mw + 2f * d
        }
        val key = "$shown|${w.toInt()}|${p.align}|${System.identityHashCode(faceText.typeface)}|${p.case}"
        var lay = lv.lay
        if (lay == null || lv.layKey != key) {
            lay = textLayout(shown, faceText, w, p.align, 12)
            lv.lay = lay
            lv.layKey = key
        }
        lv.nw = w
        lv.nh = lay!!.height.toFloat()
        if (c == null) return false
        faceText.color = Retro.withAlpha(tint(p, Retro.INK), a)
        lay.draw(c)
        return false
    }

    private fun renderAppWidget(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        lv.nw = (if (p.w > 0f) p.w else 220f) * d
        lv.nh = (if (p.h > 0f) p.h else 110f) * d
        // The widget itself is a real view laid over this spot; while editing, say what it is.
        if (c != null && editing) {
            style(small, p, Fonts.bodyMedium, 11f * d)
            small.color = Retro.withAlpha(Retro.FAINT, a)
            val name = p.opt.optString("label", "Widget")
            c.drawText(name.uppercase(), 6f * d, lv.nh - 6f * d, small)
        }
        return false
    }

    private fun renderDivider(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        val w = (if (p.w > 0f) p.w else 200f) * d
        lv.nw = w
        lv.nh = 12f * d
        if (c == null) return false
        val weight = floatArrayOf(0.7f, 1.3f, 2.6f)[p.opt.optInt("weight", 1).coerceIn(0, 2)] * d
        val col = Retro.withAlpha(tint(p, Retro.INK), a * 0.4f)
        val y = 6f * d
        when (p.opt.optInt("line", 0)) {
            1 -> {
                stroke.strokeWidth = weight
                stroke.color = col
                stroke.pathEffect = dividerDash
                c.drawLine(0f, y, w, y, stroke)
                stroke.pathEffect = null
            }
            2 -> {
                fill.color = col
                var x = weight
                while (x < w) { c.drawCircle(x, y, weight * 0.9f + 0.4f * d, fill); x += 7f * d }
            }
            3 -> {
                val key = "${w.toInt()}|$col"
                if (lv.fadeKey != key) {
                    lv.fadeKey = key
                    lv.fadeShader = android.graphics.LinearGradient(0f, 0f, w, 0f,
                        intArrayOf(android.graphics.Color.TRANSPARENT, col, android.graphics.Color.TRANSPARENT), null, android.graphics.Shader.TileMode.CLAMP)
                }
                fill.shader = lv.fadeShader
                c.drawRect(0f, y - weight / 2f, w, y + weight / 2f, fill)
                fill.shader = null
            }
            else -> {
                fill.color = col
                c.drawRect(0f, y - weight / 2f, w, y + weight / 2f, fill)
            }
        }
        return false
    }

    private fun renderSpacer(c: Canvas?, p: Piece, a: Float, lv: Live): Boolean {
        lv.nw = (if (p.w > 0f) p.w else 120f) * d
        lv.nh = (if (p.h > 0f) p.h else 40f) * d
        lv.empty = !editing
        if (c == null || !editing) return false
        // Only while editing: faint stripes, so you can see the room it keeps.
        c.save()
        tmp.set(0f, 0f, lv.nw, lv.nh)
        c.clipRect(tmp)
        stroke.strokeWidth = 1f * d
        stroke.color = Retro.withAlpha(Retro.INK, a * 0.12f)
        var x = -lv.nh
        while (x < lv.nw) { c.drawLine(x, lv.nh, x + lv.nh, 0f, stroke); x += 10f * d }
        c.restore()
        style(small, p, Fonts.bodyMedium, 10f * d)
        small.color = Retro.withAlpha(Retro.FAINT, a)
        c.drawText("SPACER", 6f * d, 14f * d, small)
        return false
    }

    /**
     * What a tap at (x, y) on piece [p] should do, or null to let the home screen handle it
     * (the original pieces keep their own tap areas). Buttons inside a piece dip when pressed.
     */
    fun tapAction(p: Piece, x: Float, y: Float): String? {
        val lv = live[p.uid] ?: return null
        val es = (p.scale * lv.fit).coerceAtLeast(0.01f)
        val r = lv.content
        // Back into its own (upright) coordinates.
        val lx = when (lv.rot) { -90 -> r.bottom - y; 90 -> y - r.top; else -> x - r.left } / es
        val ly = when (lv.rot) { -90 -> x - r.left; 90 -> r.right - x; else -> y - r.top } / es
        for (i in lv.hits.indices) {
            if (lv.hits[i].contains(lx, ly)) {
                val k = lv.keys.getOrElse(i) { "" }
                lv.pressKey = k
                lv.pressAt = android.os.SystemClock.uptimeMillis()
                view.invalidate()
                return k
            }
        }
        return when (p.type) {
            HomeWidgets.BATTERY -> "battery"
            HomeWidgets.PORTRAIT -> "portrait"
            HomeWidgets.NEXT_EVENT -> PieceData.upcoming(1).firstOrNull()?.let { "day:${it.day()}" } ?: "day:${java.time.LocalDate.now()}"
            HomeWidgets.PLAYER -> "open"
            HomeWidgets.WEATHER_DETAIL -> "weather"
            HomeWidgets.ALARM -> "clock"
            HomeWidgets.GLUCOSE_GRAPH -> "glucose"
            HomeWidgets.MOON -> {
                val age = PieceData.moonAge()
                val toFull = ((14.765 - age + 29.53) % 29.53).toInt()
                "note:${PieceData.moonName(age)} · ${(PieceData.moonLit(age) * 100).toInt()}% lit · full moon in $toFull day${if (toFull == 1) "" else "s"}"
            }
            HomeWidgets.SUN -> {
                val (rise, sunset) = sunTimes()
                val len = (sunset - rise).toInt()
                "note:Sunrise ${minutesLabel(rise)} · sunset ${minutesLabel(sunset)} · ${len / 60}h ${len % 60}m of daylight"
            }
            HomeWidgets.STEPS -> if (PieceData.hasSteps(view.context)) "note:${PieceData.steps ?: 0} steps today" else "steps"
            else -> null
        }
    }

    /** Where each Android widget piece sits now, for the layer of real widget views over the home screen. */
    fun widgetSpots(a: Float, out: MutableList<WidgetLayer.Spot>) {
        val list = pieces ?: return
        for (p in list) {
            if (p.type != HomeWidgets.APPWIDGET) continue
            val id = p.opt.optInt("id", -1)
            if (id < 0) continue
            val lv = live[p.uid] ?: continue
            val b = lv.content
            val k = (0.72f + 0.28f * lv.appear.value) * (1f + 0.025f * lv.lift.value)
            out.add(WidgetLayer.Spot(id, b.left + lv.offX, b.top + lv.offY, lv.nw.toInt(), lv.nh.toInt(), p.scale * lv.fit, k,
                (a * p.opacity * lv.appear.value).coerceIn(0f, 1f), (lv.nw / d).toInt(), (lv.nh / d).toInt()))
        }
    }

    private var gKey = ""
    private var gText = ""
    private fun glucoseText(gl: Glucose, stale: Boolean, ageMin: Int): String {
        val key = "${gl.value}|${gl.trend}|$stale|${if (stale) ageMin else 0}"
        if (key != gKey) { gKey = key; gText = gl.label(stale, ageMin) }
        return gText
    }

    private val ellCache = HashMap<String, String>()
    private fun ell(s: String, tp: TextPaint, w: Float): String {
        val key = "${w.toInt()}|${tp.textSize.toInt()}|${System.identityHashCode(tp.typeface)}|$s"
        ellCache[key]?.let { return it }
        if (ellCache.size > 64) ellCache.clear()
        return TextUtils.ellipsize(s, tp, w, TextUtils.TruncateAt.END).toString().also { ellCache[key] = it }
    }

    private fun easeOut(t: Float): Float { val u = 1f - t; return 1f - u * u * u }
    private fun easeOutBack(t: Float): Float {
        val c1 = 1.2f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    // ---------------------------------------------------------------- layout helpers

    /** An old layout moved over: pieces that were part of one row sit just after the one before them. */
    private fun resolveFlow(list: MutableList<Piece>) {
        if (list.none { it.after != 0 } || view.width == 0) return
        for (p in list) {
            if (p.after == 0) continue
            val t = list.firstOrNull { it.uid == p.after }
            if (t == null) { p.after = 0; continue }
            val tl = measure(t)
            val lv = measure(p)
            val left = tl.content.right + p.afterGap * d * p.scale
            val top = tl.content.centerY() - lv.nh * p.scale / 2f
            p.align = 0
            p.x = left / view.width
            p.y = top / view.height
            p.after = 0
            place(p, lv)
        }
        HomeWidgets.save(env.store, list)
    }

    /** The topmost piece under (x, y), with [slop] to spare around small ones. */
    fun hit(x: Float, y: Float, slop: Float): Piece? {
        val list = pieces ?: return null
        for (pass in 0..1) {
            for (i in list.indices.reversed()) {
                val p = list[i]
                if ((p.type == HomeWidgets.CLOCK) != (pass == 1)) continue
                val lv = live[p.uid] ?: continue
                if (lv.removing || lv.box.isEmpty) continue
                if (!editing && (p.type == HomeWidgets.SPACER || lv.empty)) continue
                val b = lv.box
                val sx = max(slop, (44f * d - b.width()) / 2f)
                val sy = max(slop, (44f * d - b.height()) / 2f)
                if (x >= b.left - sx && x <= b.right + sx && y >= b.top - sy && y <= b.bottom + sy) return p
            }
        }
        return null
    }

    /** The first piece of [type] that's showing something, as a tap area. */
    fun rectOf(type: Int, out: RectF, music: Boolean? = null): Boolean {
        val list = pieces ?: return false
        for (p in list) {
            if (p.type != type) continue
            val lv = live[p.uid] ?: continue
            if (lv.empty || lv.box.isEmpty || lv.removing) continue
            if (music != null && lv.showsMusic != music) continue
            out.set(lv.box)
            out.inset(-8f * d, -8f * d)
            return true
        }
        return false
    }

    /** Lowest point of the pieces in the top part of the screen (for hints under them). */
    fun bottomOfTop(): Float {
        val list = pieces ?: return 0f
        var b = 0f
        for (p in list) {
            val lv = live[p.uid] ?: continue
            if (!lv.box.isEmpty && lv.box.top < view.height * 0.5f) b = max(b, lv.box.bottom)
        }
        return b
    }

    fun popIn(uid: Int) {
        val lv = live(uid)
        lv.appear.snap(0f)
        lv.appear.to(1f)
        lv.removing = false
    }

    fun shrinkAway(uid: Int) {
        val lv = live(uid)
        lv.removing = true
        lv.appear.to(0f)
    }

    /**
     * The built-in layout as pieces, in the same spots, for a first edit: tidy keeps music and
     * countdown on one line that takes turns; the verse sits low beside the dot when there's room.
     */
    fun defaultLayout(tidy: Boolean, dotX: Float, roomBeside: Float): MutableList<Piece> {
        val wd = view.width.toFloat().coerceAtLeast(1f)
        val ht = view.height.toFloat().coerceAtLeast(1f)
        val out = ArrayList<Piece>()
        var uid = 1
        live.clear()
        val wasEditing = editing
        editing = false
        fun add(type: Int, left: Float, top: Float, w: Float = 0f): Piece {
            val p = Piece(uid++, type, left / wd, top / ht)
            p.w = w
            out.add(p)
            return p
        }
        refreshTime()
        val clockBase = topY + 74f * d
        val clock = add(HomeWidgets.CLOCK, padX - 4f * d, 0f)
        val cl = measure(clock)
        clock.y = (clockBase - (cl.nh - 2f * d)) / ht
        val dy = clockBase + 34f * d
        val date = add(HomeWidgets.DATE, padX, dy - 13f * d)
        val dl = measure(date)
        if (env.showWeather()) add(HomeWidgets.WEATHER, padX + dl.nw + 14f * d, dy - 13f * d)
        val sy = clockBase + 56f * d
        add(HomeWidgets.STRIPE, padX, sy)
        var after = padX + 120f * d + 14f * d
        if (env.showBattery()) {
            val b = add(HomeWidgets.BATTERY, after, sy + 3f * d - 5f * d)
            val bl = measure(b)
            after += max(bl.nw, 50f * d) + 18f * d
        }
        if (env.glucoseOn()) add(HomeWidgets.GLUCOSE, after, sy + 3f * d - 9f * d)
        val nowTop = sy + 40f * d - 15f * d
        var lines = 0
        if (tidy) {
            add(HomeWidgets.NOW, padX, nowTop)
            lines = 1
        } else {
            if (env.showMusic()) { add(HomeWidgets.MUSIC, padX, nowTop); lines++ }
            add(HomeWidgets.COUNTDOWN, padX, nowTop + lines * 34f * d)
            lines++
        }
        if (env.verse() != null) {
            val low = tidy && dotX > wd * 0.6f && roomBeside >= 170f * d
            val full = (wd - 2f * padX) * 0.84f
            if (low) {
                val v = add(HomeWidgets.VERSE, padX, 0f, min(roomBeside, full) / d)
                v.scale = 14.5f / 15f
                val vl = measure(v)
                v.y = (ht - 78f * d - vl.nh * v.scale) / ht
            } else {
                val y = sy + 40f * d + lines * 34f * d
                add(HomeWidgets.VERSE, padX, y - 6f * d, full / d)
            }
        }
        editing = wasEditing
        return out
    }

    // ================================================================ ready-made layouts

    /** One piece of a layout preview: its spot (0–1 of the screen) and what it is. */
    class Shape(val l: Float, val t: Float, val r: Float, val b: Float, val style: Int, val type: Int, val group: Int)

    /** A ready-made layout's pieces as rough shapes, for its picture in Settings. */
    fun presetShapes(which: Int, keep: RectF): List<Shape> {
        val wd = view.width.toFloat().coerceAtLeast(1f)
        val ht = view.height.toFloat().coerceAtLeast(1f)
        val list = presetLayout(which, keep, forPicture = true)
        val out = ArrayList<Shape>()
        for (p in list) {
            val lv = measure(p)
            val b = lv.box
            if (b.isEmpty) continue
            out.add(Shape(b.left / wd, b.top / ht, b.right / wd, b.bottom / ht, p.style, p.type, p.group))
        }
        for (p in list) live.remove(p.uid)
        return out
    }

    /**
     * Ready-made layout [which] (see [PRESETS]), built from the real sizes of everything in it so the
     * lines and spacings come out exact, and kept clear of the dot's quick apps ([keep]). It's laid
     * out for the dot on the right and mirrored when yours is on the left. Anything with nothing to
     * show (glucose not set up, the verse off…) is left out rather than leaving a hole.
     */
    fun presetLayout(which: Int, keep: RectF, forPicture: Boolean = false): MutableList<Piece> {
        val out = ArrayList<Piece>()
        if (view.width <= 0 || view.height <= 0) return out
        val wasEditing = editing
        var ok = false
        try {
            buildPreset(which, keep, out)
            ok = true
        } catch (e: Exception) {
            out.clear()
        } finally {
            editing = wasEditing
            if (!ok || !forPicture) for (p in out) live.remove(p.uid)
            if (!ok) live.keys.removeAll { it >= PRESET_UID }
        }
        if (forPicture) return out
        // Numbered from 1, the way a saved layout is.
        out.forEachIndexed { i, p -> p.uid = i + 1 }
        return out
    }

    private fun buildPreset(which: Int, keep: RectF, out: ArrayList<Piece>) {
        val wd = view.width.toFloat()
        val ht = view.height.toFloat()
        // Measured as while arranging (empty things report themselves empty instead of nothing at all).
        editing = true
        refreshTime()
        var uid = PRESET_UID
        val always = setOf(HomeWidgets.CLOCK, HomeWidgets.DATE, HomeWidgets.DIVIDER, HomeWidgets.STRIPE, HomeWidgets.MOON)
        /** A new piece, or null when it has nothing to show right now. */
        fun add(type: Int, setup: Piece.() -> Unit = {}): Piece? {
            val p = Piece(uid++, type, 0f, 0f)
            p.setup()
            if (type !in always && measure(p).empty) { live.remove(p.uid); return null }
            out.add(p)
            return p
        }
        fun box(p: Piece): RectF = RectF(measure(p).box)
        fun content(p: Piece): RectF = RectF(measure(p).content)
        fun put(p: Piece, left: Float, top: Float) { val lv = measure(p); moveBoxTo(p, lv, left, top) }
        fun shift(p: Piece, dx: Float, dy: Float) { val lv = measure(p); moveBoxTo(p, lv, lv.box.left + dx, lv.box.top + dy) }
        /** [a] at (left, top) and [b] just after it on the same line, as one joined pill (group [g]) of one height. */
        fun pair(a: Piece, b: Piece, left: Float, top: Float, gap: Float, g: Int) {
            a.group = g; b.group = g
            // Same height through their padding, so the pill stays one clean shape and still grows with what's in it.
            val h = max(box(a).height(), box(b).height())
            for (q in listOf(a, b)) { val lv = measure(q); q.padY = (h - ownH(q, lv)) / 2f / d }
            put(a, left, top)
            val ac = content(a)
            val bc = content(b)
            shift(b, ac.right + gap - bc.left, ac.centerY() - bc.centerY())
        }
        /** One piece in a pill on its own, or two joined: whichever came through. */
        fun pairOrOne(a: Piece?, b: Piece?, left: Float, top: Float, gap: Float, g: Int): RectF? {
            return when {
                a != null && b != null -> { pair(a, b, left, top, gap, g); RectF(box(a)).apply { union(box(b)) } }
                a != null -> { put(a, left, top); box(a) }
                b != null -> { put(b, left, top); box(b) }
                else -> null
            }
        }
        /** A card: an exact glass pill [w] wide, fitting what's inside up and down plus [padV] dp. */
        fun card(p: Piece, w: Float, padV: Float = 14f) {
            p.style = 2
            p.padY = padV
            p.padX = 18f
            val c = measure(p)
            p.bw = w / d
            p.bh = (ownH(p, c) + 2f * padV * d) / d
        }
        /** The tallest a verse could be (six lines) at its width, so it never grows into anything. */
        fun verseWorst(v: Piece): Float {
            style(versePaint, v, italicDisplay(), 15f * d)
            val lh = versePaint.getFontMetricsInt(null).toFloat()
            return (2f * d + 6f * (lh + 3f * d) + 22f * d) * v.scale
        }

        // Laid out for the dot on the right: what's beside its quick apps, and above them.
        val right = keep.centerX() >= wd / 2f
        val k = if (right) RectF(keep) else RectF(wd - keep.right, keep.top, wd - keep.left, keep.bottom)
        val L = padX
        val T = topY
        val fullW = wd - 2f * L
        val beside = (k.left - 18f * d - L).coerceAtMost(fullW)
        val low = ht - 96f * d
        /** Where the low things start (nothing above should reach past it). */
        var lowTop = low

        /** The verse, low on the left beside the quick apps, growing upward from its bottom edge. */
        fun verseLow(bottom: Float = low, setup: Piece.() -> Unit = {}): Piece? {
            val v = add(HomeWidgets.VERSE) { scale = 0.95f; vAlign = 2; setup() } ?: return null
            val roomy = beside >= 170f * d
            v.w = (if (roomy) beside else fullW) / v.scale / d
            val b = box(v)
            val bot = if (roomy) bottom else k.top - 20f * d
            put(v, L, bot - b.height())
            lowTop = min(lowTop, bot - verseWorst(v))
            return v
        }

        when (which) {
            // Morning: a big clock, the date, battery and glucose in one glass pill, the verse low over a color bar.
            0 -> {
                val clock = add(HomeWidgets.CLOCK) { scale = 1.12f }!!
                put(clock, L - 4f * d, T - 4f * d)
                val date = add(HomeWidgets.DATE) { color = 2 }!!
                put(date, L, box(clock).bottom + 2f * d)
                val bat = add(HomeWidgets.BATTERY) { style = 2 }
                val glu = add(HomeWidgets.GLUCOSE) { style = 2 }
                pairOrOne(bat, glu, L, box(date).bottom + 18f * d, 22f * d, 1)
                val bar = add(HomeWidgets.STRIPE) { w = 56f }!!
                put(bar, L, low - box(bar).height())
                verseLow(low - 18f * d)
            }
            // Centered: everything down the middle, with a fading line under the date.
            1 -> {
                val cx = wd / 2f
                fun center(p: Piece, top: Float) { p.align = 1; p.x = 0.5f; val b = box(p); put(p, cx - b.width() / 2f, top) }
                val clock = add(HomeWidgets.CLOCK) { scale = 1.3f }!!
                center(clock, T + 6f * d)
                val date = add(HomeWidgets.DATE) { case = 1; color = 2; scale = 0.9f }!!
                center(date, box(clock).bottom + 2f * d)
                val line = add(HomeWidgets.DIVIDER) { w = 44f; opt.put("line", 3).put("weight", 0) }!!
                center(line, box(date).bottom + 14f * d)
                var y = box(line).bottom + 14f * d
                val wx = add(HomeWidgets.WEATHER) { style = 2 }
                val glu = add(HomeWidgets.GLUCOSE) { style = 2 }
                val u = pairOrOne(wx, glu, 0f, y, 22f * d, 1)
                if (u != null) {
                    val dx = cx - u.centerX()
                    for (q in listOfNotNull(wx, glu)) shift(q, dx, 0f)
                    y = u.bottom + 16f * d
                }
                val now = add(HomeWidgets.NOW) { color = 1 }
                if (now != null) { center(now, y); y = box(now).bottom + 34f * d } else y += 18f * d
                val v = add(HomeWidgets.VERSE) { scale = 0.92f; w = min(fullW, 300f * d) / 0.92f / d }
                if (v != null) {
                    center(v, y)
                    // Only where even its longest day clears the quick apps; otherwise it sits low on the left.
                    if (y + verseWorst(v) > k.top - 12f * d && box(v).right > k.left) {
                        out.remove(v)
                        live.remove(v.uid)
                        verseLow()
                    }
                }
            }
            // Glass stack: matching cards, one width, even gaps.
            2 -> {
                val gap = 12f * d
                val cards = listOfNotNull(
                    add(HomeWidgets.CLOCK) { scale = 0.86f; align = 1 },
                    add(HomeWidgets.WEATHER_DETAIL),
                    add(HomeWidgets.GLUCOSE_GRAPH),
                    add(HomeWidgets.NOW),
                )
                fun build(w: Float): Float {
                    var y = T
                    for (q in cards) {
                        when (q.type) {
                            HomeWidgets.CLOCK -> card(q, w, 16f)
                            HomeWidgets.GLUCOSE_GRAPH -> {
                                q.style = 2; q.padX = 18f; q.padY = 14f
                                q.bw = w / d; q.bh = 92f
                                q.w = (w - 36f * d) / d; q.h = 92f - 28f
                            }
                            HomeWidgets.NOW -> card(q, w, 13f)
                            else -> card(q, w)
                        }
                        put(q, L, y)
                        y = box(q).bottom + gap
                    }
                    return y - gap
                }
                val bottom = build(fullW)
                // Too long to pass the quick apps at full width: narrower, beside them.
                if (bottom > k.top - 14f * d && beside >= 200f * d) build(beside)
            }
            // Sideways: a tall clock up the side, everything else in a column beside it.
            3 -> {
                val clock = add(HomeWidgets.CLOCK) { scale = 1.25f; turn = 2 }!!
                put(clock, L - 6f * d, T)
                val cb = box(clock)
                val x = cb.right + 18f * d
                val items = listOfNotNull(
                    add(HomeWidgets.DATE) { case = 1; scale = 0.82f; color = 2 },
                    add(HomeWidgets.WEATHER),
                    add(HomeWidgets.BATTERY),
                    add(HomeWidgets.GLUCOSE),
                    add(HomeWidgets.NOW),
                )
                val total = items.sumOf { box(it).height().toDouble() }.toFloat()
                val gap = if (items.size > 1) ((cb.height() - 8f * d - total) / (items.size - 1)).coerceIn(8f * d, 30f * d) else 0f
                var y = cb.top + 4f * d
                for (q in items) { put(q, x, y); y = box(q).bottom + gap }
                verseLow { color = 1 }
            }
            // Quiet: the date and weather, a short line, then the time in words (it grows down into the
            // space below as the minutes take more words); the moon to one side; the verse soft and low.
            else -> {
                val date = add(HomeWidgets.DATE) { case = 2; color = 2 }!!
                put(date, L, T + 18f * d)
                var y = box(date).bottom + 6f * d
                val wx = add(HomeWidgets.WEATHER) { case = 2; color = 2 }
                if (wx != null) { put(wx, L, y); y = box(wx).bottom + 6f * d }
                val now = add(HomeWidgets.NOW) { case = 2; color = 2 }
                if (now != null) { put(now, L, y); y = box(now).bottom }
                val moon = add(HomeWidgets.MOON) { opt.put("label", false); scale = 0.9f }!!
                val mb = box(moon)
                put(moon, wd - L - mb.width(), box(date).top)
                val line = add(HomeWidgets.DIVIDER) { w = 36f; color = 4; opt.put("line", 0).put("weight", 1) }!!
                put(line, L, y + 18f * d)
                val clock = add(HomeWidgets.CLOCK) {
                    opt.put("face", HomeWidgets.FACE_WORDS)
                    font = 1
                    w = (fullW - 30f * d) / d
                }!!
                put(clock, L, box(line).bottom + 16f * d)
                verseLow { color = 2; case = 2; scale = 0.9f }
            }
        }

        // The dot sitting high: whatever's up top that runs into its quick apps moves down below them
        // (when there's room before the low things).
        val top = out.filter { it.vAlign != 2 && box(it).bottom < lowTop - 1f }
        if (top.isNotEmpty() && top.any { RectF.intersects(box(it), k) }) {
            val u = RectF(box(top[0]))
            for (q in top) u.union(box(q))
            val dy = k.bottom + 16f * d - u.top
            if (dy > 0f && u.bottom + dy < lowTop - 12f * d) for (q in top) shift(q, 0f, dy)
        }

        // Mirrored for the dot on the left: each piece swaps sides, grows the other way, and turns the other way.
        if (!right) {
            for (p in out) {
                val lv = measure(p)
                val b = RectF(lv.box)
                p.align = 2 - p.align
                if (p.turn == 2) p.turn = 3 else if (p.turn == 3) p.turn = 2
                p.x = when (p.align) { 1 -> lv.content.centerX(); 2 -> lv.content.right; else -> lv.content.left } / wd
                place(p, lv)
                moveBoxTo(p, lv, wd - b.right, b.top)
            }
        }
    }

    /** Forgets every piece's moment-to-moment state (a layout was swapped back by undo). */
    fun forget() { live.clear(); view.invalidate() }

    /** A new layout just went in: forget the old pieces' state, and let the new ones arrive one after another. */
    fun arriving(list: List<Piece>) {
        live.clear()
        val now = android.os.SystemClock.uptimeMillis()
        list.forEachIndexed { i, p ->
            val lv = live(p.uid)
            lv.started = true
            lv.joinA.snap(if (p.group != 0) 1f else 0f)
            lv.appear.snap(0f)
            lv.appear.to(1f, Motion.ms(140L + 70L * i), now)
        }
        view.invalidate()
    }

    companion object {
        private const val ROLL_MS = 900L
        /** The smallest what's inside gets to fit an exact pill. */
        const val MIN_FIT = 0.3f
        /** Pieces of a layout being worked out (kept clear of real ones). */
        private const val PRESET_UID = 90001
        /** The ready-made layouts: name and a line about each. */
        val PRESETS = arrayOf(
            "Morning" to "Clock, battery, glucose and the verse",
            "Centered" to "Everything down the middle",
            "Glass stack" to "Matching glass cards, evenly spaced",
            "Sideways" to "A tall clock up the side",
            "Quiet" to "The time in words, and not much else",
        )
    }
}

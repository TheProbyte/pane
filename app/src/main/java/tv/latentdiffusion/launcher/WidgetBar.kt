package tv.latentdiffusion.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The glass bar while you arrange the home screen. Chips along the top pick any piece (even one
 * hidden under the bar — then drag anywhere to move it). With one picked: its look, its lettering,
 * its options, exact sizes (steppers you can hold, numbers you can type, "same size as…"), and where
 * it sits (1dp nudges, joining pills, the grid). "+ Add" opens the library. The bar folds down to a
 * slim strip, hops to the top when the piece you're moving needs the room, and grows and shrinks
 * smoothly as its contents change.
 */
@SuppressLint("ViewConstructor")
class WidgetBar(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
    private val listener: Listener,
) : LinearLayout(ctx) {

    interface Listener {
        fun pieces(): List<HomeWidgets.Piece>?
        fun select(uid: Int)
        /** A style changed (already set on the piece): save and redraw. */
        fun changed()
        fun add(type: Int)
        fun remove()
        fun nudge(dx: Int, dy: Int)
        fun nudgeDone()
        fun align(v: Int)
        fun moveTo(where: Int)
        fun reset()
        fun done()
        /** Change the words of a "Your words" piece. */
        fun editText(p: HomeWidgets.Piece)
        /** Ask for Health Connect steps. */
        fun connectSteps()
        fun partners(p: HomeWidgets.Piece): List<HomeWidgets.Piece>
        fun join(p: HomeWidgets.Piece, o: HomeWidgets.Piece)
        fun separate(p: HomeWidgets.Piece)
        fun setScale(p: HomeWidgets.Piece, s: Float)
        fun setStretch(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?)
        fun setPill(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?)
        fun pillSize(p: HomeWidgets.Piece): Pair<Float, Float>
        fun matchPill(p: HomeWidgets.Piece, o: HomeWidgets.Piece)
        fun matchText(p: HomeWidgets.Piece, o: HomeWidgets.Piece)
        fun sizeDone()
        fun gridChanged()
        fun setPadding(p: HomeWidgets.Piece, xDp: Float?, yDp: Float?)
        fun padding(p: HomeWidgets.Piece): Pair<Float, Float>
        fun setTurn(p: HomeWidgets.Piece, v: Int)
        /** Its own size right now (dp), for numbers that have no saved value yet. */
        fun naturalSize(p: HomeWidgets.Piece): Pair<Float, Float>
        /** Which way it grows up and down: 0 down, 2 up. */
        fun vAlign(v: Int)
        /** Just redraw (a slider's still moving; it's saved when you let go). */
        fun redraw()
    }

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).roundToInt()
    private var sel = -1
    private var tab = 0
    private var tabName = ""
    /** The tab you last picked yourself (kept when a piece without it is chosen). */
    private var wantTab = ""
    private var adding = false
    private var collapsed = false
    private var atTop = false
    private var flipping = false
    private var dragAlpha = 1f
    private var topInset = 0
    private var bottomInset = 0
    private var glass: GlassDrawable? = null
    /** With no photo to frost: solid glass, rounded on the side that faces the screen. */
    private fun plainGlass() = Glass(26f * d, d, solid = true, corners = if (atTop) Glass.Corners.BOTTOM else Glass.Corners.TOP)
    private var heightAnim: ValueAnimator? = null
    /** Values shown in the Size tab, refreshed as you resize on the screen. */
    private val values = ArrayList<() -> Unit>()

    private val grab = View(ctx)
    private val head = LinearLayout(ctx)
    private val chipScroll = HorizontalScrollView(ctx)
    private val chips = LinearLayout(ctx)
    private val body = LinearLayout(ctx)
    /** The body scrolls once it's taller than about a third of the screen, so the piece stays in sight. */
    private val bodyScroll = CappedScroll(ctx)
    private val capH = (ctx.resources.displayMetrics.heightPixels * 0.34f).roundToInt()
    private var bodyKey = ""

    var isOpen = false
        private set

    init {
        orientation = VERTICAL
        isClickable = true
        visibility = GONE
        setOnApplyWindowInsetsListener { _, insets ->
            topInset = max(insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top,
                insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top)
            bottomInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            applyPadding()
            insets
        }
        applyPadding()

        // The grabber: tap (or flick) to fold the bar down to a strip and back.
        val grabRow = FrameLayout(ctx)
        grab.background = GradientDrawable().apply { cornerRadius = 3f * d; setColor(Retro.withAlpha(Retro.INK, 0.35f)) }
        grabRow.addView(grab, FrameLayout.LayoutParams(dp(36f), dp(4f), Gravity.CENTER))
        grabRow.setOnClickListener { tick(); setCollapsed(!collapsed) }
        var downY = 0f
        grabRow.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    grab.animate().scaleX(1.3f).setDuration(Motion.ms(120L)).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    grab.animate().scaleX(1f).setDuration(Motion.ms(200L)).start()
                    if (e.actionMasked == MotionEvent.ACTION_CANCEL) return@setOnTouchListener true
                    val dy = e.rawY - downY
                    val towardEdge = if (atTop) -dy else dy
                    if (towardEdge > 24f * d && !collapsed) { tick(); setCollapsed(true); return@setOnTouchListener true }
                    if (towardEdge < -24f * d && collapsed) { tick(); setCollapsed(false); return@setOnTouchListener true }
                    if (abs(dy) < 10f * d) v.performClick()
                }
            }
            true
        }
        addView(grabRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22f)))

        head.orientation = HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        addView(head, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        chipScroll.isHorizontalScrollBarEnabled = false
        chipScroll.overScrollMode = OVER_SCROLL_NEVER
        chips.orientation = HORIZONTAL
        chips.setPadding(0, dp(10f), 0, dp(2f))
        chipScroll.addView(chips)
        addView(chipScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        body.orientation = VERTICAL
        bodyScroll.isVerticalScrollBarEnabled = false
        bodyScroll.overScrollMode = OVER_SCROLL_NEVER
        bodyScroll.isVerticalFadingEdgeEnabled = true
        bodyScroll.setFadingEdgeLength(dp(20f))
        bodyScroll.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(bodyScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun applyPadding() {
        if (atTop) setPadding(dp(22f), topInset + dp(4f), dp(22f), dp(10f))
        else setPadding(dp(22f), dp(4f), dp(22f), bottomInset + dp(10f))
    }

    fun show() {
        animate().cancel()
        flipping = false
        isOpen = true
        sel = -1
        tab = 0
        tabName = ""
        wantTab = ""
        adding = false
        collapsed = false
        visibility = VISIBLE
        val src = glassSource()
        glass = if (src != null) GlassDrawable(this, src.first, src.second, 26f * d, d).also { it.flipped = atTop } else null
        background = glass ?: plainGlass()
        shownUids = ""
        rebuild(false)
        alpha = 0f
        translationY = (if (atTop) -120f else 120f) * d
        animate().translationY(0f).alpha(1f).setDuration(Motion.ms(420L)).setInterpolator(OvershootInterpolator(0.8f)).start()
    }

    fun hide() {
        if (!isOpen) return
        isOpen = false
        flipping = false
        heightAnim?.cancel()
        numberDialog?.dismiss()
        numberDialog = null
        animate().translationY((if (atTop) -100f else 100f) * d).alpha(0f).setDuration(Motion.ms(220L)).setInterpolator(DecelerateInterpolator())
            .withEndAction { if (!isOpen) visibility = GONE }.start()
    }

    /** Back while arranging: out of the library, then off the chosen piece. False when there's nothing to step back from. */
    fun back(): Boolean = when {
        adding -> { adding = false; rebuild(true, -1); true }
        sel >= 0 -> { listener.select(-1); true }
        else -> false
    }

    /** A piece was picked on the home screen (-1: none). */
    fun select(uid: Int) {
        if (uid == sel && !adding) return
        sel = uid
        adding = false
        // Picking another piece keeps you on the same tab (if it has one).
        if (sel < 0) { tab = 0; tabName = ""; lastBox = null }
        rebuild(true)
    }

    /** The pieces changed (one added, removed, joined or separated): refresh the chips. */
    fun piecesChanged(force: Boolean = false) {
        if (!isOpen) return
        val pls = listener.pieces()
        val key = chipKey(pls)
        if (!force && key == shownUids) return
        if (sel >= 0 && pls?.none { it.uid == sel } == true) {
            sel = -1
            listener.select(-1)
        }
        rebuild(true)
    }

    private var shownUids = ""

    private fun chipKey(pls: List<HomeWidgets.Piece>?) = pls?.joinToString(",") { "${it.uid}:${it.group}:${it.style}" } ?: ""

    /** How much of the bottom of the screen the bar covers (0 when it's up top or closed). */
    fun coverBottom(): Int = if (isOpen && !atTop && visibility == VISIBLE) height else 0

    /** While a piece is moved the bar steps back a little. */
    fun dragging(on: Boolean) {
        dragAlpha = if (on) 0.55f else 1f
        if (!flipping) animate().alpha(dragAlpha).setDuration(Motion.ms(160L)).start()
    }

    /** The chosen piece moved or changed size: keep out of its way and show its new numbers. */
    fun boxChanged(r: RectF?) {
        lastBox = r?.let { RectF(it) }
        avoid(r)
        for (v in values) v()
    }

    /** The chosen piece's spot, to check again whenever the bar itself changes height. */
    private var lastBox: RectF? = null
    /** Where the bar's height is heading while it glides. */
    private var targetH = 0

    /** Keeps the bar clear of [r] (the piece you're working on): hops to the other end of the screen if it's in the way. */
    private fun avoid(r: RectF?) {
        if (r == null || !isOpen || flipping || height == 0) return
        val parentH = (parent as? View)?.height ?: return
        val height = if (heightAnim?.isRunning == true && targetH > 0) targetH else height
        val m = 14f * d
        val myTop = if (atTop) 0f else (parentH - height).toFloat()
        val myBottom = myTop + height
        val covered = r.bottom + m > myTop && r.top - m < myBottom
        if (!covered) return
        val otherTop = if (atTop) (parentH - height).toFloat() else 0f
        val otherCovered = r.bottom + m > otherTop && r.top - m < otherTop + height
        if (!otherCovered) flipTo(!atTop)
    }

    private fun flipTo(top: Boolean) {
        if (top == atTop) return
        flipping = true
        val out = (if (atTop) -46f else 46f) * d
        animate().cancel()
        animate().alpha(0f).translationY(out).setDuration(Motion.ms(130L)).setInterpolator(DecelerateInterpolator()).withEndAction {
            atTop = top
            val lp = layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                lp.gravity = if (atTop) Gravity.TOP else Gravity.BOTTOM
                layoutParams = lp
            }
            glass?.flipped = atTop
            if (glass == null) background = plainGlass()
            applyPadding()
            translationY = (if (atTop) -46f else 46f) * d
            animate().alpha(dragAlpha).translationY(0f).setDuration(Motion.ms(260L)).setInterpolator(OvershootInterpolator(1f))
                .withEndAction { flipping = false; post { avoid(lastBox) } }.start()
        }.start()
    }

    private fun setCollapsed(on: Boolean) {
        if (collapsed == on) return
        collapsed = on
        rebuild(true)
    }

    private fun tick() {
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun selPiece(): HomeWidgets.Piece? = listener.pieces()?.firstOrNull { it.uid == sel }
    private fun kindOf(uid: Int): Int = listener.pieces()?.firstOrNull { it.uid == uid }?.type ?: -1
    private fun selKind(): Int = selPiece()?.type ?: -1

    /**
     * Rebuilds what's showing. When it's on screen the bar glides to its new height and the new
     * contents ease in ([dir]: slide in from the right (1) or left (-1), or rise (0)).
     */
    private fun rebuild(animated: Boolean, dir: Int = 0) {
        val from = height
        values.clear()
        buildHead(animated)
        buildChips()
        body.removeAllViews()
        chipScroll.visibility = if (collapsed || adding) GONE else VISIBLE
        body.visibility = if (collapsed) GONE else VISIBLE
        // The library scrolls on its own; everything else scrolls here past a third of the screen.
        bodyScroll.cap = if (adding) 0 else capH
        val key = "$sel|$tabName|$adding"
        if (key != bodyKey) { bodyKey = key; bodyScroll.scrollTo(0, 0) }
        if (!collapsed) {
            when {
                adding -> buildLibrary()
                selPiece() != null -> buildPiece(selPiece()!!)
                else -> buildNone()
            }
        }
        if (!animated || !isLaidOut || visibility != VISIBLE || width == 0) return
        // Glide to the new height…
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val to = measuredHeight
        targetH = to
        heightAnim?.cancel()
        val lp = layoutParams
        if (lp != null && from > 0 && abs(to - from) > 1) {
            lp.height = from
            layoutParams = lp
            heightAnim = ValueAnimator.ofInt(from, to).apply {
                duration = 280L
                interpolator = DecelerateInterpolator(2.2f)
                addUpdateListener { lp.height = it.animatedValue as Int; layoutParams = lp }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        layoutParams = lp
                    }
                })
                start()
            }
        }
        // …while the new contents ease in.
        if (body.visibility == VISIBLE) {
            body.animate().cancel()
            body.alpha = 0f
            body.translationX = dir * 28f * d
            body.translationY = if (dir == 0) 10f * d else 0f
            body.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(Motion.ms(260L))
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
        // Taller now? Make sure it isn't sitting over the piece.
        post { avoid(lastBox) }
    }

    // ---------------------------------------------------------------- head

    private var shownTitle = ""

    private fun buildHead(animated: Boolean) {
        head.removeAllViews()
        val p = selPiece()
        val title = TextView(context)
        val t = when {
            adding -> "Add a piece"
            p != null -> nameOf(p)
            else -> "Home widgets"
        }
        title.text = t
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        title.setTextColor(Retro.INK)
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        head.addView(title, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (animated && t != shownTitle) {
            title.alpha = 0f
            title.translationY = 6f * d
            title.animate().alpha(1f).translationY(0f).setDuration(Motion.ms(200L)).start()
        }
        shownTitle = t
        when {
            adding -> head.addView(action("Cancel", Retro.INK) { adding = false; rebuild(true) })
            collapsed -> Unit
            p != null -> head.addView(action("Remove", Retro.withAlpha(Retro.RING[3], 0.9f)) { listener.remove() })
            else -> head.addView(pillAction("+ Add") { adding = true; rebuild(true) })
        }
        // Done: the one clear way out.
        head.addView(pillAction("Done") { listener.done() }.also { Lens.main(it) })
    }

    private fun action(text: String, color: Int, onTap: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(color)
        setPadding(dp(14f), dp(8f), dp(2f), dp(8f))
        setOnClickListener { tick(); onTap() }
    }

    private fun pillAction(text: String, onTap: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
        Lens.plain(this)
        setOnClickListener { tick(); onTap() }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) }
    }

    /** "Clock", or "Clock 2" when there are two. */
    private fun nameOf(p: HomeWidgets.Piece): String {
        // An Android widget goes by its app's name.
        if (p.type == HomeWidgets.APPWIDGET) p.opt.optString("label", "").takeIf { it.isNotBlank() }?.let { return it }
        val list = listener.pieces() ?: return HomeWidgets.kind(p.type).name
        val same = list.filter { it.type == p.type }
        val base = HomeWidgets.kind(p.type).name
        return if (same.size > 1) "$base ${same.indexOf(p) + 1}" else base
    }

    // ---------------------------------------------------------------- chips

    private val chipViews = HashMap<Int, TextView>()

    private fun buildChips() {
        val list = listener.pieces() ?: run { chips.removeAllViews(); chipViews.clear(); return }
        val key = chipKey(list)
        if (key != shownUids) {
            shownUids = key
            chips.removeAllViews()
            chipViews.clear()
            for (p in list) {
                val t = TextView(context)
                t.text = nameOf(p)
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                t.setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                t.setOnClickListener {
                    tick()
                    listener.select(if (p.uid == sel) -1 else p.uid)
                }
                chipViews[p.uid] = t
                chips.addView(t, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6f) })
            }
        }
        var selView: View? = null
        for ((uid, t) in chipViews) {
            val on = uid == sel
            val was = t.tag == true
            Controls.paintPill(t, on, Retro.RING[1])
            if (on && !was) {
                t.scaleX = 0.9f; t.scaleY = 0.9f
                t.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(240L)).setInterpolator(OvershootInterpolator(3f)).start()
            }
            t.tag = on
            if (on) selView = t
        }
        val sv = selView
        if (sv != null) chipScroll.post {
            val x = sv.left - (chipScroll.width - sv.width) / 2
            chipScroll.smoothScrollTo(max(0, x), 0)
        }
    }

    // ---------------------------------------------------------------- nothing picked

    private fun buildNone() {
        val hint = TextView(context)
        hint.text = "Drag a piece to move it — it stays under your finger and snaps to the sides, the middle, other pieces " +
            "and equal gaps (go slowly to catch a line). Tap one to style or size it. Two fingers moves it slowly. " +
            "Drag a pill against another to join them."
        hint.typeface = Fonts.body
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        hint.setTextColor(Retro.DIM)
        hint.setPadding(0, dp(10f), 0, 0)
        body.addView(hint)
        val pls = listener.pieces()
        if (!pls.isNullOrEmpty()) {
            val all = pls.map { it.style }.distinct().singleOrNull() ?: -1
            body.addView(Controls.pillsRow(context, "Style for everything", HomeWidgets.STYLES.toList(), all, ::tick) { v ->
                for (p in pls) p.style = v
                listener.changed()
            })
        }
        body.addView(gridRow())
        body.addView(Controls.pillsRow(context, "Pills that touch", listOf("Join together", "Stay apart"), if (store.joinPills) 0 else 1, ::tick) { v ->
            store.joinPills = v == 0
        })
        val reset = TextView(context)
        reset.text = "Back to the built-in layout"
        reset.typeface = Fonts.bodyMedium
        reset.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        reset.setTextColor(Retro.RING[0])
        reset.setPadding(0, dp(16f), 0, dp(4f))
        reset.setOnClickListener { tick(); listener.reset() }
        body.addView(reset)
    }

    private fun gridRow(): View {
        val box = LinearLayout(context)
        box.orientation = VERTICAL
        box.addView(Controls.pillsRow(context, "Grid", HomeWidgets.GRID_NAMES.toList(), store.homeGrid.coerceIn(0, HomeWidgets.GRIDS.size - 1), ::tick) { v ->
            store.homeGrid = v
            listener.gridChanged()
        })
        box.addView(Controls.pillsRow(context, "Snapping", HomeWidgets.SNAP_NAMES.toList(), store.homeSnap.coerceIn(0, HomeWidgets.SNAP_NAMES.size - 1), ::tick) { v ->
            store.homeSnap = v
        })
        return box
    }

    // ---------------------------------------------------------------- a piece

    private fun buildPiece(p: HomeWidgets.Piece) {
        val k = HomeWidgets.kind(p.type)
        // Style (what it shows and how it looks), Text (letters), Size, Pill (with a backing), Place.
        val tabs = ArrayList<String>()
        tabs.add("Style")
        if (k.text) tabs.add("Text")
        tabs.add("Size")
        if (p.style != 0) tabs.add("Pill")
        tabs.add("Place")
        // Stay on the tab you picked when you choose another piece; if it hasn't got one, the nearest kind.
        val want = when (val w = wantTab.ifEmpty { tabName }) { "Look", "Options" -> "Style"; "Letters" -> "Text"; else -> w }
        val fallback = when (want) { "Pill" -> "Size"; else -> "Style" }
        tab = when {
            want in tabs -> tabs.indexOf(want)
            fallback in tabs -> tabs.indexOf(fallback)
            else -> 0
        }
        tabName = tabs[tab]
        val tabRow = Controls.pills(context, tabs, tab, ::tick) { v ->
            val dir = if (v > tab) 1 else -1
            tab = v
            tabName = tabs[v]
            wantTab = tabs[v]
            rebuild(true, dir)
        }
        // Keep the chosen tab in sight (the row scrolls when there are many).
        tabRow.post {
            val hs = tabRow as? HorizontalScrollView ?: return@post
            val row = hs.getChildAt(0) as? ViewGroup ?: return@post
            val c = row.getChildAt(tab) ?: return@post
            if (c.right > hs.width) hs.scrollTo(c.right - hs.width + dp(8f), 0)
        }
        body.addView(tabRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f) })
        when (tabs[tab]) {
            "Style" -> buildStyle(p, k)
            "Text" -> buildText(p)
            "Size" -> buildSize(p)
            "Pill" -> buildPill(p)
            else -> buildPlace(p)
        }
    }

    /** A small heading over a group of settings (with a fine line above it, after the first). */
    private fun section(title: String, first: Boolean = false): View {
        val box = LinearLayout(context)
        box.orientation = VERTICAL
        if (!first) {
            box.addView(View(context).apply { setBackgroundColor(Retro.withAlpha(Retro.INK, 0.1f)) },
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, max(1, dp(1f))).apply { topMargin = dp(18f) })
        }
        box.addView(TextView(context).apply {
            text = title
            typeface = Fonts.display
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Retro.withAlpha(Retro.INK, 0.92f))
            setPadding(0, dp(if (first) 10f else 14f), 0, 0)
        })
        return box
    }

    /** What it shows (its own options), then how it looks: backing, color, opacity, shadow. */
    private fun buildStyle(p: HomeWidgets.Piece, k: HomeWidgets.Kind) {
        if (p.type in OPTION_KINDS) {
            body.addView(section("What it shows", first = true))
            buildOptions(p)
            body.addView(section("Look"))
        }
        body.addView(Controls.pillsRow(context, "Backing", HomeWidgets.STYLES.toList(), p.style, ::tick) { v ->
            val had = p.style != 0
            // A joined pill shares one backing.
            for (m in listOf(p) + listener.partners(p)) m.style = v
            if (v == 0) { p.bw = 0f; p.bh = 0f }
            listener.changed()
            // The Pill tab (and the shadow amount) come and go with a backing.
            if (had != (v != 0)) body.postDelayed({ if (isOpen && selPiece() === p) rebuild(false) }, 180L)
        })
        if (k.text || p.type in TINTED) {
            val cols = intArrayOf(0, Retro.INK, Retro.DIM, Retro.RING[0], Retro.RING[1], Retro.RING[2], Retro.RING[3], Retro.RING[4])
            val box = LinearLayout(context)
            box.orientation = VERTICAL
            box.setPadding(0, dp(12f), 0, 0)
            box.addView(Controls.label(context, "Color"))
            box.addView(Controls.swatches(context, cols, p.color, ::tick) { v -> p.color = v; listener.changed() })
            body.addView(box)
        }
        body.addView(Controls.sliderRow(context, "Opacity", 15, 100, (p.opacity * 100).roundToInt(), { "$it%" }, ::tick) { v, final ->
            p.opacity = v / 100f
            if (final) listener.changed() else listener.redraw()
        })
        if (p.style == 0) {
            // Just the soft shadow behind it on a bright photo, not the piece itself.
            body.addView(Controls.sliderRow(context, "Shadow", 0, 200, (p.shade * 100).roundToInt(),
                { if (it == 0) "None" else "$it%" }, ::tick) { v, final ->
                p.shade = v / 100f
                if (final) listener.changed() else listener.redraw()
            })
        }
    }

    /** The letters: font, capitals and spacing. */
    private fun buildText(p: HomeWidgets.Piece) {
        body.addView(Controls.pillsRow(context, "Font", HomeWidgets.FONTS.toList(), p.font, ::tick) { v ->
            p.font = v; listener.changed()
        })
        body.addView(Controls.pillsRow(context, "Capitals", HomeWidgets.CASES.toList(), p.case, ::tick) { v ->
            p.case = v; listener.changed()
        })
        body.addView(Controls.pillsRow(context, "Spacing", HomeWidgets.SPACING_NAMES.toList(), p.opt.optInt("ls", 1).coerceIn(0, 3), ::tick) { v ->
            p.opt.put("ls", v); listener.changed()
        })
    }

    private fun optRow(name: String, options: List<String>, current: Int, onPick: (Int) -> Unit) =
        body.addView(Controls.pillsRow(context, name, options, current, ::tick) { v -> onPick(v); listener.changed() })

    /** Things particular to one kind of piece. */
    private fun buildOptions(p: HomeWidgets.Piece) {
        val o = p.opt
        when (p.type) {
            HomeWidgets.CLOCK -> optRow("Face", HomeWidgets.FACES.toList(), o.optInt("face", 0)) { v -> o.put("face", v) }
            HomeWidgets.NEXT_EVENT -> optRow("Show", listOf("Next one", "Next two", "Next three"), o.optInt("n", 1) - 1) { v -> o.put("n", v + 1) }
            HomeWidgets.WEEK -> optRow("Starts on", HomeWidgets.WEEK_STARTS.toList(), o.optInt("start", 0)) { v -> o.put("start", v) }
            HomeWidgets.MOON -> optRow("Show", listOf("With its name", "Just the moon"), if (o.optBoolean("label", true)) 0 else 1) { v -> o.put("label", v == 0) }
            HomeWidgets.PORTRAIT -> {
                optRow("Once it's in", listOf("Hide", "Show the day"), if (o.optBoolean("done", false)) 1 else 0) { v -> o.put("done", v == 1) }
                optRow("Remind me when I come home", DailyPortrait.NUDGE_NAMES.toList(),
                    DailyPortrait.NUDGE_HOURS.indexOf(o.optInt("nudge", 0)).coerceAtLeast(0)) { v -> o.put("nudge", DailyPortrait.NUDGE_HOURS[v]) }
                body.addView(note("A small note slides up when you come home after that time and today's pic isn't in. Tap it for the camera."))
            }
            HomeWidgets.DATE -> {
                // Each way, written with today's date.
                val now = java.util.Date()
                val samples = HomeWidgets.DATE_PATTERNS.map { java.text.SimpleDateFormat(it, java.util.Locale.getDefault()).format(now) }
                optRow("Shows", samples, o.optInt("fmt", 0).coerceIn(0, samples.size - 1)) { v -> o.put("fmt", v) }
            }
            HomeWidgets.WEATHER -> optRow("Shows", listOf("58° cloudy", "Just 58°", "Cloudy · 58°"), o.optInt("fmt", 0)) { v -> o.put("fmt", v) }
            HomeWidgets.BATTERY -> optRow("Style", listOf("Icon and number", "Just the number", "Just the icon", "Ring"), o.optInt("look", 0)) { v -> o.put("look", v) }
            HomeWidgets.VERSE -> {
                optRow("Reference", listOf("Below", "Hidden"), o.optInt("ref", 0)) { v -> o.put("ref", v) }
                optRow("Quote marks", listOf("Off", "On"), if (o.optBoolean("quotes", false)) 1 else 0) { v -> o.put("quotes", v == 1) }
            }
            HomeWidgets.MUSIC, HomeWidgets.COUNTDOWN, HomeWidgets.NOW ->
                optRow("Little icon", listOf("Show", "Hide"), if (o.optBoolean("icons", true)) 0 else 1) { v -> o.put("icons", v == 0) }
            HomeWidgets.GLUCOSE, HomeWidgets.GLUCOSE_GRAPH -> {
                if (p.type == HomeWidgets.GLUCOSE) optRow("Style", listOf("With a drop", "Just the number"), o.optInt("look", 0)) { v -> o.put("look", v) }
                optRow("Glass shows it", listOf("Off", "When high or low"), if (o.optBoolean("tint", false)) 1 else 0) { v -> o.put("tint", v == 1) }
                body.addView(note("With a Pill or Glass backing, it warms amber when you're high and turns red when you're low, so you can tell at a glance."))
            }
            HomeWidgets.DIVIDER -> {
                optRow("Line", HomeWidgets.DIVIDER_LINES.toList(), o.optInt("line", 0)) { v -> o.put("line", v) }
                optRow("Weight", HomeWidgets.DIVIDER_WEIGHTS.toList(), o.optInt("weight", 1)) { v -> o.put("weight", v) }
            }
            HomeWidgets.STEPS -> {
                val goals = HomeWidgets.STEP_GOALS
                val cur = goals.indexOf(o.optInt("goal", 8000)).coerceAtLeast(0)
                optRow("Daily goal", goals.map { String.format(java.util.Locale.getDefault(), "%,d", it) }, cur) { v -> o.put("goal", goals[v]) }
                if (!PieceData.hasSteps(context)) body.addView(wideAction("Connect Health Connect") { listener.connectSteps() })
            }
            HomeWidgets.TEXT -> body.addView(wideAction("Edit the words") { listener.editText(p) })
            HomeWidgets.BUTTONS -> {
                val box = LinearLayout(context)
                box.orientation = VERTICAL
                box.setPadding(0, dp(12f), 0, 0)
                box.addView(Controls.label(context, "Buttons · tap to add or take away"))
                val row = LinearLayout(context)
                row.orientation = HORIZONTAL
                row.setPadding(0, dp(8f), 0, 0)
                val have = o.optString("items", "torch,dnd").split(',').map { it.trim() }.toMutableList()
                HomeWidgets.BUTTON_KEYS.forEachIndexed { i, key ->
                    val t = TextView(context)
                    t.text = HomeWidgets.BUTTON_NAMES[i]
                    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    t.setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
                    Controls.paintPill(t, key in have, Retro.RING[1])
                    t.setOnClickListener {
                        tick()
                        if (key in have) have.remove(key) else have.add(key)
                        // Keep them in the usual order.
                        val ordered = HomeWidgets.BUTTON_KEYS.filter { it in have }
                        o.put("items", ordered.joinToString(","))
                        Controls.paintPill(t, key in have, Retro.RING[1])
                        listener.changed()
                    }
                    row.addView(t, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
                }
                val hs = HorizontalScrollView(context)
                hs.isHorizontalScrollBarEnabled = false
                hs.addView(row)
                box.addView(hs)
                body.addView(box)
                if ("dnd" in have) body.addView(note("Do Not Disturb needs Pane to be allowed to change it; the first tap takes you there."))
            }
        }
    }

    private fun note(text: String): TextView = TextView(context).apply {
        this.text = text
        typeface = Fonts.body
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(Retro.DIM)
        setPadding(0, dp(10f), 0, 0)
    }

    private fun wideAction(text: String, onTap: () -> Unit): View = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(16f), dp(11f), dp(16f), dp(11f))
        Lens.main(this)
        setOnClickListener { tick(); onTap() }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) }
    }

    // ---------------------------------------------------------------- exact sizes

    private fun buildSize(p: HomeWidgets.Piece) {
        val k = HomeWidgets.kind(p.type)
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels / d
        val screenH = dm.heightPixels / d
        body.addView(stepper(if (k.text) "Text size" else "Size", "%", 1f, k.minScale * 100f, k.maxScale * 100f,
            get = { p.scale * 100f }, set = { listener.setScale(p, it / 100f) }))
        val grow = HomeWidgets.growOf(p)
        // With an exact pill, things that stretch just fill it.
        if (!p.fixed && (grow == HomeWidgets.GROW_WIDE || grow == HomeWidgets.GROW_BOTH)) {
            body.addView(stepper("Width", "dp", 1f, k.minW, 1200f,
                get = { if (p.w > 0f) p.w else listener.naturalSize(p).first }, set = { listener.setStretch(p, it, null) }, slideMax = screenW))
        }
        if (!p.fixed && (grow == HomeWidgets.GROW_TALL || grow == HomeWidgets.GROW_BOTH)) {
            body.addView(stepper("Height", "dp", 1f, k.minH, 1200f,
                get = { if (p.h > 0f) p.h else listener.naturalSize(p).second }, set = { listener.setStretch(p, null, it) }, slideMax = screenH * 0.6f))
        }
        if (p.style == 0) body.addView(note("Give it a Pill or Glass backing (in Look) for its pill's size and padding."))
        val others = listener.pieces()?.filter { it.uid != p.uid } ?: emptyList()
        val texts = others.filter { HomeWidgets.kind(it.type).text || it.type == p.type }
        if (texts.isNotEmpty()) {
            body.addView(chipRow("Same text size as", texts) { o ->
                listener.matchText(p, o); listener.sizeDone(); for (v in values) v()
            })
        }
    }

    /** A pill's own size and the room inside it. */
    private fun buildPill(p: HomeWidgets.Piece) {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels / d
        val screenH = dm.heightPixels / d
        body.addView(Controls.pillsRow(context, "Pill size", listOf("Fits what's inside", "Exact size"), if (p.bw > 0f && p.bh > 0f) 1 else 0, ::tick) { v ->
            if (v == 1) {
                val (w, h) = listener.pillSize(p)
                listener.setPill(p, w.roundToInt().toFloat(), h.roundToInt().toFloat())
            } else {
                listener.setPill(p, null, null)
            }
            listener.sizeDone()
            rebuild(true)
        })
        if (p.bw > 0f && p.bh > 0f) {
            body.addView(stepper("Pill width", "dp", 1f, 20f, 1200f, get = { p.bw }, set = { listener.setPill(p, it, p.bh) }, slideMax = screenW))
            body.addView(stepper("Pill height", "dp", 1f, 16f, 800f, get = { p.bh }, set = { listener.setPill(p, p.bw, it) }, slideMax = screenH * 0.5f))
        }
        body.addView(stepper("Side padding", "dp", 1f, 0f, 60f,
            get = { listener.padding(p).first }, set = { listener.setPadding(p, it, null) }, slideMax = 40f))
        body.addView(stepper("Top & bottom padding", "dp", 1f, 0f, 60f,
            get = { listener.padding(p).second }, set = { listener.setPadding(p, null, it) }, slideMax = 40f))
        if (p.padX >= 0f || p.padY >= 0f) {
            body.addView(TextView(context).apply {
                text = "Usual padding"
                typeface = Fonts.bodyMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(Retro.RING[0])
                setPadding(0, dp(10f), 0, dp(2f))
                setOnClickListener {
                    tick()
                    listener.setPadding(p, -1f, -1f)
                    listener.sizeDone()
                    rebuild(true)
                }
            })
        }
        val others = listener.pieces()?.filter { it.uid != p.uid } ?: emptyList()
        if (others.isNotEmpty()) {
            body.addView(chipRow("Same pill size as", others) { o -> listener.matchPill(p, o); listener.sizeDone(); rebuild(true) })
        }
    }

    /** A captioned row of piece chips to tap. */
    private fun chipRow(name: String, list: List<HomeWidgets.Piece>, onPick: (HomeWidgets.Piece) -> Unit): View {
        val box = LinearLayout(context)
        box.orientation = VERTICAL
        box.setPadding(0, dp(12f), 0, 0)
        box.addView(Controls.label(context, name))
        val hs = HorizontalScrollView(context)
        hs.isHorizontalScrollBarEnabled = false
        hs.overScrollMode = OVER_SCROLL_NEVER
        val row = LinearLayout(context)
        row.orientation = HORIZONTAL
        row.setPadding(0, dp(8f), 0, 0)
        for (o in list) {
            val t = TextView(context)
            t.text = nameOf(o)
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            t.setPadding(dp(13f), dp(7f), dp(13f), dp(7f))
            Controls.paintPill(t, false)
            t.setOnClickListener {
                tick()
                t.animate().scaleX(1.08f).scaleY(1.08f).setDuration(Motion.ms(90L)).withEndAction {
                    t.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(200L)).setInterpolator(OvershootInterpolator(2.5f)).start()
                }.start()
                onPick(o)
            }
            row.addView(t, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
        }
        hs.addView(row)
        box.addView(hs)
        return box
    }

    /**
     * A number with a slider under it, − and + at the slider's ends (tap for one step; hold to keep
     * going, faster as you hold), and the number itself to tap and type an exact value. Two short
     * lines, so a few of them still leave the home screen in sight.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun stepper(name: String, unit: String, step: Float, min: Float, maxV: Float, get: () -> Float, set: (Float) -> Unit,
                        slideMax: Float = maxV): View {
        val wrap = LinearLayout(context)
        wrap.orientation = VERTICAL
        wrap.setPadding(0, dp(8f), 0, 0)
        val row = LinearLayout(context)
        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        wrap.addView(row)
        row.addView(Controls.label(context, name), LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(context).apply {
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Retro.INK)
            gravity = Gravity.CENTER
            minWidth = dp(64f)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = Glass(10f * d, d, Glass.Depth.WELL)
        }
        row.addView(value)
        fun paintValue() {
            val txt = "${get().roundToInt()} $unit"
            if (value.text.toString() != txt) value.text = txt
        }
        paintValue()
        values.add { paintValue() }
        value.setOnClickListener {
            tick()
            askNumber(name, get().roundToInt(), min.roundToInt(), maxV.roundToInt(), unit) { v ->
                set(v.toFloat().coerceIn(min, maxV))
                paintValue()
                listener.sizeDone()
            }
        }

        val line = LinearLayout(context)
        line.orientation = HORIZONTAL
        line.gravity = Gravity.CENTER_VERTICAL
        wrap.addView(line, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) })
        fun button(label: String, sign: Int): View {
            val t = TextView(context)
            t.text = label
            t.gravity = Gravity.CENTER
            t.typeface = Fonts.bodyMedium
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            t.setTextColor(Retro.INK)
            t.background = Glass(12f * d, d, Glass.Depth.FLOAT)
            var held = 0
            var interval = 110L
            val bump = {
                // Holding speeds up: after a second it goes by fives.
                val k = if (held > 12) 5f else 1f
                set((get() + sign * step * k).coerceIn(min, maxV))
                paintValue()
            }
            val repeat = object : Runnable {
                override fun run() {
                    if (held == 0) { tick(); t.parent?.requestDisallowInterceptTouchEvent(true) }
                    held++
                    bump()
                    interval = max(28L, (interval * 0.88f).toLong())
                    t.postDelayed(this, interval)
                }
            }
            t.addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) { t.removeCallbacks(repeat) }
            })
            t.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(Motion.ms(90L)).start()
                        held = 0
                        interval = 110L
                        t.postDelayed(repeat, 380L)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        t.removeCallbacks(repeat)
                        v.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(220L)).setInterpolator(OvershootInterpolator(3f)).start()
                        // A tap is one step; a scroll that started here changes nothing.
                        val tapped = e.actionMasked == MotionEvent.ACTION_UP && held == 0
                        if (tapped) { tick(); bump() }
                        if (tapped || held > 0) listener.sizeDone()
                    }
                }
                true
            }
            t.layoutParams = LayoutParams(dp(38f), dp(34f))
            return t
        }
        // A slider between them, so the number stays in sight while you size it (your thumb's on the slider, not the piece).
        val lo = min.roundToInt()
        val hi = max(lo + 1, slideMax.roundToInt())
        val slider = GlassSlider(context, lo, hi, get().roundToInt().coerceIn(lo, hi), ::tick, {}) { v, final ->
            set(v.toFloat().coerceIn(min, maxV))
            paintValue()
            if (final) listener.sizeDone()
        }
        values.add { slider.set(get().roundToInt().coerceIn(lo, hi)) }
        line.addView(button("−", -1))
        line.addView(slider, LayoutParams(0, dp(34f), 1f).apply { leftMargin = dp(4f); rightMargin = dp(4f) })
        line.addView(button("+", 1))
        return wrap
    }

    /** A small box to type an exact number in. */
    private fun askNumber(title: String, current: Int, min: Int, maxV: Int, unit: String, onSet: (Int) -> Unit) {
        val field = EditText(context).apply {
            setText(current.toString())
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "$min–$maxV $unit"
        }
        val box = FrameLayout(context).apply {
            setPadding(dp(22f), dp(8f), dp(22f), 0)
            addView(field)
        }
        val dlg = android.app.AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Set") { _, _ -> field.text.toString().toIntOrNull()?.let { onSet(it.coerceIn(min, maxV)) } }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.setOnDismissListener { if (numberDialog === dlg) numberDialog = null }
        numberDialog = dlg
        dlg.show()
        field.requestFocus()
    }

    /** The number box, if it's open (closed along with the bar). */
    private var numberDialog: android.app.Dialog? = null

    // ---------------------------------------------------------------- where it sits

    private fun buildPlace(p: HomeWidgets.Piece) {
        // Nudge: 1dp a tap; hold to keep going (it speeds up).
        val box = LinearLayout(context)
        box.orientation = VERTICAL
        box.setPadding(0, dp(12f), 0, 0)
        box.addView(Controls.label(context, "Nudge · 1dp a tap, hold to keep going"))
        val row = LinearLayout(context)
        row.orientation = HORIZONTAL
        row.setPadding(0, dp(8f), 0, 0)
        row.addView(nudgeButton("←", -1, 0))
        row.addView(nudgeButton("↑", 0, -1))
        row.addView(nudgeButton("↓", 0, 1))
        row.addView(nudgeButton("→", 1, 0))
        box.addView(row)
        body.addView(box)
        body.addView(Controls.pillsRow(context, "Grows from", HomeWidgets.ALIGNS.toList(), p.align, ::tick) { v -> listener.align(v) })
        body.addView(Controls.pillsRow(context, "Grows", HomeWidgets.VALIGNS.toList(), if (p.vAlign == 2) 1 else 0, ::tick) { v ->
            listener.vAlign(if (v == 1) 2 else 0)
        })
        if (HomeWidgets.turnable(p.type)) {
            body.addView(Controls.pillsRow(context, "Turn", HomeWidgets.TURNS.toList(), p.turn, ::tick) { v ->
                listener.setTurn(p, v)
                rebuild(false)
            })
            if (p.turn == 0) body.addView(note("Auto turns it on its side when you make its pill tall and narrow."))
        }
        val moveBox = LinearLayout(context)
        moveBox.orientation = VERTICAL
        moveBox.setPadding(0, dp(12f), 0, 0)
        moveBox.addView(Controls.label(context, "Move to"))
        val moves = LinearLayout(context)
        moves.orientation = HORIZONTAL
        moves.setPadding(0, dp(8f), 0, 0)
        listOf("Left edge", "Middle", "Right edge").forEachIndexed { i, s ->
            val t = TextView(context)
            t.text = s
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            t.setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            Controls.paintPill(t, false)
            t.setOnClickListener {
                tick()
                t.animate().scaleX(1.06f).scaleY(1.06f).setDuration(Motion.ms(90L)).withEndAction {
                    t.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(180L)).start()
                }.start()
                listener.moveTo(i)
                // "Grows from" may have changed with it.
                post { if (isOpen) rebuild(false) }
            }
            moves.addView(t, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
        }
        moveBox.addView(moves)
        body.addView(moveBox)

        // Joined pills.
        val partners = listener.partners(p)
        if (partners.isNotEmpty()) {
            val names = partners.joinToString(", ") { nameOf(it) }
            body.addView(note("Joined with $names — they share one pill and move together."))
            body.addView(wideAction("Separate from the pill") { listener.separate(p); rebuild(true) })
        } else {
            val list = listener.pieces()?.filter { it.uid != p.uid } ?: emptyList()
            // One chip per pill (a joined pill shows once).
            val seen = HashSet<Int>()
            val targets = list.filter { it.group == 0 || seen.add(it.group) }
            if (targets.isNotEmpty()) body.addView(chipRow("Join into one pill with", targets) { o -> listener.join(p, o); rebuild(true) })
        }
        body.addView(gridRow())
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun nudgeButton(label: String, dx: Int, dy: Int): View {
        val t = TextView(context)
        t.text = label
        t.gravity = Gravity.CENTER
        t.typeface = Fonts.bodyMedium
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        t.setTextColor(Retro.INK)
        t.background = Glass(14f * d, d, Glass.Depth.FLOAT)
        var interval = 120L
        var held = 0
        val repeat = object : Runnable {
            override fun run() {
                if (held == 0) { tick(); t.parent?.requestDisallowInterceptTouchEvent(true) }
                held++
                listener.nudge(dx, dy)
                interval = max(24L, (interval * 0.86f).toLong())
                t.postDelayed(this, interval)
            }
        }
        t.addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { t.removeCallbacks(repeat) }
        })
        t.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(Motion.ms(90L)).start()
                    held = 0
                    interval = 120L
                    t.postDelayed(repeat, 380L)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    t.removeCallbacks(repeat)
                    v.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(220L)).setInterpolator(OvershootInterpolator(3f)).start()
                    // A tap is one step; a scroll that started here moves nothing.
                    val tapped = e.actionMasked == MotionEvent.ACTION_UP && held == 0
                    if (tapped) { tick(); listener.nudge(dx, dy) }
                    if (tapped || held > 0) listener.nudgeDone()
                }
            }
            true
        }
        t.layoutParams = LayoutParams(dp(54f), dp(46f)).apply { rightMargin = dp(8f) }
        return t
    }

    // ---------------------------------------------------------------- the library

    private fun buildLibrary() {
        val have = listener.pieces()?.map { it.type }?.toSet() ?: emptySet()
        val groups = LinkedHashMap<String, MutableList<HomeWidgets.Kind>>()
        for (k in HomeWidgets.KINDS) groups.getOrPut(k.group) { ArrayList() }.add(k)
        val scroll = android.widget.ScrollView(context)
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        val col = LinearLayout(context)
        col.orientation = VERTICAL
        var n = 0
        for ((g, kinds) in groups) {
            col.addView(Controls.label(context, g).apply { setPadding(0, dp(14f), 0, dp(6f)) })
            var row: LinearLayout? = null
            kinds.forEachIndexed { i, k ->
                if (i % 2 == 0) {
                    val r = LinearLayout(context).apply { orientation = HORIZONTAL }
                    row = r
                    col.addView(r, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                val cell = libraryCell(k, k.type in have)
                // The library's cells arrive one after another.
                cell.alpha = 0f
                cell.translationY = 12f * d
                cell.animate().alpha(1f).translationY(0f).setStartDelay(30L + n * 18L).setDuration(Motion.ms(240L))
                    .setInterpolator(DecelerateInterpolator(2f)).withEndAction { cell.animate().setStartDelay(0L) }.start()
                n++
                row!!.addView(cell, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = if (i % 2 == 0) dp(8f) else 0
                    bottomMargin = dp(8f)
                })
            }
            if (kinds.size % 2 == 1) row?.addView(View(context), LayoutParams(0, 1, 1f))
        }
        scroll.addView(col)
        val maxH = (resources.displayMetrics.heightPixels * 0.42f).roundToInt()
        body.addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH))
    }

    private fun libraryCell(k: HomeWidgets.Kind, onScreen: Boolean): View {
        val cell = LinearLayout(context)
        cell.orientation = VERTICAL
        cell.setPadding(dp(14f), dp(11f), dp(12f), dp(11f))
        cell.background = Glass(16f * d, d)
        cell.addView(TextView(context).apply {
            text = k.name
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Retro.INK)
        })
        cell.addView(TextView(context).apply {
            text = if (onScreen) "${k.blurb} · on screen" else k.blurb
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Retro.DIM)
            setPadding(0, dp(2f), 0, 0)
        })
        cell.setOnClickListener {
            if (!isOpen || !adding) return@setOnClickListener
            tick()
            cell.animate().setStartDelay(0L).scaleX(0.94f).scaleY(0.94f).setDuration(Motion.ms(80L)).withEndAction {
                cell.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(160L)).start()
            }.start()
            adding = false
            listener.add(k.type)
            // Nothing new chosen (an Android widget picker that's still open, or was cancelled): back to the list.
            if (isOpen && !adding && selPiece() == null) rebuild(true)
        }
        return cell
    }

    companion object {
        private val OPTION_KINDS = setOf(HomeWidgets.CLOCK, HomeWidgets.NEXT_EVENT, HomeWidgets.WEEK, HomeWidgets.MOON,
            HomeWidgets.DIVIDER, HomeWidgets.STEPS, HomeWidgets.TEXT, HomeWidgets.BUTTONS, HomeWidgets.PORTRAIT,
            HomeWidgets.GLUCOSE, HomeWidgets.GLUCOSE_GRAPH, HomeWidgets.DATE, HomeWidgets.WEATHER, HomeWidgets.BATTERY,
            HomeWidgets.VERSE, HomeWidgets.MUSIC, HomeWidgets.COUNTDOWN, HomeWidgets.NOW)
        private val TINTED = setOf(HomeWidgets.BATTERY, HomeWidgets.GLUCOSE_GRAPH, HomeWidgets.BUTTONS, HomeWidgets.DIVIDER)
    }
}

/** A ScrollView that's never taller than [cap] px (0 = no limit). */
private class CappedScroll(ctx: Context) : android.widget.ScrollView(ctx) {
    var cap = 0
        set(v) { if (field != v) { field = v; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var hs = heightMeasureSpec
        if (cap > 0) {
            val mode = MeasureSpec.getMode(hs)
            val size = MeasureSpec.getSize(hs)
            val lim = if (mode == MeasureSpec.UNSPECIFIED) cap else kotlin.math.min(size, cap)
            hs = MeasureSpec.makeMeasureSpec(lim, MeasureSpec.AT_MOST)
        }
        super.onMeasure(widthMeasureSpec, hs)
    }
}

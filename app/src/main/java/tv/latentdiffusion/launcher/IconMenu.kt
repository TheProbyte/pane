package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/** Pictures you chose to use as an app's icon (any app, web app or shortcut). */
object CustomIcons {
    private fun dir(ctx: Context) = File(ctx.filesDir, "icons").apply { mkdirs() }

    private fun name(key: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        return md.digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".png"
    }

    fun file(ctx: Context, key: String) = File(dir(ctx), name(key))

    fun has(ctx: Context, key: String) = file(ctx, key).exists()

    /** Every saved picture's file name (checked once per app-list load). */
    fun names(ctx: Context): Set<String> = dir(ctx).list()?.toHashSet() ?: emptySet()

    fun fileNameFor(key: String) = name(key)

    fun lastModified(ctx: Context, key: String) = file(ctx, key).lastModified()

    fun load(ctx: Context, key: String): Bitmap? = try {
        BitmapFactory.decodeFile(file(ctx, key).absolutePath)
    } catch (e: Exception) {
        null
    }

    /**
     * Saves [src] as a square icon. A logo with see-through edges is fitted (with a little room);
     * a photo or opaque picture is cropped to fill. Returns whether it was see-through.
     */
    fun save(ctx: Context, key: String, src: Bitmap): Boolean {
        val side = 256
        val clear = src.hasAlpha() && listOf(0 to 0, src.width - 1 to 0, 0 to src.height - 1, src.width - 1 to src.height - 1)
            .count { (x, y) -> (src.getPixel(x, y) ushr 24) < 128 } >= 2
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        if (clear) {
            val s = side * 0.84f / maxOf(w, h)
            c.translate((side - w * s) / 2f, (side - h * s) / 2f)
            c.scale(s, s)
        } else {
            val s = side / minOf(w, h)
            c.translate((side - w * s) / 2f, (side - h * s) / 2f)
            c.scale(s, s)
        }
        c.drawBitmap(src, 0f, 0f, p)
        file(ctx, key).outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return clear
    }

    fun remove(ctx: Context, key: String) {
        file(ctx, key).delete()
    }
}

/**
 * Hold an app (in the app list, or Change icon in its hold menu): pick how its icon is drawn,
 * use a picture instead, and a few app actions. A card near the bottom, under your thumb.
 */
@SuppressLint("ViewConstructor")
class IconMenu(
    ctx: Context,
    private val store: Store,
    /** The blurred backdrop, for the same frosted glass as search and the hold menu. */
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
) : FrameLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val scrim = View(ctx)
    private val card = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val chips = LinearLayout(ctx)
    private val rows = LinearLayout(ctx)
    private var app: AppEntry? = null
    private var onStyle: ((Int) -> Unit)? = null

    var isOpen = false
        private set

    init {
        visibility = GONE
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, 0.55f))
        scrim.setOnClickListener { hide() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(22), dp(20), dp(22), dp(12))
        card.isClickable = true // taps on the card don't close it

        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        title.setTextColor(Retro.INK)
        title.isSingleLine = true
        title.ellipsize = TextUtils.TruncateAt.END
        card.addView(title)

        val label = TextView(ctx)
        label.text = "ICON"
        label.typeface = Fonts.bodyMedium
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        label.letterSpacing = 0.16f
        label.setTextColor(Retro.DIM)
        label.setPadding(0, dp(14), 0, dp(10))
        card.addView(label)

        chips.orientation = LinearLayout.HORIZONTAL
        card.addView(chips, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        rows.orientation = LinearLayout.VERTICAL
        card.addView(rows, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(24)
        })
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars()).bottom
            (card.layoutParams as LayoutParams).bottomMargin = bars + dp(12)
            card.requestLayout()
            insets
        }
    }

    /** [actions]: label → what it does (the menu closes first). [onStyle]: -1 auto, else a style index. */
    fun show(app: AppEntry, actions: List<Pair<String, () -> Unit>>, onStyle: (Int) -> Unit) {
        this.app = app
        this.onStyle = onStyle
        title.text = app.label
        applyLook()
        buildChips()
        rows.removeAllViews()
        for ((i, pair) in actions.withIndex()) {
            val (text, act) = pair
            if (i > 0) rows.addView(View(context).apply { setBackgroundColor(Retro.withAlpha(Retro.INK, 0.08f)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))
            rows.addView(row(text) { hide(); act() })
        }
        isOpen = true
        visibility = VISIBLE
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        scrim.alpha = 0f
        Motion.glide(scrim, Motion.text(), alpha = 1f)
        // Springs up from the bottom like Bloom's other glass, a touch of overshoot, then the parts settle in.
        card.alpha = 0f
        card.translationY = 36f * d
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        card.pivotY = card.height.toFloat().takeIf { it > 0f } ?: (300f * d)
        Motion.glide(card, Motion.sheet(), y = 0f, alpha = 1f, scale = 1f)
        for (k in 0 until chips.childCount) {
            val v = chips.getChildAt(k)
            v.alpha = 0f; v.scaleX = 0.7f; v.scaleY = 0.7f
            Motion.glide(v, Motion.pop(), alpha = 1f, scale = 1f, after = 60L + k * 35L)
        }
        for (k in 0 until rows.childCount) Motion.enter(rows.getChildAt(k), 120L + k * 22L, 8f)
    }

    fun hide() {
        if (!isOpen) return
        isOpen = false
        Motion.glide(scrim, Motion.leave(), alpha = 0f)
        Motion.glide(card, Motion.leave(), y = 24f * d, alpha = 0f, scale = 0.96f) { if (!isOpen) visibility = GONE }
    }

    /** Frosted glass over the photo, like search and the hold menu (a plain card if there's no photo). */
    private fun applyLook() {
        val src = glassSource()
        card.background = Glass.over(card, src, 28f * d, d, Glass.Depth.FLOAT)
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, if (src != null) 0.28f else 0.55f))
        card.clipToOutline = true
        card.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 28f * d)
            }
        }
    }

    /** The app just changed (a new picture loaded): redraw the previews. */
    fun refresh(newApp: AppEntry?) {
        if (!isOpen || newApp == null || newApp.key != app?.key) return
        app = newApp
        buildChips()
    }

    private fun buildChips() {
        chips.removeAllViews()
        val a = app ?: return
        val cur = store.iconOverride(a.key)
        for (i in -1..3) {
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            val chip = StyleChip(context, a, if (i < 0) Glyph.style else i, i == cur)
            col.addView(chip, LinearLayout.LayoutParams(dp(54), dp(54)))
            val t = TextView(context)
            t.text = NAMES[i + 1]
            t.typeface = if (i == cur) Fonts.bodyMedium else Fonts.body
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            t.setTextColor(if (i == cur) Retro.INK else Retro.DIM)
            t.isSingleLine = true
            t.setPadding(0, dp(6), 0, 0)
            col.addView(t)
            col.setOnClickListener {
                if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onStyle?.invoke(i)
                buildChips()
            }
            chips.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun row(text: String, onTap: () -> Unit): View {
        val t = TextView(context)
        t.text = text
        t.typeface = Fonts.bodyMedium
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        t.setTextColor(if (text.startsWith("Delete") || text == "Uninstall") Retro.RING[0] else Retro.INK)
        t.setPadding(dp(10), dp(13), dp(10), dp(13))
        // A soft glass press, instead of nothing.
        t.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(Retro.withAlpha(Retro.INK, 0.09f)); cornerRadius = 12f * d
            })
        }
        t.setOnClickListener {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onTap()
        }
        return t
    }

    private class StyleChip(ctx: Context, val app: AppEntry, val glyphStyle: Int, val picked: Boolean) : View(ctx) {
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun onDraw(canvas: Canvas) {
            val dd = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - 4f * dd
            disc.color = Retro.withAlpha(Retro.INK, 0.09f)
            canvas.drawCircle(cx, cy, r, disc)
            Glyph.drawInsideAs(canvas, app, glyphStyle, cx, cy, r, 1f, Retro.RING[1], 0f)
            ring.strokeWidth = if (picked) 2.5f * dd else 1f * dd
            ring.color = if (picked) Retro.RING[1] else Retro.withAlpha(Retro.INK, 0.18f)
            canvas.drawCircle(cx, cy, r + (if (picked) 2.5f else 0f) * dd, ring)
        }
    }

    companion object {
        private val NAMES = arrayOf("Auto", "Themed", "Duotone", "Full color", "Letters")
    }
}

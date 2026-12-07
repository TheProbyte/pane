package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/** Ring colors picked out of the backdrop photo, kept warm and readable on dark glass. */
object PhotoPalette {
    fun extract(photo: Bitmap, count: Int = 5): IntArray? {
        val w = 64
        val h = max(1, (64f * photo.height / photo.width).toInt())
        val small = Bitmap.createScaledBitmap(photo, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== photo) small.recycle()
        val buckets = 24
        val weight = FloatArray(buckets)
        val rs = FloatArray(buckets)
        val gs = FloatArray(buckets)
        val bs = FloatArray(buckets)
        val hsv = FloatArray(3)
        for (p in px) {
            Color.colorToHSV(p, hsv)
            if (hsv[1] < 0.18f || hsv[2] < 0.16f) continue
            // Lively, mid-bright colors count most; near-white and near-black count least.
            val wgt = hsv[1] * (1f - kotlin.math.abs(hsv[2] - 0.62f))
            val b = ((hsv[0] / 360f) * buckets).toInt().coerceIn(0, buckets - 1)
            weight[b] += wgt
            rs[b] += Color.red(p) * wgt
            gs[b] += Color.green(p) * wgt
            bs[b] += Color.blue(p) * wgt
        }
        val total = weight.sum()
        if (total < 4f) return null
        val order = (0 until buckets).sortedByDescending { weight[it] }
        val picked = ArrayList<Int>()
        val hues = ArrayList<Float>()
        for (b in order) {
            if (weight[b] < total * 0.015f) break
            val c = Color.rgb((rs[b] / weight[b]).toInt(), (gs[b] / weight[b]).toInt(), (bs[b] / weight[b]).toInt())
            Color.colorToHSV(c, hsv)
            if (hues.any { hueDist(it, hsv[0]) < 28f }) continue
            hues.add(hsv[0])
            picked.add(tame(c))
            if (picked.size == count) break
        }
        if (picked.size < 2) return null
        // Not enough distinct colors in the photo: fill in with neighbors of the strongest ones.
        var k = 0
        while (picked.size < count) {
            Color.colorToHSV(picked[k % hues.size], hsv)
            hsv[0] = (hsv[0] + 38f * (1 + k / hues.size) * (if (k % 2 == 0) 1 else -1) + 360f) % 360f
            picked.add(tame(Color.HSVToColor(hsv)))
            k++
        }
        return picked.toIntArray()
    }

    private fun hueDist(a: Float, b: Float): Float {
        val d = kotlin.math.abs(a - b) % 360f
        return min(d, 360f - d)
    }

    private fun tame(c: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        hsv[1] = hsv[1].coerceIn(0.42f, 0.74f)
        hsv[2] = hsv[2].coerceIn(0.74f, 0.9f)
        return Color.HSVToColor(hsv)
    }
}

/** Sunset and sunrise, worked out on the phone from a rough location (no network needed). */
object Night {
    /** How much of the night tint to use right now, 0..1. */
    fun amount(store: Store, now: Calendar = Calendar.getInstance()): Float {
        return when (store.nightMode) {
            2 -> 1f
            1 -> {
                val (rise, set) = sunTimes(store.lastLat, store.lastLon, now)
                val m = now.get(Calendar.HOUR_OF_DAY) * 60f + now.get(Calendar.MINUTE) + now.get(Calendar.SECOND) / 60f
                // Ease in from 20 min before sunset to 40 min after; ease out around sunrise.
                val evening = ((m - (set - 20f)) / 60f).coerceIn(0f, 1f)
                val morning = 1f - ((m - (rise - 30f)) / 50f).coerceIn(0f, 1f)
                max(if (m > 720f) evening else 0f, if (m < 720f) morning else 0f)
            }
            else -> 0f
        }
    }

    /** Local sunrise and sunset in minutes after midnight. Falls back to 7:00 and 19:00 without a location. */
    fun sunTimes(lat: Float, lon: Float, now: Calendar): Pair<Float, Float> {
        if (lat.isNaN() || lon.isNaN()) return 420f to 1140f
        val n = now.get(Calendar.DAY_OF_YEAR)
        val g = 2.0 * Math.PI / 365.0 * (n - 1)
        val eq = 229.18 * (0.000075 + 0.001868 * cos(g) - 0.032077 * sin(g) - 0.014615 * cos(2 * g) - 0.040849 * sin(2 * g))
        val decl = 0.006918 - 0.399912 * cos(g) + 0.070257 * sin(g) - 0.006758 * cos(2 * g) +
            0.000907 * sin(2 * g) - 0.002697 * cos(3 * g) + 0.00148 * sin(3 * g)
        val latR = Math.toRadians(lat.toDouble())
        val x = cos(Math.toRadians(90.833)) / (cos(latR) * cos(decl)) - tan(latR) * tan(decl)
        if (x > 1.0 || x < -1.0) return 420f to 1140f // polar day or night
        val ha = Math.toDegrees(acos(x))
        val offset = TimeZone.getDefault().getOffset(now.timeInMillis) / 60000.0
        val rise = 720 - 4 * (lon + ha) - eq + offset
        val set = 720 - 4 * (lon - ha) - eq + offset
        return (((rise % 1440) + 1440) % 1440).toFloat() to (((set % 1440) + 1440) % 1440).toFloat()
    }
}

/** Lays a warm, dim filter over everything when night mode is on. Touches pass straight through. */
class NightOverlay(ctx: Context, private val store: Store) : View(ctx) {
    private val warm = Paint()
    private val dim = Paint()
    var amount = 0f
        private set

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun update() {
        val a = Night.amount(store)
        if (kotlin.math.abs(a - amount) > 0.004f) {
            amount = a
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (amount <= 0.004f) return
        // A thin amber wash, then a little dark: warmer and dimmer. (Painted over, not multiplied,
        // because the home screen is see-through to the wallpaper.)
        warm.color = Retro.withAlpha(Color.rgb(255, 128, 40), 0.13f * amount)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), warm)
        dim.color = Retro.withAlpha(Color.BLACK, 0.24f * amount)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
    }
}

/** A wrap-around row of color swatches; the first one is "automatic". */
@SuppressLint("ViewConstructor")
class SwatchRow(ctx: Context, private val colors: IntArray, private val haptics: () -> Boolean = { true }, private val onPick: (Int) -> Unit) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val size = 30f * d
    private val gap = 10f * d
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    var selected = 0
        set(v) { field = v; invalidate() }
    /** What "automatic" currently looks like. */
    var autoColor = Retro.RING[0]
        set(v) { field = v; invalidate() }

    /** Room around the swatches for the selection ring, so it's never clipped at the edges. */
    private val inset = 7f * d

    private fun perRow(w: Int) = max(1, ((w - 2 * inset + gap) / (size + gap)).toInt())

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rows = (colors.size + 1 + perRow(w) - 1) / perRow(w)
        setMeasuredDimension(w, (rows * (size + gap) - gap + 2 * inset + 6f * d).toInt())
    }

    private fun center(k: Int): Pair<Float, Float> {
        val n = perRow(width)
        return (inset + size / 2f + (k % n) * (size + gap)) to (inset + 3f * d + size / 2f + (k / n) * (size + gap))
    }

    override fun onDraw(c: Canvas) {
        for (k in 0..colors.size) {
            val (x, y) = center(k)
            val col = if (k == 0) autoColor else colors[k - 1]
            val sel = if (k == 0) selected == 0 else selected == colors[k - 1]
            fill.color = col
            if (k == 0) {
                // "Auto": half the current color, half cream, so it reads as "follows the theme".
                c.drawArc(x - size / 2f, y - size / 2f, x + size / 2f, y + size / 2f, 90f, 180f, true, fill)
                fill.color = Retro.withAlpha(Retro.INK, 0.85f)
                c.drawArc(x - size / 2f, y - size / 2f, x + size / 2f, y + size / 2f, 270f, 180f, true, fill)
            } else {
                c.drawCircle(x, y, size / 2f, fill)
            }
            if (sel) {
                ring.color = Retro.INK
                ring.strokeWidth = 2f * d
                c.drawCircle(x, y, size / 2f + 4f * d, ring)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return true
        if (e.actionMasked != MotionEvent.ACTION_UP) return true
        for (k in 0..colors.size) {
            val (x, y) = center(k)
            if (kotlin.math.hypot(e.x - x, e.y - y) < size / 2f + gap / 2f) {
                val v = if (k == 0) 0 else colors[k - 1]
                selected = v
                if (haptics()) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                onPick(v)
                return true
            }
        }
        return true
    }
}

/** Search smarts: fuzzy app matching, timers and unit conversions. */
object SearchSmarts {

    /** How well [label] matches what was typed; higher is better, -1 = no match. */
    fun score(label: String, q: String): Int {
        if (q.isEmpty()) return 0
        val l = label.lowercase(Locale.getDefault())
        if (l == q) return 1000
        if (l.startsWith(q)) return 900 - l.length
        val squashed = l.filter { it.isLetterOrDigit() }
        if (squashed.startsWith(q)) return 860 - l.length
        val words = l.split(' ', '-', '_', '.', ':', '&', '/').filter { it.isNotEmpty() }
        if (words.any { it.startsWith(q) }) return 800 - l.length
        val initials = words.joinToString("") { it.take(1) }
        if (q.length >= 2 && initials.startsWith(q)) return 760 - l.length
        if (l.contains(q)) return 700 - l.length
        if (q.length < 2) return -1
        // Letters in order with gaps ("yts" → "YT Studio"): close together and at word starts is better.
        var i = 0
        var score = 400
        var last = -1
        for (ch in q) {
            if (ch == ' ') continue
            var found = -1
            var k = i
            while (k < l.length) { if (l[k] == ch) { found = k; break }; k++ }
            if (found < 0) return -1
            if (last >= 0) score -= min(30, (found - last - 1) * 6)
            if (found == 0 || !l[found - 1].isLetterOrDigit()) score += 12
            last = found
            i = found + 1
        }
        return max(1, score - l.length)
    }

    /** A small bonus for apps you open a lot, so they float to the top among similar matches. */
    fun useBonus(uses: Int) = (28.0 * ln(1.0 + uses)).toInt()

    /** "timer 10", "10 min timer", "timer 1h30m", "timer 90s" → seconds, or null. */
    fun timerSeconds(q: String): Int? {
        val t = q.trim().lowercase(Locale.getDefault())
        val body = Regex("^(?:set\\s+)?(?:an?\\s+)?timer\\s+(?:for\\s+)?(.+)$").find(t)?.groupValues?.get(1)
            ?: Regex("^(.+?)\\s+timer$").find(t)?.groupValues?.get(1)
            ?: return null
        var secs = 0.0
        var any = false
        val rest = Regex("(\\d+(?:\\.\\d+)?)\\s*(hours|hour|hrs|hr|h|minutes|minute|mins|min|m|seconds|second|secs|sec|s)?").replace(body) { m ->
            any = true
            val v = m.groupValues[1].toDouble()
            secs += v * when (m.groupValues[2]) {
                "hours", "hour", "hrs", "hr", "h" -> 3600
                "seconds", "second", "secs", "sec", "s" -> 1
                else -> 60
            }
            ""
        }
        if (!any || rest.replace("and", "").isNotBlank()) return null
        val s = secs.toInt()
        return if (s in 1..86400) s else null
    }

    fun describeSeconds(s: Int): String {
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        val parts = ArrayList<String>()
        if (h > 0) parts.add("$h hr")
        if (m > 0) parts.add("$m min")
        if (sec > 0) parts.add("$sec sec")
        return parts.joinToString(" ")
    }

    private class Measure(val dim: String, val factor: Double, val offset: Double = 0.0, val show: String)

    private val units: Map<String, Measure> = HashMap<String, Measure>().apply {
        fun add(names: String, u: Measure) = names.split(',').forEach { put(it.trim(), u) }
        add("m,meter,meters,metre,metres", Measure("len", 1.0, show = "m"))
        add("km,kilometer,kilometers,kilometre,kilometres,k", Measure("len", 1000.0, show = "km"))
        add("cm,centimeter,centimeters", Measure("len", 0.01, show = "cm"))
        add("mm,millimeter,millimeters", Measure("len", 0.001, show = "mm"))
        add("mi,mile,miles", Measure("len", 1609.344, show = "mi"))
        add("ft,foot,feet,'", Measure("len", 0.3048, show = "ft"))
        add("in,inch,inches,\"", Measure("len", 0.0254, show = "in"))
        add("yd,yard,yards", Measure("len", 0.9144, show = "yd"))
        add("g,gram,grams", Measure("mass", 1.0, show = "g"))
        add("kg,kilo,kilos,kilogram,kilograms", Measure("mass", 1000.0, show = "kg"))
        add("mg,milligram,milligrams", Measure("mass", 0.001, show = "mg"))
        add("lb,lbs,pound,pounds", Measure("mass", 453.59237, show = "lb"))
        add("oz,ounce,ounces", Measure("mass", 28.349523, show = "oz"))
        add("st,stone", Measure("mass", 6350.29318, show = "st"))
        add("ml,milliliter,milliliters,millilitre", Measure("vol", 1.0, show = "ml"))
        add("l,liter,liters,litre,litres", Measure("vol", 1000.0, show = "L"))
        add("cup,cups", Measure("vol", 236.588, show = "cups"))
        add("tbsp,tablespoon,tablespoons", Measure("vol", 14.7868, show = "tbsp"))
        add("tsp,teaspoon,teaspoons", Measure("vol", 4.92892, show = "tsp"))
        add("floz,fl oz,fluid ounce,fluid ounces", Measure("vol", 29.5735, show = "fl oz"))
        add("gal,gallon,gallons", Measure("vol", 3785.41, show = "gal"))
        add("qt,quart,quarts", Measure("vol", 946.353, show = "qt"))
        add("pt,pint,pints", Measure("vol", 473.176, show = "pt"))
        add("c,°c,celsius,centigrade", Measure("temp", 1.0, 0.0, show = "°C"))
        add("f,°f,fahrenheit", Measure("temp", 5.0 / 9.0, -32.0, show = "°F"))
        add("kelvin", Measure("temp", 1.0, -273.15, show = "K"))
        add("mph", Measure("speed", 0.44704, show = "mph"))
        add("kph,km/h,kmh", Measure("speed", 0.2777778, show = "km/h"))
        add("m/s", Measure("speed", 1.0, show = "m/s"))
        add("sec,secs,second,seconds", Measure("time", 1.0, show = "sec"))
        add("min,mins,minute,minutes", Measure("time", 60.0, show = "min"))
        add("h,hr,hrs,hour,hours", Measure("time", 3600.0, show = "hr"))
        add("day,days", Measure("time", 86400.0, show = "days"))
        add("week,weeks,wk", Measure("time", 604800.0, show = "weeks"))
        add("kb", Measure("data", 1e3, show = "KB"))
        add("mb", Measure("data", 1e6, show = "MB"))
        add("gb", Measure("data", 1e9, show = "GB"))
        add("tb", Measure("data", 1e12, show = "TB"))
    }

    /** What a lone unit converts to when you don't say ("5 mi" → km). */
    private val defaults = mapOf(
        "mi" to "km", "km" to "mi", "ft" to "m", "m" to "ft", "in" to "cm", "cm" to "in", "yd" to "m",
        "lb" to "kg", "kg" to "lb", "oz" to "g", "g" to "oz", "st" to "kg",
        "cups" to "ml", "ml" to "cups", "L" to "gal", "gal" to "L", "fl oz" to "ml", "tbsp" to "ml", "tsp" to "ml", "qt" to "L", "pt" to "ml",
        "°F" to "°C", "°C" to "°F", "mph" to "km/h", "km/h" to "mph",
    )

    /** "5 mi in km", "100 f to c", "3 cups" → "8.05 km" and so on, or null. */
    fun convert(q: String): String? {
        val t = q.trim().lowercase(Locale.getDefault())
        val two = Regex("^(-?\\d+(?:\\.\\d+)?)\\s*(.+?)\\s+(?:to|in|into|as|=)\\s+(.+)$").find(t)
        val (num, fromName, toName) = if (two != null) {
            Triple(two.groupValues[1], two.groupValues[2].trim(), two.groupValues[3].trim())
        } else {
            val one = Regex("^(-?\\d+(?:\\.\\d+)?)\\s*([a-z°/\"' ]+)$").find(t) ?: return null
            val from = units[one.groupValues[2].trim()] ?: return null
            val to = defaults[from.show] ?: return null
            Triple(one.groupValues[1], one.groupValues[2].trim(), units.entries.first { it.value.show == to }.key)
        }
        val from = units[fromName] ?: return null
        val to = units[toName] ?: return null
        if (from.dim != to.dim || from === to) return null
        val v = num.toDoubleOrNull() ?: return null
        val base = (v + from.offset) * from.factor
        val out = base / to.factor - to.offset
        return "${fmt(v)} ${from.show} = ${fmt(out)} ${to.show}"
    }

    private fun fmt(v: Double): String {
        val a = kotlin.math.abs(v)
        val s = when {
            a >= 1000 -> String.format(Locale.US, "%,.0f", v)
            a >= 100 -> String.format(Locale.US, "%.1f", v)
            a >= 1 -> String.format(Locale.US, "%.2f", v)
            else -> String.format(Locale.US, "%.3f", v)
        }
        return if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
    }
}

/**
 * The home screen's background, shared by the launcher and the system wallpaper so they match
 * pixel for pixel: the photo (center-cropped), a dark veil, and film grain.
 */
object HomeBackdrop {

    /** Screenshots on an emulator with no graphics card: live blurs are left out (they stop it). */
    val soft: Boolean get() = DebugHooks.soft

    private var grain: Bitmap? = null

    /** The same grain every time (fixed seed), so the wallpaper and the live screen line up. */
    fun grainBitmap(): Bitmap {
        grain?.let { return it }
        val n = 192
        val rnd = java.util.Random(1979L)
        val g = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        g.setPixels(IntArray(n * n) { val v = rnd.nextInt(256); Color.argb(255, v, v, v) }, 0, n, 0, 0, n, n)
        grain = g
        return g
    }

    private var wpScale = 0f

    /**
     * How much Android enlarges the wallpaper behind a home screen that doesn't ask otherwise
     * (its "max wallpaper scale", 1.1 on Pixels; only Pixel's own launcher can ask for less).
     * Every copy of the photo is drawn at this size so it matches the wallpaper exactly.
     */
    fun wallpaperScale(): Float {
        // Our own live wallpaper ignores Android's zoom, so it's always shown at its true size.
        if (liveWallpaper) return 1f
        if (wpScale > 0f) return wpScale
        wpScale = try {
            val r = android.content.res.Resources.getSystem()
            val id = r.getIdentifier("config_wallpaperMaxScale", "dimen", "android")
            if (id != 0) r.getFloat(id).takeIf { it in 1f..1.5f } ?: 1.1f else 1.1f
        } catch (e: Exception) {
            1.1f
        }
        return wpScale
    }

    /** The whole display's size, which the wallpaper (and so every copy of the photo) is cut to. */
    fun screenSize(ctx: android.content.Context): Pair<Int, Int> = try {
        val b = ctx.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        b.width() to b.height()
    } catch (e: Exception) {
        ctx.resources.displayMetrics.widthPixels to ctx.resources.displayMetrics.heightPixels
    }

    /**
     * Where [v] sits on the display, ignoring slide animations (translation), so glass inside it
     * lines up with the wallpaper behind. Written into [out] as x, y.
     */
    fun screenOffset(v: android.view.View, out: IntArray) {
        val root = v.rootView
        root.getLocationOnScreen(out)
        var x = 0
        var y = 0
        var cur: android.view.View = v
        while (cur !== root) {
            val parent = cur.parent as? android.view.View ?: break
            // A parent's scroll moves its children; a view's own scroll doesn't move its background.
            x += cur.left - parent.scrollX
            y += cur.top - parent.scrollY
            cur = parent
        }
        out[0] += x
        out[1] += y
    }

    /** Look settings that are drawn on top of the photo (the same everywhere the photo appears). */
    class Look(val dim: Float, val grain: Int, val vignette: Boolean, val focus: Float)

    private val GRAIN = intArrayOf(0, 22, 36, 54)
    /** Which part of the photo shows where it's cropped: middle, top (or left), bottom (or right). */
    private val FOCUS = floatArrayOf(0.5f, 0f, 1f)

    @Volatile var look = Look(0.55f, 22, false, 0.5f)

    fun lookFrom(store: Store) = Look(
        store.bdDim.coerceIn(0, 90) / 100f, GRAIN[store.bdGrain.coerceIn(0, 3)], store.bdVignette, FOCUS[store.bdFocus.coerceIn(0, 2)],
    )

    /** How the photo is fitted to a [w]×[h] screen: (scale, left, top) in photo pixels. Honors the photo position setting. */
    fun fit(pw: Int, ph: Int, w: Float, h: Float, out: FloatArray) {
        val s = max(w / pw, h / ph)
        out[0] = s
        // Only one direction is ever cropped, so one setting covers tall and wide photos.
        out[1] = (pw - w / s) * look.focus
        out[2] = (ph - h / s) * look.focus
    }

    private val fitTmp = FloatArray(3)

    /** Where the photo with its color and blur applied is saved. */
    const val LOOK_FILE = "backdrop_look.jpg"

    /** What the graded copy depends on: the photo itself, its color tone and blur. */
    fun processSig(store: Store, raw: java.io.File) = "${store.bdTone}|${store.bdBlur}|${raw.lastModified()}"

    /** Every look setting, for knowing when the wallpaper needs redrawing. */
    fun lookKey(store: Store) =
        "${store.bdDim}|${store.bdGrain}|${store.bdBlur}|${store.bdTone}|${store.bdVignette}|${store.bdFocus}"

    /** The photo's crop for a [w]×[h] screen, exactly as the home screen draws it. */
    fun crop(photo: Bitmap, w: Int, h: Int, out: android.graphics.Rect) {
        fit(photo.width, photo.height, w.toFloat(), h.toFloat(), fitTmp)
        val s = fitTmp[0]
        val sx = fitTmp[1]
        val sy = fitTmp[2]
        out.set(sx.toInt(), sy.toInt(), (sx + w / s).toInt(), (sy + h / s).toInt())
    }

    /** A soft darkening toward the corners, for a [w]×[h] area centered at (cx, cy). */
    fun vignetteShader(cx: Float, cy: Float, w: Float, h: Float): android.graphics.RadialGradient =
        android.graphics.RadialGradient(
            cx, cy, kotlin.math.hypot(w, h) / 2f,
            intArrayOf(0, 0, Retro.withAlpha(Retro.BG, 0.62f)), floatArrayOf(0f, 0.5f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )

    /**
     * The photo with its color tone and blur applied (done once, saved, then reused):
     * tone 0 natural, 1 warm, 2 cool, 3 mono, 4 faded film, 5 vivid; blur 0 off, 1 soft, 2 dreamy.
     */
    fun process(raw: Bitmap, tone: Int, blur: Int): Bitmap {
        var out = raw
        if (tone != 0) {
            val cm = android.graphics.ColorMatrix()
            when (tone) {
                1 -> cm.setScale(1.08f, 1.0f, 0.86f, 1f)
                2 -> cm.setScale(0.9f, 0.98f, 1.08f, 1f)
                3 -> {
                    cm.setSaturation(0f)
                    cm.postConcat(android.graphics.ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 8f, 0f, 1f, 0f, 0f, 2f, 0f, 0f, 1f, 0f, -6f, 0f, 0f, 0f, 1f, 0f)))
                }
                4 -> {
                    cm.setSaturation(0.72f)
                    cm.postConcat(android.graphics.ColorMatrix(floatArrayOf(0.86f, 0f, 0f, 0f, 28f, 0f, 0.86f, 0f, 0f, 22f, 0f, 0f, 0.86f, 0f, 14f, 0f, 0f, 0f, 1f, 0f)))
                }
                5 -> cm.setSaturation(1.3f)
            }
            val b = Bitmap.createBitmap(raw.width, raw.height, Bitmap.Config.ARGB_8888)
            Canvas(b).drawBitmap(raw, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(cm) })
            out = b
        }
        if (blur == 1) out = Blur.make(out, 2, 1f / 140f)
        if (blur == 2) out = Blur.make(out, 4, 1f / 60f)
        return out
    }

    /** Renders the whole background for a [w]×[h] screen. [mode]: 0 plain, 1 grain, 2 photo + grain. */
    fun render(photo: Bitmap?, mode: Int, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawOn(Canvas(out), photo, mode, w, h)
        return out
    }

    /** The decoded backdrop photo, shared with the live wallpaper (same process) so it isn't decoded twice. */
    @Volatile var photo: Bitmap? = null

    /** True when the launcher's own live wallpaper is the home wallpaper: Android never zooms it. */
    @Volatile var liveWallpaper = false

    /** Draws the whole background onto [c] (a [w]×[h] screen). */
    fun drawOn(c: Canvas, photo: Bitmap?, mode: Int, w: Int, h: Int) {
        val lk = look
        c.drawColor(Retro.BG)
        if (mode == 2 && photo != null) {
            val src = android.graphics.Rect()
            crop(photo, w, h, src)
            c.drawBitmap(photo, src, android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            c.drawColor(Retro.withAlpha(Retro.BG, lk.dim))
            if (lk.vignette) c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = vignetteShader(w / 2f, h / 2f, w.toFloat(), h.toFloat()) })
        }
        val grain = if (mode == 0) 0 else lk.grain
        if (grain > 0) {
            val p = Paint().apply {
                shader = android.graphics.BitmapShader(grainBitmap(), android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
                alpha = grain
            }
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }
    }
}

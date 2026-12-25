package tv.latentdiffusion.launcher

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.widget.Toast

class AppEntry(
    val key: String,
    val label: String,
    val component: ComponentName,
    val user: UserHandle,
    /** The app's themed (monochrome) icon layer, if it ships one. */
    val mono: Drawable?,
    /** The app's normal full-color icon. */
    val icon: Drawable?,
    /** For a pinned shortcut (a web app added from Chrome, etc.): its id and the app that made it. */
    val shortcutId: String? = null,
    val shortcutPkg: String? = null,
    /** For a website added as an app: its id and address. */
    val webId: Int = 0,
    val webUrl: String? = null,
    /** When the picture you chose for this app was saved (0: its own icon). */
    val iconSig: Long = 0L,
) {
    val isShortcut get() = shortcutId != null
    val isWeb get() = webUrl != null

    val letter: String = label.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

    /** A one-color logo mask made from the real icon, for apps that don't ship a themed icon. */
    @Volatile var autoGlyph: android.graphics.Bitmap? = null
    @Volatile var autoGlyphTried = false

    /**
     * The themed icon, measured once: how much to enlarge it so small ones (a tiny logo, a thin
     * wordmark) match the rest, where its middle is, and whether it's unusable (a solid block).
     */
    @Volatile var monoMeasured = false
    @Volatile var monoBad = false
    @Volatile var monoScale = 1f
    @Volatile var monoDx = 0f
    @Volatile var monoDy = 0f

    /** True when the icon is mostly light, so the duotone flips to keep a dark background. */
    @Volatile var lightIcon: Boolean? = null

    /** The app's own background (what it shows while starting), so opening it can blend into it. 0 = unknown. */
    @Volatile var bgColor: Int = 0
    /** Something's waiting from it in the notification shade: a small dot sits on its icon. */
    @Volatile var badge = false
    @Volatile var bgTried = false
}

class AppRepo(private val ctx: Context, private val store: Store) {
    companion object {
        /** One background thread for icon work, shared across restarts (not one per screen). */
        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor()
    }

    private val launcherApps = ctx.getSystemService(LauncherApps::class.java)
    private val byKey = HashMap<String, AppEntry>()

    var apps: List<AppEntry> = emptyList()
        private set

    private val worker get() = WORKER
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var generation = 0

    private fun load(): List<AppEntry> {
        val user = Process.myUserHandle()
        val raw = try {
            launcherApps.getActivityList(null, user)
        } catch (e: Exception) {
            emptyList()
        }
        val apps = raw
            .filter { it.componentName.packageName != ctx.packageName }
            .map { info ->
                val icon = try { info.getIcon(0) } catch (e: Exception) { null }
                val mono = (icon as? AdaptiveIconDrawable)?.monochrome?.mutate()
                AppEntry(info.componentName.flattenToString(), info.label.toString(), info.componentName, user, mono, icon?.mutate())
            }
        return withCustomIcons(apps + pinnedShortcuts(user) + webApps(user)).sortedBy { it.label.lowercase() }
    }

    /** Apps you gave your own picture: that picture becomes the icon (and every style works from it). */
    private fun withCustomIcons(list: List<AppEntry>): List<AppEntry> {
        val saved = CustomIcons.names(ctx)
        if (saved.isEmpty()) return list
        return list.map { e ->
            if (CustomIcons.fileNameFor(e.key) !in saved) return@map e
            val bmp = CustomIcons.load(ctx, e.key) ?: return@map e
            AppEntry(
                e.key, e.label, e.component, e.user, null,
                android.graphics.drawable.BitmapDrawable(ctx.resources, bmp),
                e.shortcutId, e.shortcutPkg, e.webId, e.webUrl,
                iconSig = CustomIcons.lastModified(ctx, e.key),
            )
        }
    }

    /** Websites added as apps: they open full screen in the launcher's own web window. */
    private fun webApps(user: UserHandle): List<AppEntry> {
        val comp = ComponentName(ctx, WebAppActivity::class.java)
        return WebApps.list(store).map { w ->
            val bmp = try { WebApps.loadIcon(ctx, w.id) } catch (e: Exception) { null }
            val icon = bmp?.let { android.graphics.drawable.BitmapDrawable(ctx.resources, it) }
            AppEntry(w.key, w.name, comp, user, null, icon, webId = w.id, webUrl = w.url)
        }
    }

    /**
     * Shortcuts pinned to this launcher: web apps added from Chrome ("Add to home screen" when a
     * site can't install as a full app) and other apps' pinned shortcuts. They act like apps here.
     */
    private fun pinnedShortcuts(user: UserHandle): List<AppEntry> {
        if (!launcherApps.hasShortcutHostPermission()) return emptyList()
        val list = try {
            launcherApps.getShortcuts(
                LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED),
                user,
            ) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val dpi = ctx.resources.displayMetrics.densityDpi
        return list.filter { it.isEnabled }.map { si ->
            val icon = try { launcherApps.getShortcutIconDrawable(si, dpi) } catch (e: Exception) { null }
            val mono = (icon as? AdaptiveIconDrawable)?.monochrome?.mutate()
            val label = (si.shortLabel ?: si.longLabel ?: "Web app").toString()
            AppEntry(
                "shortcut:${si.`package`}/${si.id}", label,
                si.activity ?: ComponentName(si.`package`, ""), user, mono, icon?.mutate(),
                shortcutId = si.id, shortcutPkg = si.`package`,
            )
        }
    }

    private fun publish(list: List<AppEntry>) {
        apps = list
        byKey.clear()
        list.forEach { byKey[it.key] = it }
        markBadges()
    }

    /** Puts each app's dot on or off as [Dots] has it. */
    fun markBadges() {
        val on = store.notifDots
        for (a in apps) a.badge = on && Dots.has(a)
    }

    /** What an app offers when you hold it ("New message", "Scan"): its own shortcuts, the first [max]. */
    fun shortcuts(app: AppEntry, max: Int): List<android.content.pm.ShortcutInfo> {
        if (app.isWeb || app.isShortcut || !launcherApps.hasShortcutHostPermission()) return emptyList()
        return try {
            val q = LauncherApps.ShortcutQuery().setPackage(app.component.packageName).setActivity(app.component)
                .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST)
            launcherApps.getShortcuts(q, app.user).orEmpty().filter { it.isEnabled && !(it.shortLabel ?: it.longLabel).isNullOrBlank() }
                .sortedWith(compareBy({ !it.isDeclaredInManifest }, { it.rank })).take(max)
        } catch (e: Exception) { emptyList() }
    }

    fun openShortcut(s: android.content.pm.ShortcutInfo): Boolean = try {
        launcherApps.startShortcut(s, null, null)
        true
    } catch (e: Exception) { false }

    /** An app you installed yourself (one that came with the phone can't be uninstalled). */
    fun removable(app: AppEntry): Boolean = !app.isWeb && !app.isShortcut && try {
        launcherApps.getApplicationInfo(app.component.packageName, 0, app.user).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0
    } catch (e: Exception) { false }

    /** Loads the app list right away (first start only). */
    fun reload() = publish(load())

    /**
     * Reloads in the background (after an install or update) and hands the new list over on the
     * main thread. Logos already made for apps that didn't change are kept.
     */
    /** Packages changed since the last finished reload (kept if a newer reload replaces an older one). */
    private val pendingChanged = HashSet<String>()

    fun reloadAsync(changed: Set<String>, done: () -> Unit) {
        val gen = ++generation
        pendingChanged.addAll(changed)
        val changedNow = HashSet(pendingChanged)
        val old = HashMap(byKey)
        worker.execute {
            val list = load()
            for (a in list) {
                if (a.component.packageName in changedNow) continue
                val prev = old[a.key] ?: continue
                if (prev.iconSig != a.iconSig) continue // a new picture: work everything out again
                if (prev.autoGlyphTried) { a.autoGlyph = prev.autoGlyph; a.autoGlyphTried = true }
                if (prev.monoMeasured) {
                    a.monoBad = prev.monoBad; a.monoScale = prev.monoScale; a.monoDx = prev.monoDx; a.monoDy = prev.monoDy
                    a.monoMeasured = true
                }
                if (prev.lightIcon != null) a.lightIcon = prev.lightIcon
            }
            main.post {
                if (gen != generation) return@post
                pendingChanged.clear()
                publish(list)
                done()
                prewarm(emptySet())
            }
        }
    }

    /**
     * Makes every app's logo mask and light/dark check ahead of time, in the background, so the
     * first time a ring opens nothing stutters. Apps on the home screen go first.
     */
    fun prewarm(first: Set<String>) {
        val list = apps.sortedBy { if (it.key in first) 0 else 1 }
        worker.execute {
            for (a in list) {
                Glyph.prepare(a)
                if (a.key in first && !a.bgTried) resolveBackground(a)
            }
        }
    }

    /** Looks up [app]'s background color in the background, then calls [done] on the main thread. */
    fun backgroundAsync(app: AppEntry, done: () -> Unit) {
        if (app.bgTried) return
        app.bgTried = true
        Thread {
            resolveBackground(app)
            main.post(done)
        }.start()
    }

    /** Dark mode changed: every app's background may have too. */
    fun forgetBackgrounds() = apps.forEach { it.bgTried = false; it.bgColor = 0 }

    /**
     * Reads the color an app paints behind itself while it starts: its splash background, or its
     * window background if that's a plain color, from the app's own theme (in the current light/dark mode).
     */
    private fun resolveBackground(app: AppEntry) {
        app.bgTried = true
        app.bgColor = try {
            if (app.isShortcut) throw IllegalStateException("shortcut")
            val theme = ctx.packageManager.getActivityInfo(app.component, 0).themeResource
            val pc = ctx.createPackageContext(app.component.packageName, 0)
            if (theme != 0) pc.setTheme(theme)
            val a = pc.theme.obtainStyledAttributes(intArrayOf(
                android.R.attr.windowSplashScreenBackground,
                android.R.attr.windowBackground,
                android.R.attr.colorBackground,
            ))
            var c = 0
            try {
                if (a.hasValue(0)) c = a.getColor(0, 0)
                if (android.graphics.Color.alpha(c) < 200) {
                    val dr = try { a.getDrawable(1) } catch (e: Exception) { null }
                    if (dr is android.graphics.drawable.ColorDrawable) c = dr.color
                }
                if (android.graphics.Color.alpha(c) < 200 && a.hasValue(2)) c = a.getColor(2, 0)
            } finally {
                a.recycle()
            }
            if (android.graphics.Color.alpha(c) >= 200) c or 0xFF000000.toInt() else 0
        } catch (e: Exception) {
            0
        }
    }

    fun get(key: String?): AppEntry? = if (key == null) null else byKey[key]

    /**
     * Opens [app]. With [noSystemAnimation] the app appears in one cut (our own animation has
     * already covered the screen), instead of Android's sideways slide. If Android refuses the
     * options for any reason, it tries again plainly, so an app always opens.
     */
    fun launch(app: AppEntry, bounds: Rect?, opts: Bundle?, noSystemAnimation: Boolean = false) {
        if (app.isWeb) {
            try {
                ctx.startActivity(WebApps.launchIntent(ctx, WebApp(app.webId, app.label, app.webUrl!!)))
            } catch (e: Exception) {
                Toast.makeText(ctx, "Couldn't open ${app.label}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (app.isShortcut) {
            try {
                launcherApps.startShortcut(app.shortcutPkg!!, app.shortcutId!!, bounds, opts, app.user)
            } catch (e: Exception) {
                Toast.makeText(ctx, "Couldn't open ${app.label}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (noSystemAnimation && app.user == Process.myUserHandle()) {
            val i = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                .setComponent(app.component)
                .addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                        android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            i.sourceBounds = bounds
            try {
                ctx.startActivity(i)
                return
            } catch (e: Exception) { }
        }
        try {
            launcherApps.startMainActivity(app.component, app.user, bounds, opts)
            return
        } catch (e: Exception) { }
        try {
            launcherApps.startMainActivity(app.component, app.user, bounds, null)
        } catch (e: Exception) {
            Toast.makeText(ctx, "Couldn't open ${app.label}", Toast.LENGTH_SHORT).show()
        }
    }
}

/** Draws an app as a single-color glyph: its themed icon, or its first letter in Fraunces. */
object Glyph {
    /** 0 themed (one-color icon, or a retro duotone of the real icon), 1 duotone for all, 2 full color. */
    var style = 0
    var tintRing = false
    var overrides: Map<String, Int> = emptyMap()
    val fullColor get() = style == 2
    val styleNames = arrayOf("Themed", "Retro duotone", "Full color", "Letters")

    /** Set only while drawing a preview of one particular style (the icon menu). */
    private var forced = -1

    private fun styleFor(app: AppEntry) = if (forced >= 0) forced else overrides[app.key] ?: style

    /** Draws the app as it would look in [s], whatever it's set to now (for the icon menu's previews). */
    fun drawInsideAs(c: Canvas, app: AppEntry, s: Int, cx: Float, cy: Float, discR: Float, alpha: Float, accent: Int, sel: Float) {
        forced = s.coerceIn(0, 3)
        try {
            drawInside(c, app, cx, cy, discR, alpha, accent, sel)
        } finally {
            forced = -1
        }
    }
    private fun tone(accent: Int, sel: Float): Int {
        val base = if (tintRing) Retro.blend(Retro.INK, accent, 0.55f) else Retro.INK
        return Retro.blend(base, accent, sel.coerceIn(0f, 1f))
    }

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val maskDst = android.graphics.RectF()

    /** The logo of [app] as a one-color shape (made once, then cached). */
    fun autoGlyph(app: AppEntry): android.graphics.Bitmap? {
        if (!app.autoGlyphTried) {
            app.autoGlyph = try { makeGlyph(app.icon) } catch (e: Exception) { null }
            app.autoGlyphTried = true
        }
        return app.autoGlyph
    }

    /** The app's themed icon if it's usable (measured the first time it's asked for). */
    fun mono(app: AppEntry): Drawable? {
        val m = app.mono ?: return null
        if (!app.monoMeasured) measureMono(app, m, shared = true)
        return if (app.monoBad) null else m
    }

    /**
     * Renders the themed icon once to see its real size. Logos are scaled up toward a common size
     * (by area, so thin wordmarks grow too, but never wider than the disc allows), and one that's
     * just a filled square or blob is set aside in favor of a shape made from the real icon.
     */
    private fun measureMono(app: AppEntry, mono: Drawable, shared: Boolean) {
        try {
            val d = if (shared) mono else copyOf(mono)
            if (!shared && d === mono) return // can't copy it safely off the main thread; measured on first draw
            val n = 96
            val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
            val oldBounds = android.graphics.Rect(d.bounds)
            val oldFilter = d.colorFilter
            d.setBounds(0, 0, n, n)
            d.colorFilter = null
            d.draw(Canvas(b))
            d.colorFilter = oldFilter
            if (shared) d.bounds = oldBounds
            val px = IntArray(n * n)
            b.getPixels(px, 0, n, 0, 0, n, n)
            b.recycle()
            var minX = n; var minY = n; var maxX = -1; var maxY = -1
            var solid = 0
            for (y in 0 until n) for (x in 0 until n) if ((px[y * n + x] ushr 24) > 100) {
                solid++
                if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            if (maxX < 0) {
                app.monoBad = true
            } else {
                val w = (maxX - minX + 1).toFloat()
                val h = (maxY - minY + 1).toFloat()
                val big = maxOf(w, h) / n
                val fill = solid / (w * h)
                // Only a block that fills nearly the whole icon (Authenticator's) is a placeholder; big solid
                // logos (Flow's flag, a gift box) are real and stay.
                app.monoBad = fill > 0.8f && big > 0.78f
                val size = kotlin.math.sqrt(w * h) / n
                var k = minOf(MONO_TARGET / size, MONO_WIDEST / big).coerceIn(1f, 3.2f)
                if (k < 1.12f) k = 1f // close enough: leave well-made icons exactly as designed
                app.monoScale = k
                app.monoDx = if (k > 1f) ((minX + maxX + 1) / 2f - n / 2f) / n else 0f
                app.monoDy = if (k > 1f) ((minY + maxY + 1) / 2f - n / 2f) / n else 0f
            }
            app.monoMeasured = true
        } catch (e: Exception) {
            app.monoMeasured = true
        }
    }

    /** Typical themed logo size (square-root of its area, as a share of the icon canvas), and the widest allowed. */
    private const val MONO_TARGET = 0.44f
    private const val MONO_WIDEST = 0.9f

    /** Background work: everything the icon styles need, made before it's first drawn. */
    fun prepare(app: AppEntry) {
        try {
            app.mono?.let { if (!app.monoMeasured) measureMono(app, it, shared = false) }
            if (!app.autoGlyphTried && (app.mono == null || (app.monoMeasured && app.monoBad))) {
                app.autoGlyph = makeGlyph(app.icon)
                app.autoGlyphTried = true
            }
            if (app.lightIcon == null) app.icon?.let { app.lightIcon = measureLight(it) }
        } catch (e: Exception) { }
    }

    /** A private copy of a drawable, so a background thread never fights the screen over its bounds. */
    private fun copyOf(d: Drawable): Drawable = d.constantState?.newDrawable()?.mutate() ?: d

    /** Draws a mask centered at (cx, cy), scaled so every logo comes out the same size. */
    fun drawMask(c: Canvas, mask: android.graphics.Bitmap, cx: Float, cy: Float, discR: Float, color: Int) {
        val target = discR * 1.02f
        val s = target / maxOf(mask.width, mask.height)
        val w = mask.width * s
        val h = mask.height * s
        maskDst.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        maskPaint.color = color
        c.drawBitmap(mask, null, maskDst, maskPaint)
    }

    private fun makeGlyph(icon: Drawable?): android.graphics.Bitmap? {
        if (icon == null) return null
        val n = 144
        val alpha = IntArray(n * n)
        var done = false
        // 1) Adaptive icons: the foreground layer is usually just the logo on transparency.
        if (icon is AdaptiveIconDrawable) {
            val fg = icon.foreground?.constantState?.newDrawable()?.mutate()
            if (fg != null) {
                val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
                fg.setBounds(-n / 4, -n / 4, n + n / 4, n + n / 4)
                fg.draw(Canvas(b))
                val px = IntArray(n * n)
                b.getPixels(px, 0, n, 0, 0, n, n)
                var cover = 0
                for (i in px.indices) { val a = px[i] ushr 24; alpha[i] = a; if (a > 128) cover++ }
                val frac = cover / (n * n).toFloat()
                // Logo-on-transparent: use its shape. Mostly solid: it's a picture, try contrast instead.
                done = frac in 0.02f..0.45f
                // Light details on a solid foreground (e.g. a white mark on a colored square) need contrast too.
            }
        }
        // 1b) A plain picture with see-through surroundings (most web app icons): its shape is the logo.
        if (!done && icon !is AdaptiveIconDrawable) {
            val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
            val ic = copyOf(icon)
            ic.setBounds(0, 0, n, n)
            ic.colorFilter = null
            ic.alpha = 255
            ic.draw(Canvas(b))
            val px = IntArray(n * n)
            b.getPixels(px, 0, n, 0, 0, n, n)
            var edgeClear = 0
            for (k in 0 until 48) {
                val t = k * Math.PI * 2 / 48
                val x = (n / 2 + Math.cos(t) * n * 0.47).toInt().coerceIn(0, n - 1)
                val y = (n / 2 + Math.sin(t) * n * 0.47).toInt().coerceIn(0, n - 1)
                if ((px[y * n + x] ushr 24) < 40) edgeClear++
            }
            if (edgeClear >= 30) {
                var cover = 0
                for (i in px.indices) { val a = px[i] ushr 24; alpha[i] = a; if (a > 128) cover++ }
                done = cover / (n * n).toFloat() in 0.02f..0.7f
                if (!done) java.util.Arrays.fill(alpha, 0)
            }
        }
        // 2) Otherwise: whatever stands out from the icon's background color becomes the logo.
        if (!done) {
            val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
            val cv = Canvas(b)
            val ic = copyOf(icon)
            ic.setBounds(0, 0, n, n)
            ic.colorFilter = null
            ic.alpha = 255
            ic.draw(cv)
            val px = IntArray(n * n)
            b.getPixels(px, 0, n, 0, 0, n, n)
            // Background = median color on a ring just inside the edge.
            val rs = IntArray(48); val gs = IntArray(48); val bs = IntArray(48)
            for (k in 0 until 48) {
                val t = k * Math.PI * 2 / 48
                val x = (n / 2 + Math.cos(t) * n * 0.41).toInt().coerceIn(0, n - 1)
                val y = (n / 2 + Math.sin(t) * n * 0.41).toInt().coerceIn(0, n - 1)
                val p = px[y * n + x]
                rs[k] = (p shr 16) and 255; gs[k] = (p shr 8) and 255; bs[k] = p and 255
            }
            rs.sort(); gs.sort(); bs.sort()
            val br = rs[24]; val bg = gs[24]; val bb = bs[24]
            val rr = n * 0.45f
            for (y in 0 until n) for (x in 0 until n) {
                val i = y * n + x
                val p = px[i]
                val dx = x - n / 2f; val dy = y - n / 2f
                if ((p ushr 24) < 160 || dx * dx + dy * dy > rr * rr) { alpha[i] = 0; continue }
                val dist = Math.abs(((p shr 16) and 255) - br) + Math.abs(((p shr 8) and 255) - bg) + Math.abs((p and 255) - bb)
                alpha[i] = ((dist - 60) * 2.2f).toInt().coerceIn(0, 255)
            }
        }
        // Trim to the logo's own bounds so every logo can be drawn at the same size.
        var minX = n; var minY = n; var maxX = -1; var maxY = -1
        for (y in 0 until n) for (x in 0 until n) if (alpha[y * n + x] > 60) {
            if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        if (maxX < 0) return null
        val w = maxX - minX + 1
        val h = maxY - minY + 1
        if (w < 6 || h < 6) return null
        var solid = 0
        for (y in minY..maxY) for (x in minX..maxX) if (alpha[y * n + x] > 128) solid++
        if (solid > 0.85f * w * h && maxOf(w, h) > n * 0.9f) return null // a filled block, not a logo
        val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val op = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) op[y * w + x] = (alpha[(y + minY) * n + (x + minX)] shl 24) or 0xFFFFFF
        out.setPixels(op, 0, w, 0, 0, w, h)
        return out.extractAlpha()
    }

    /** Just the first letter, in the display font. */
    fun drawLetter(c: Canvas, app: AppEntry, cx: Float, cy: Float, size: Float, color: Int) {
        letterPaint.typeface = Fonts.display
        letterPaint.textSize = size * 0.95f
        letterPaint.color = color
        val fm = letterPaint.fontMetrics
        c.drawText(app.letter, cx, cy - (fm.ascent + fm.descent) / 2f, letterPaint)
    }
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG)

    private val clip = android.graphics.Path()

    /** Draws [icon] into a circle of radius [r], clipped round (fixes square/squircle legacy icons). */
    /**
     * Icons are always laid out at one fixed size and moved/scaled with the canvas instead: changing
     * a drawable's bounds every frame (bubbles rising, the revolver turning) makes Android
     * re-render adaptive and vector icons from scratch each time.
     */
    private const val ICON_PX = 192

    private fun drawFixed(c: Canvas, d: Drawable, cx: Float, cy: Float, half: Float) {
        if (d.bounds.width() != ICON_PX || d.bounds.left != 0 || d.bounds.top != 0) d.setBounds(0, 0, ICON_PX, ICON_PX)
        c.save()
        c.translate(cx - half, cy - half)
        val s = 2f * half / ICON_PX
        c.scale(s, s)
        d.draw(c)
        c.restore()
    }

    private fun drawIconRound(c: Canvas, icon: Drawable, cx: Float, cy: Float, r: Float, alpha: Float, filter: android.graphics.ColorFilter?) {
        val legacy = icon !is AdaptiveIconDrawable
        val k = if (legacy) r * 1.16f else r
        c.save()
        clip.reset()
        clip.addCircle(cx, cy, r, android.graphics.Path.Direction.CW)
        c.clipPath(clip)
        icon.alpha = (255 * alpha.coerceIn(0f, 1f)).toInt()
        icon.colorFilter = filter
        drawFixed(c, icon, cx, cy, k)
        icon.colorFilter = null
        c.restore()
    }

    // Color filters made once per color pair, not every frame.
    private val tintFilters = HashMap<Int, PorterDuffColorFilter>()
    private val duoFilters = HashMap<Long, android.graphics.ColorFilter>()

    /**
     * Draws just the app's picture, sized to sit inside a disc of [discR]:
     * themed one-color glyph, a duotone of the real icon, or the full-color icon — all the same size.
     */
    fun drawInside(c: Canvas, app: AppEntry, cx: Float, cy: Float, discR: Float, alpha: Float, accent: Int, sel: Float) {
        val icon = app.icon
        val r = discR * 0.74f
        val s = styleFor(app)
        val light = tone(accent, sel)
        when {
            s == 3 -> drawLetter(c, app, cx, cy, discR * 0.95f, Retro.withAlpha(light, alpha))
            s == 2 && icon != null -> drawIconRound(c, icon, cx, cy, r, alpha, null)
            s == 0 && mono(app) == null && autoGlyph(app) != null ->
                drawMask(c, autoGlyph(app)!!, cx, cy, discR, Retro.withAlpha(light, alpha))
            icon != null && (s == 1 || mono(app) == null) ->
                drawIconRound(c, icon, cx, cy, r, alpha, duotoneFilter(app, icon, Retro.CHIP, light))
            else -> draw(c, app, cx, cy, discR * 0.95f, Retro.withAlpha(light, alpha))
        }
    }

    /** Draws an app filling a circle of [radius], in the chosen icon style. */
    fun drawStyled(c: Canvas, app: AppEntry, cx: Float, cy: Float, radius: Float, alpha: Float, accent: Int, sel: Float) {
        val icon = app.icon
        val s = styleFor(app)
        when {
            s == 2 && icon != null -> drawIconRound(c, icon, cx, cy, radius, alpha, null)
            s == 0 && mono(app) == null && autoGlyph(app) != null -> {
                chip.color = Retro.withAlpha(Retro.blend(Retro.CHIP, accent, sel), alpha)
                c.drawCircle(cx, cy, radius, chip)
                drawMask(c, autoGlyph(app)!!, cx, cy, radius * 0.92f, Retro.withAlpha(tone(accent, sel), alpha))
            }
            s != 3 && icon != null && (s == 1 || mono(app) == null) -> {
                drawDuotone(c, app, icon, cx, cy, radius, alpha, Retro.CHIP, tone(accent, sel))
            }
            s == 3 -> {
                chip.color = Retro.withAlpha(Retro.blend(Retro.CHIP, accent, sel), alpha)
                c.drawCircle(cx, cy, radius, chip)
                drawLetter(c, app, cx, cy, radius * 0.9f, Retro.withAlpha(tone(accent, 0f), alpha))
            }
            else -> {
                chip.color = Retro.withAlpha(Retro.blend(Retro.CHIP, accent, sel), alpha)
                c.drawCircle(cx, cy, radius, chip)
                draw(c, app, cx, cy, radius * 0.9f, Retro.withAlpha(Retro.blend(Retro.INK, Retro.BG, sel), alpha))
            }
        }
    }

    /** The app's real icon remapped to two retro tones (dark chip + cream), so any icon fits the theme. */
    private fun drawDuotone(c: Canvas, app: AppEntry, icon: Drawable, cx: Float, cy: Float, radius: Float, alpha: Float, dark: Int, light: Int) {
        drawIconRound(c, icon, cx, cy, radius, alpha, duotoneFilter(app, icon, dark, light))
    }

    private fun duotoneFilter(app: AppEntry, icon: Drawable, dark: Int, light: Int): android.graphics.ColorFilter {
        val invert = app.lightIcon ?: measureLight(icon).also { app.lightIcon = it }
        val lo = if (invert) light else dark
        val hi = if (invert) dark else light
        val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
        duoFilters[key]?.let { return it }
        if (duoFilters.size > 64) duoFilters.clear()
        return makeDuotone(lo, hi).also { duoFilters[key] = it }
    }

    private fun makeDuotone(lo: Int, hi: Int): android.graphics.ColorFilter {
        fun ch(v: Int, shift: Int) = ((v shr shift) and 255).toFloat()
        val m = android.graphics.ColorMatrix()
        val rows = FloatArray(20)
        for ((row, shift) in listOf(0 to 16, 1 to 8, 2 to 0)) {
            val k = (ch(hi, shift) - ch(lo, shift)) / 255f
            rows[row * 5 + 0] = 0.299f * k
            rows[row * 5 + 1] = 0.587f * k
            rows[row * 5 + 2] = 0.114f * k
            rows[row * 5 + 4] = ch(lo, shift)
        }
        rows[18] = 1f
        m.set(rows)
        return android.graphics.ColorMatrixColorFilter(m)
    }

    private fun measureLight(icon: Drawable): Boolean = try {
        val n = 24
        val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = Canvas(b)
        val ic = copyOf(icon)
        ic.setBounds(0, 0, n, n)
        ic.colorFilter = null
        ic.alpha = 255
        ic.draw(cv)
        val px = IntArray(n * n)
        b.getPixels(px, 0, n, 0, 0, n, n)
        var sum = 0.0
        var cnt = 0
        for (p in px) {
            if ((p ushr 24) < 128) continue
            sum += 0.299 * ((p shr 16) and 255) + 0.587 * ((p shr 8) and 255) + 0.114 * (p and 255)
            cnt++
        }
        cnt > 0 && sum / cnt > 150.0
    } catch (e: Exception) {
        false
    }

    /** Draws the app's full-color icon filling a circle of [radius]. Returns false if there is none (or the toggle is off). */
    fun drawFull(c: Canvas, app: AppEntry, cx: Float, cy: Float, radius: Float, alpha: Float): Boolean {
        val icon = app.icon
        if (style != 2 || icon == null) return false
        drawIconRound(c, icon, cx, cy, radius, alpha, null)
        return true
    }

    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val letterFm = Paint.FontMetrics()

    fun draw(c: Canvas, app: AppEntry, cx: Float, cy: Float, size: Float, color: Int) {
        val mono = mono(app)
        if (mono != null) {
            // Monochrome layers are drawn on a 108-unit canvas with the glyph in the middle ~60%.
            val half = size * 0.85f
            if (tintFilters.size > 64) tintFilters.clear()
            mono.colorFilter = tintFilters.getOrPut(color) { PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN) }
            val k = app.monoScale
            if (k > 1f) {
                // A small logo: center it and bring it up to the common size.
                c.save()
                c.scale(k, k, cx, cy)
                c.translate(-app.monoDx * 2f * half, -app.monoDy * 2f * half)
                drawFixed(c, mono, cx, cy, half)
                c.restore()
            } else {
                drawFixed(c, mono, cx, cy, half)
            }
        } else {
            letterPaint.typeface = Fonts.display
            letterPaint.textSize = size * 0.95f
            letterPaint.color = color
            letterPaint.getFontMetrics(letterFm)
            c.drawText(app.letter, cx, cy - (letterFm.ascent + letterFm.descent) / 2f, letterPaint)
        }
    }
}

package tv.latentdiffusion.launcher

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * First launch: name your rings. After that, Settings: a hub of glass tiles with a search bar on
 * top; each tile slides in its own page of switches, pills and sliders that change things as you
 * touch them. Searching finds any setting and jumps straight to it, lit up.
 */
@SuppressLint("ViewConstructor")
class SetupView(ctx: Context, private val store: Store, private val actions: Actions) : FrameLayout(ctx) {

    interface Actions {
        fun onDone()
        fun settingsChanged()
        fun checkUpdates(report: (String) -> Unit)
        fun confirmUpdate(f: Updater.Found, report: (String) -> Unit)
        fun showTour()
        fun showNotes(build: Long, notes: List<String>)
        fun whatsNew(report: (String) -> Unit)
        fun matchWallpaper(report: (String) -> Unit)
        fun moveDot()
        fun openHidden()
        fun pickPhoto()
        /** Photos that take turns as the backdrop (up to 20), oldest first. */
        fun albumFiles(): List<java.io.File>
        fun addAlbumPhotos()
        fun removeAlbumPhoto(name: String)
        fun useAlbumPhoto(name: String)
        fun placeAlbumPhotos()
        fun photoSets(): List<Store.PhotoSet>
        fun switchPhotoSet(id: String)
        fun newPhotoSet()
        fun renamePhotoSet(id: String, name: String)
        fun deletePhotoSet(id: String)
        fun profiles(): List<Profiles.Profile>
        fun switchProfile(id: String)
        fun newProfile()
        fun renameProfile(id: String, name: String)
        fun timeProfile(id: String, from: Int)
        fun deleteProfile(id: String)
        /** Shows this morning's develop now (Settings closes first). */
        fun previewDevelop()
        fun fillRings(report: (String) -> Unit)
        fun requestWeather(report: (String) -> Unit)
        fun pickWeatherApp()
        fun dotsChanged()
        fun requestMusic(report: (String) -> Unit)
        fun requestLock(report: (String) -> Unit)
        fun appFontChanged()
        fun appLabel(key: String?): String?
        fun setupGlucose(report: (String) -> Unit)
        fun glucoseOn(): Boolean
        fun glucoseState(): String
        fun lockReady(): Boolean
        fun musicReady(): Boolean
        fun weatherReady(): Boolean
        fun ringColorsChanged()
        fun liveWallpaperOn(): Boolean
        fun webAppCount(): Int
        fun manageWebApps()
        fun setupLiveWallpaper(report: (String) -> Unit)
        /** The color a ring gets when you haven't picked one (retro, or from the photo). */
        fun autoRingColor(ring: Int): Int
        fun photoColorsReady(): Boolean
        fun exportBackup(report: (String) -> Unit)
        fun importBackup(report: (String) -> Unit)
        /** A wallpaper look setting changed; [regrade] when the photo itself needs reworking (color, blur). */
        fun lookChanged(regrade: Boolean)
        fun clockBehindChanged()
        /** Opens the live look editor over the home screen (Settings steps aside). */
        fun openLookEditor()
        /** Arrange the home screen's widgets, live (Settings steps aside). */
        fun openWidgetEditor()
        /** Rough shapes of ready-made layout [i], for its picture. */
        fun layoutShapes(i: Int): List<HomePieces.Shape>
        /** Put ready-made layout [i] on the home screen. */
        fun useLayout(i: Int)
        fun photoIsTall(): Boolean?
    }

    /** The backdrop photo and its blur, when there is one: Settings sits on the same frosted glass. */
    var glassSource: (() -> Pair<android.graphics.Bitmap, android.graphics.Bitmap>?)? = null

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val refreshers = ArrayList<() -> Unit>()
    private val cards = ArrayList<View>()
    private val tileViews = ArrayList<View>()
    private val tileIcons = ArrayList<Int>()
    private var topInset = dp(32)
    private var bottomInset = dp(24)
    private var onGlass = false

    // ---------------------------------------------------------------- first launch

    private val welcome = ScrollView(ctx)
    private val welcomeCol = LinearLayout(ctx)
    private val welcomeFields = Array(Store.MAX_RINGS) { EditText(ctx) }
    private val welcomeRows = ArrayList<View>()
    private val start = TextView(ctx)
    private val stripeViews = ArrayList<View>()

    // ---------------------------------------------------------------- the hub

    /** Low by your thumb, on every page: back (on a page), search, and Done. */
    private val dock = LinearLayout(ctx)
    private val dockBack = TextView(ctx)
    private val hub = ScrollView(ctx)
    private val hubCol = LinearLayout(ctx)
    private val search = EditText(ctx)
    private val results = LinearLayout(ctx)
    private val tiles = LinearLayout(ctx)
    private val hubStatus = TextView(ctx)
    // The updates card on the front page of Settings.
    private val hubTitle = TextView(ctx)
    private val upd = LinearLayout(ctx)
    private val updTitle = TextView(ctx)
    private val updSub = TextView(ctx)
    private val updAction = TextView(ctx)
    private val updReport: (String) -> Unit = { msg -> refreshUpdateCard(); updSub.text = msg }

    // ---------------------------------------------------------------- pages

    private inner class Page(val index: Int, val title: String, val blurb: String) {
        val scroll = ScrollView(context)
        val col = LinearLayout(context)
        val status = TextView(context)
        /** A short "what's in here" note, shown until it's been read once. */
        var intro: View? = null
    }

    private class Item(val page: Int, val title: String, val hay: String, val view: View)

    private val pages = ArrayList<Page>()
    private val items = ArrayList<Item>()
    private var current: Page? = null
    private var building: Page? = null
    private var card: LinearLayout? = null

    private val ringFields = Array(Store.MAX_RINGS) { EditText(ctx) }
    private val ringFieldRows = ArrayList<View>()
    private val swatchRows = ArrayList<View>()
    private val nameDots = ArrayList<GradientDrawable>()

    init {
        visibility = GONE
        setBackgroundColor(Retro.BG)
        buildWelcome()
        buildHub()
        buildPages()
        addView(welcome, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(hub, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        for (p in pages) {
            p.scroll.visibility = GONE
            addView(p.scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        buildDock()
        addView(dock, LayoutParams(LayoutParams.MATCH_PARENT, dp(DOCK), Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, insets ->
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            topInset = max(bars.top, insets.getInsets(WindowInsets.Type.displayCutout()).top)
            bottomInset = max(ime, bars.bottom)
            pad()
            insets
        }
    }

    private fun pad() {
        welcomeCol.setPadding(dp(32), topInset + dp(64), dp(32), bottomInset + dp(32))
        val under = bottomInset + dp(12 + DOCK + 20)
        hubCol.setPadding(dp(22), topInset + dp(40), dp(22), under)
        for (p in pages) p.col.setPadding(dp(22), topInset + dp(30), dp(22), under)
        (dock.layoutParams as? LayoutParams)?.let {
            it.setMargins(dp(14), 0, dp(14), bottomInset + dp(12))
            dock.requestLayout()
        }
    }

    /** How much of the bottom of the screen the dock takes (the pill sits above it). */
    fun coverBottom(): Int = if (isShowing && dock.visibility == VISIBLE) bottomInset + dp(12 + DOCK) else 0

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun tick() {
        if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun stripe(): View {
        val s = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        Retro.STRIPE.forEach { c ->
            val v = View(context).apply { setBackgroundColor(c) }
            stripeViews.add(v)
            s.addView(v, LinearLayout.LayoutParams(dp(30), dp(7)))
        }
        return s
    }

    private fun nameField(f: EditText, i: Int) {
        f.typeface = Fonts.display
        f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        f.setTextColor(Retro.INK)
        f.setHintTextColor(Retro.FAINT)
        f.hint = Retro.DEFAULT_NAMES[i]
        f.isSingleLine = true
        f.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        f.imeOptions = EditorInfo.IME_ACTION_NEXT
        f.background = null
        f.setPadding(0, dp(6), 0, dp(6))
    }

    private fun nameRow(f: EditText, i: Int): View {
        val group = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dotBg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Retro.RING[i]) }
        nameDots.add(dotBg)
        row.addView(View(context).apply { background = dotBg }, LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(14) })
        nameField(f, i)
        row.addView(f, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        group.addView(row)
        group.addView(View(context).apply { setBackgroundColor(Retro.withAlpha(Retro.INK, 0.14f)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { marginStart = dp(27) })
        return group
    }

    private fun buildWelcome() {
        welcome.isFillViewport = true
        welcome.isVerticalScrollBarEnabled = false
        welcomeCol.orientation = LinearLayout.VERTICAL
        welcomeCol.addView(stripe())
        welcomeCol.addView(TextView(context).apply {
            text = "Name your\nthree rings."
            typeface = Fonts.display
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            setTextColor(Retro.INK)
            setLineSpacing(0f, 0.95f)
        }, lp().apply { topMargin = dp(24) })
        welcomeCol.addView(TextView(context).apply {
            text = "Apps start empty. The first time you drag to a slot, you pick what lives there. " +
                "Hold on a filled slot to swap it. Hold anywhere on the home screen for the menu and Settings."
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Retro.DIM)
            setLineSpacing(0f, 1.25f)
        }, lp().apply { topMargin = dp(16) })
        for (i in 0 until Store.MAX_RINGS) {
            val r = nameRow(welcomeFields[i], i)
            welcomeRows.add(r)
            welcomeCol.addView(r, lp().apply { topMargin = dp(if (i == 0) 28 else 10) })
        }
        welcomeCol.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(32) })
        start.text = "Start  →"
        start.typeface = Fonts.bodyMedium
        start.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        start.setPadding(dp(28), dp(16), dp(28), dp(16))
        Lens.main(start)
        start.setOnClickListener { finish() }
        welcomeCol.addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        welcome.addView(welcomeCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    // ================================================================ hub


    private fun buildHub() {
        hub.isVerticalScrollBarEnabled = false
        hub.isFillViewport = true
        hubCol.orientation = LinearLayout.VERTICAL
        hubCol.addView(stripe(), lp().apply { leftMargin = dp(6) })
        hubTitle.text = "Settings"
        hubTitle.typeface = Fonts.display
        hubTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
        hubTitle.setTextColor(Retro.INK)
        hubCol.addView(hubTitle, lp().apply { topMargin = dp(14); leftMargin = dp(4) })

        // Updates, right on the front page: one tap checks, and a waiting build says so here.
        upd.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12))
        }
        cards.add(upd)
        val updTexts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        updTitle.typeface = Fonts.bodyMedium
        updTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        updTitle.setTextColor(Retro.INK)
        updSub.typeface = Fonts.body
        updSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        updSub.setTextColor(Retro.DIM)
        updSub.setPadding(0, dp(2), 0, 0)
        updTexts.addView(updTitle)
        updTexts.addView(updSub)
        upd.addView(updTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        updAction.typeface = Fonts.bodyMedium
        updAction.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        updAction.setTextColor(Retro.RING[1])
        updAction.setPadding(dp(10), dp(8), dp(4), dp(8))
        upd.addView(updAction)
        upd.setOnClickListener {
            tick()
            val f = Updater.found
            if (f != null && f.build > Updater.build(context)) actions.confirmUpdate(f, updReport) else actions.checkUpdates(updReport)
        }
        hubCol.addView(upd, lp().apply { topMargin = dp(18) })
        refreshUpdateCard()

        results.orientation = LinearLayout.VERTICAL
        results.visibility = GONE
        hubCol.addView(results, lp().apply { topMargin = dp(12) })

        // Tiles, two by two.
        tiles.orientation = LinearLayout.VERTICAL
        var row: LinearLayout? = null
        tileInfo.forEachIndexed { i, (name, blurb, icon) ->
            if (i % 2 == 0) {
                val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                row = r
                tiles.addView(r, lp().apply { topMargin = dp(10) })
            }
            // An odd one out at the end gets the full width (in a half-empty row it collapsed to nothing).
            val alone = i == tileInfo.size - 1 && i % 2 == 0
            val words = if (i == 6 && VaultUpdates.installedBuild(context) != null) "Pane and Vault updates, save or restore your layout" else blurb
            row!!.addView(tile(name, words, icon) { openPage(i, null) },
                LinearLayout.LayoutParams(0, if (alone) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i % 2 == 0 && !alone) rightMargin = dp(10)
                })
        }
        hubCol.addView(tiles, lp().apply { topMargin = dp(6) })

        hubStatus.typeface = Fonts.body
        hubStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        hubStatus.setTextColor(Retro.DIM)
        hubStatus.setPadding(dp(6), dp(22), dp(6), 0)
        hubCol.addView(hubStatus, lp())
        hub.addView(hubCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun buildDock() {
        dock.orientation = LinearLayout.HORIZONTAL
        dock.gravity = Gravity.CENTER_VERTICAL
        dock.isClickable = true
        dock.setPadding(dp(8), dp(8), dp(8), dp(8))

        dockBack.text = "‹"
        dockBack.gravity = Gravity.CENTER
        dockBack.typeface = Fonts.bodyMedium
        dockBack.includeFontPadding = false
        dockBack.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        dockBack.setPadding(0, 0, dp(2), dp(4))
        dockBack.contentDescription = "Back"
        Lens.plain(dockBack)
        dockBack.visibility = GONE
        dockBack.setOnClickListener { tick(); closePage() }
        dock.addView(dockBack, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(8) })

        val bar = LinearLayout(context)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(16), 0, dp(6), 0)
        bar.background = Glass(24f * d, d, Glass.Depth.WELL)
        bar.addView(SearchGlyph(context), LinearLayout.LayoutParams(dp(18), dp(18)))
        search.hint = "Search settings"
        search.typeface = Fonts.body
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        search.setTextColor(Retro.INK)
        search.setHintTextColor(Retro.FAINT)
        search.background = null
        search.isSingleLine = true
        search.imeOptions = EditorInfo.IME_ACTION_SEARCH
        search.setPadding(dp(10), dp(12), dp(4), dp(12))
        bar.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val clear = TextView(context).apply {
            text = "×"
            contentDescription = "Clear"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Retro.DIM)
            setPadding(dp(10), 0, dp(10), dp(2))
            visibility = GONE
            setOnClickListener { search.setText("") }
        }
        bar.addView(clear)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) GONE else VISIBLE
                // Typed from a page: the results are on the front page, so it steps back there.
                if (!s.isNullOrEmpty() && current != null) closePage(keepTyping = true)
                showResults(s?.toString() ?: "")
            }
        })
        dock.addView(bar, LinearLayout.LayoutParams(0, dp(48), 1f))

        val done = TextView(context)
        done.text = "Done"
        done.gravity = Gravity.CENTER
        done.typeface = Fonts.bodyMedium
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        done.setPadding(dp(18), 0, dp(18), 0)
        Lens.main(done)
        done.setOnClickListener { tick(); hide() }
        dock.addView(done, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { leftMargin = dp(8) })
    }

    private fun refreshUpdateCard() {
        val now = Updater.build(context)
        val f = Updater.found?.takeIf { it.build > now }
        updTitle.text = if (f != null) "Build ${f.build} is ready" else "Updates"
        updSub.text = if (f != null) "You're on build $now · tap to update" else "Pane build $now · tap to check for a newer one"
        updAction.text = if (f != null) "Update" else "Check"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun tile(name: String, blurb: String, icon: Int, onTap: () -> Unit): View {
        val t = LinearLayout(context)
        t.orientation = LinearLayout.VERTICAL
        t.setPadding(dp(16), dp(16), dp(14), dp(16))
        t.minimumHeight = dp(132)
        tileViews.add(t)
        t.addView(TileGlyph(context, icon), LinearLayout.LayoutParams(dp(30), dp(30)))
        t.addView(TextView(context).apply {
            text = name
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Retro.INK)
        }, lp().apply { topMargin = dp(14) })
        t.addView(TextView(context).apply {
            text = blurb
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Retro.DIM)
            maxLines = 3
        }, lp().apply { topMargin = dp(3) })
        t.isClickable = true
        tileIcons.add(icon)
        Press.attach(t, 0.96f)
        t.setOnClickListener { tick(); onTap() }
        return t
    }

    private fun showResults(q: String) {
        val query = q.trim().lowercase()
        results.removeAllViews()
        if (query.isEmpty()) {
            results.visibility = GONE
            tiles.visibility = VISIBLE
            hubTitle.visibility = VISIBLE
            upd.visibility = VISIBLE
            hubStatus.visibility = VISIBLE
            hubCol.gravity = Gravity.TOP
            return
        }
        // While you search, what's found sits right above the box, by your thumb.
        tiles.visibility = GONE
        hubTitle.visibility = GONE
        upd.visibility = GONE
        hubStatus.visibility = GONE
        hubCol.gravity = Gravity.BOTTOM
        results.visibility = VISIBLE
        hub.post { hub.fullScroll(FOCUS_DOWN) }
        val words = query.split(' ').filter { it.isNotBlank() }
        val found = items.filter { item -> words.all { item.hay.contains(it) } }.take(24)
        if (found.isEmpty()) {
            results.addView(TextView(context).apply {
                text = "Nothing matches “$q”."
                typeface = Fonts.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Retro.DIM)
                setPadding(dp(6), dp(10), 0, 0)
            })
            return
        }
        for (item in found) {
            val r = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = Glass(18f * d, d)
                setOnClickListener { tick(); openPage(item.page, item.view) }
            }
            Press.attach(r, 0.97f)
            r.addView(TextView(context).apply {
                text = item.title
                typeface = Fonts.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(Retro.INK)
            })
            r.addView(TextView(context).apply {
                text = "in ${pages[item.page].title}"
                typeface = Fonts.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Retro.DIM)
            })
            results.addView(r, lp().apply { topMargin = dp(8) })
            ease(r, 20L + results.childCount * 22L, 8f)
        }
    }

    // ================================================================ pages

    private fun page(i: Int): Page {
        val (name, blurb, _) = tileInfo[i]
        val p = Page(i, name, blurb)
        p.scroll.isVerticalScrollBarEnabled = false
        p.scroll.isFillViewport = true
        p.col.orientation = LinearLayout.VERTICAL
        p.col.addView(TextView(context).apply {
            text = name
            typeface = Fonts.display
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTextColor(Retro.INK)
        }, lp().apply { topMargin = dp(4); leftMargin = dp(4) })
        introText.getOrNull(i)?.let { words ->
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(14), dp(6))
                background = Glass(18f * d, d, Glass.Depth.FLOAT)
            }
            box.addView(TextView(context).apply {
                text = words
                typeface = Fonts.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(Retro.DIM)
                setLineSpacing(0f, 1.25f)
            })
            box.addView(TextView(context).apply {
                text = "Got it"
                typeface = Fonts.bodyMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(Retro.RING[1])
                setPadding(0, dp(8), dp(8), dp(8))
                setOnClickListener {
                    tick()
                    store.markIntroSeen(i)
                    Motion.glide(box, Motion.leave(), y = -6f * d, alpha = 0f) { box.visibility = GONE }
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            p.intro = box
            p.col.addView(box, lp().apply { topMargin = dp(14) })
        }
        p.status.typeface = Fonts.body
        p.status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        p.status.setTextColor(Retro.DIM)
        p.status.setPadding(dp(6), dp(16), dp(6), 0)
        p.scroll.addView(p.col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        pages.add(p)
        building = p
        card = null
        return p
    }

    /** Photos that take turns: a strip of them to add to, show now, or take out. */
    private fun albumRow(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(14))
        }
        box.addView(TextView(context).apply {
            text = "Photos that take turns"
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Retro.INK)
        })
        box.addView(subView().apply { text = "Up to 20. Tap one to show it now, or × to take it out." })
        val hs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        hs.addView(row)
        box.addView(hs)
        // Small copies of each, made once.
        val thumbs = HashMap<String, android.graphics.Bitmap>()
        val tw = 58
        val th = 100
        fun frame(selected: Boolean) = GradientDrawable().apply {
            cornerRadius = 12f * d
            setColor(Retro.withAlpha(Retro.INK, 0.07f))
            setStroke(dp(if (selected) 2 else 1), if (selected) Retro.RING[0] else Retro.withAlpha(Retro.INK, 0.16f))
        }
        lateinit var fill: () -> Unit
        fill = {
            row.removeAllViews()
            val files = actions.albumFiles()
            if (files.size < 20) {
                row.addView(TextView(context).apply {
                    text = "+"
                    gravity = Gravity.CENTER
                    typeface = Fonts.bodyMedium
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                    setTextColor(Retro.INK)
                    background = frame(false)
                    setOnClickListener { tick(); actions.addAlbumPhotos() }
                }, LinearLayout.LayoutParams(dp(tw), dp(th)).apply { rightMargin = dp(10) })
            }
            for (f in files) {
                val name = f.name
                val cell = FrameLayout(context)
                val img = android.widget.ImageView(context).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    background = frame(name == store.albumCurrent)
                    clipToOutline = true
                    val pad = dp(if (name == store.albumCurrent) 2 else 1)
                    setPadding(pad, pad, pad, pad)
                }
                val key = "$name|${f.lastModified()}"
                val have = thumbs[key]
                if (have != null) img.setImageBitmap(have) else Thread {
                    val bm = try {
                        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeFile(f.absolutePath, o)
                        var sample = 1
                        while (o.outHeight / (sample * 2) >= dp(th) && o.outWidth / (sample * 2) >= dp(tw)) sample *= 2
                        android.graphics.BitmapFactory.decodeFile(f.absolutePath, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                    } catch (e: Exception) { null }
                    if (bm != null) img.post { thumbs[key] = bm; img.setImageBitmap(bm) }
                }.start()
                img.setOnClickListener { tick(); actions.useAlbumPhoto(name) }
                cell.addView(img, FrameLayout.LayoutParams(dp(tw), dp(th)))
                cell.addView(TextView(context).apply {
                    text = "×"
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(Retro.INK)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Retro.withAlpha(Retro.SHEET, 0.92f))
                        setStroke(dp(1), Retro.withAlpha(Retro.INK, 0.2f))
                    }
                    setOnClickListener {
                        tick()
                        actions.removeAlbumPhoto(name)
                        fill()
                    }
                }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); rightMargin = dp(4) })
                row.addView(cell, LinearLayout.LayoutParams(dp(tw), dp(th)).apply { rightMargin = dp(10) })
            }
        }
        fill()
        refreshers.add { fill() }
        return addRow(box, "Photos that take turns", "album rotate shuffle slideshow wallpapers rotation photos twenty")
    }

    /** Sets of photos to come back to. */
    private fun setsRow(): View = namedRow("Sets", "Keep groups of photos to come back to. Tap one to switch to it.", "Name this set", "+ New set",
        "sets groups collections albums save wallpapers photos switch",
        list = { actions.photoSets().map { it.id to it.name } }, cur = { store.albumSet }, pick = { actions.switchPhotoSet(it) },
        add = { actions.newPhotoSet() }, rename = { id, n -> actions.renamePhotoSet(id, n) }, delete = { actions.deletePhotoSet(it) })

    /** Whole homes to switch between, and when the one in use comes in by itself. */
    private fun profilesRow() {
        namedRow("Profiles", "Whole homes to switch between, each with its own apps, widgets, look and photos. A new one starts as a copy of this one.",
            "Name this profile", "+ New profile", "profiles modes homes work evening switch layouts save",
            list = { actions.profiles().map { it.id to it.name } }, cur = { store.profile }, pick = { actions.switchProfile(it) },
            add = { actions.newProfile() }, rename = { id, n -> actions.renameProfile(id, n) }, delete = { actions.deleteProfile(it) })
        pillRow("This profile comes in", Profiles.TIME_NAMES, "profile schedule time automatic morning evening night",
            sub = {
                val timed = actions.profiles().count { it.from >= 0 }
                when {
                    actions.profiles().size < 2 -> "Make a second profile above first"
                    timed == 0 -> "Or switch any time from the hold menu"
                    timed == 1 -> "Give another profile a time too, so home knows when to leave it"
                    else -> "It stays until another profile's time comes, or you switch"
                }
            },
            get = { Profiles.TIMES.indexOf(actions.profiles().firstOrNull { it.id == store.profile }?.from ?: -1).coerceAtLeast(0) },
            set = { actions.timeProfile(store.profile, Profiles.TIMES[it]) })
    }

    /**
     * Named things to switch between: one pill each (the one in use lit), then a new one. Under them the name of
     * the one in use, to change by typing, and Delete (not for the first; the pill's Undo brings it back).
     */
    private fun namedRow(title: String, words: String, nameHint: String, addLabel: String, keywords: String,
                         list: () -> List<Pair<String, String>>, cur: () -> String, pick: (String) -> Unit, add: () -> Unit,
                         rename: (String, String) -> Unit, delete: (String) -> Unit): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(6))
        }
        box.addView(titleView(title))
        box.addView(subView().apply { text = words })
        val hs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        hs.addView(row)
        box.addView(hs)

        val nameLine = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val name = EditText(context).apply {
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Retro.INK)
            setHintTextColor(Retro.FAINT)
            hint = nameHint
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = null
            setPadding(0, dp(8), 0, dp(8))
        }
        nameLine.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val del = TextView(context).apply {
            text = "Delete"
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Retro.RING[1])
            setPadding(dp(14), dp(10), 0, dp(10))
        }
        nameLine.addView(del)
        box.addView(nameLine, lp().apply { topMargin = dp(8) })
        box.addView(View(context).apply { setBackgroundColor(Retro.withAlpha(Retro.INK, 0.14f)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        val chips = HashMap<String, TextView>()
        var filling = false
        var shown = ""
        fun chip(t: TextView, label: String) {
            t.text = label
            t.gravity = Gravity.CENTER
            t.typeface = Fonts.bodyMedium
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            t.setPadding(dp(18), 0, dp(18), 0)
        }
        val fill = {
            val all = list()
            val now = cur()
            // Only built again when something in it changed, so the row stays where you scrolled it.
            val key = now + "|" + all.joinToString("|") { it.first + ":" + it.second }
            if (key != shown) {
                shown = key
                filling = true
                row.removeAllViews()
                chips.clear()
                for ((id, label) in all) {
                    val t = TextView(context)
                    chip(t, label.ifBlank { "Untitled" })
                    if (id == now) Lens.main(t) else Lens.plain(t)
                    t.setOnClickListener { tick(); name.clearFocus(); pick(id) }
                    chips[id] = t
                    row.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply { rightMargin = dp(8) })
                }
                val plus = TextView(context)
                chip(plus, addLabel)
                Lens.plain(plus)
                plus.setOnClickListener { tick(); name.clearFocus(); add() }
                row.addView(plus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)))
                if (!name.hasFocus()) name.setText(all.firstOrNull { it.first == now }?.second ?: "")
                del.visibility = if (now.isEmpty()) GONE else VISIBLE
                filling = false
            }
        }
        name.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                if (filling) return
                val n = e?.toString()?.trim() ?: ""
                val id = cur()
                rename(id, n)
                chips[id]?.text = n.ifBlank { "Untitled" }
                shown = id + "|" + list().joinToString("|") { it.first + ":" + it.second }
            }
        })
        del.setOnClickListener { tick(); name.clearFocus(); delete(cur()) }
        fill()
        refreshers.add { fill() }
        return addRow(box, title, keywords)
    }

    /** Ready-made home layouts: a little picture of each to tap. */
    private fun layoutRow() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(14))
        }
        box.addView(subView().apply { text = "Tap one to use it. Change anything after, or Undo to get yours back." })
        val hs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val dm = resources.displayMetrics
        val aspect = (dm.heightPixels.toFloat() / dm.widthPixels.coerceAtLeast(1)).coerceIn(1.6f, 2.4f)
        val cw = 92
        HomePieces.PRESETS.forEachIndexed { i, (name, blurb) ->
            val pic = LayoutCard(i)
            val cell = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            cell.addView(pic, LinearLayout.LayoutParams(dp(cw), (cw * aspect * d).toInt()))
            cell.addView(TextView(context).apply {
                text = name
                typeface = Fonts.bodyMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(Retro.INK)
                setPadding(dp(2), dp(8), 0, 0)
            })
            cell.addView(TextView(context).apply {
                text = blurb
                typeface = Fonts.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Retro.DIM)
                maxLines = 3
                setPadding(dp(2), dp(1), 0, 0)
            }, LinearLayout.LayoutParams(dp(cw), ViewGroup.LayoutParams.WRAP_CONTENT))
            cell.setOnClickListener {
                if (!isShowing) return@setOnClickListener
                tick()
                Motion.squeeze(pic, 1f, from = 0.94f)
                pic.postDelayed({ actions.useLayout(i) }, 160L)
            }
            row.addView(cell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(14)
            })
            refreshers.add { pic.reset() }
        }
        hs.addView(row)
        box.addView(hs)
        addRow(box, "Ready-made layouts", "layout preset template design arrangement morning centered glass stack sideways quiet")
    }

    /** A small picture of a ready-made layout: the screen, its pieces as shapes, and the dot. */
    private inner class LayoutCard(private val which: Int) : View(context) {
        private var shapes: List<HomePieces.Shape>? = null
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val r = RectF()
        private val u = RectF()
        private val m = RectF()

        fun reset() { shapes = null; invalidate() }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val rad = 14f * d
            edge.strokeWidth = 1f * d
            r.set(0.5f * d, 0.5f * d, w - 0.5f * d, h - 0.5f * d)
            fill.color = Retro.withAlpha(Retro.INK, 0.07f)
            c.drawRoundRect(r, rad, rad, fill)
            edge.color = Retro.withAlpha(Retro.INK, 0.16f)
            c.drawRoundRect(r, rad, rad, edge)
            // (Not kept while the home screen hasn't been laid out yet, so it fills in next time.)
            val list = shapes ?: actions.layoutShapes(which).also { if (it.isNotEmpty()) shapes = it }
            c.save()
            c.clipRect(r)
            val done = HashSet<Int>()
            for (s in list) {
                if (s.type == -1) {
                    // The dot.
                    fill.color = Retro.withAlpha(Retro.INK, 0.55f)
                    c.drawCircle(s.l * w, s.t * h, 3.5f * d, fill)
                    continue
                }
                if (s.style != 0) {
                    // A pill or glass (joined ones as one).
                    if (s.group != 0) {
                        if (!done.add(s.group)) continue
                        var any = false
                        for (o in list) if (o.group == s.group && o.style != 0) {
                            m.set(o.l * w, o.t * h, o.r * w, o.b * h)
                            if (!any) u.set(m) else u.union(m)
                            any = true
                        }
                    } else {
                        u.set(s.l * w, s.t * h, s.r * w, s.b * h)
                    }
                    val rr = min(u.height() / 2f, 5f * d)
                    fill.color = Retro.withAlpha(Retro.INK, 0.15f)
                    c.drawRoundRect(u, rr, rr, fill)
                    edge.color = Retro.withAlpha(Retro.INK, 0.3f)
                    c.drawRoundRect(u, rr, rr, edge)
                    for (o in list) if (o === s || (s.group != 0 && o.group == s.group)) {
                        m.set(o.l * w, o.t * h, o.r * w, o.b * h)
                        val iy = m.height() * (if (o.type == HomeWidgets.CLOCK) 0.24f else 0.36f)
                        val ix = min(m.height() * 0.45f, m.width() * 0.2f)
                        m.inset(ix, iy)
                        fill.color = Retro.withAlpha(Retro.INK, if (o.type == HomeWidgets.CLOCK) 0.8f else 0.5f)
                        c.drawRoundRect(m, m.height() / 2f, m.height() / 2f, fill)
                    }
                    continue
                }
                u.set(s.l * w, s.t * h, s.r * w, s.b * h)
                when (s.type) {
                    HomeWidgets.CLOCK -> {
                        u.inset(0f, u.height() * 0.12f)
                        fill.color = Retro.withAlpha(Retro.INK, 0.85f)
                        c.drawRoundRect(u, 3f * d, 3f * d, fill)
                    }
                    HomeWidgets.VERSE -> {
                        // A few lines of words.
                        val lh = max(2f * d, u.height() / 9f)
                        fill.color = Retro.withAlpha(Retro.INK, 0.45f)
                        val widths = floatArrayOf(1f, 0.92f, 0.97f, 0.55f)
                        for (k in widths.indices) {
                            val y = u.top + k * lh * 2f
                            if (y + lh > u.bottom) break
                            m.set(u.left, y, u.left + u.width() * widths[k], y + lh)
                            c.drawRoundRect(m, lh / 2f, lh / 2f, fill)
                        }
                    }
                    HomeWidgets.STRIPE -> {
                        val n = Retro.STRIPE.size
                        val sw = u.width() / n
                        val sy = u.centerY()
                        for (k in 0 until n) {
                            fill.color = Retro.STRIPE[k]
                            c.drawRect(u.left + k * sw, sy - 1.2f * d, u.left + (k + 1) * sw, sy + 1.2f * d, fill)
                        }
                    }
                    HomeWidgets.DIVIDER -> {
                        fill.color = Retro.withAlpha(Retro.INK, 0.4f)
                        c.drawRect(u.left, u.centerY() - 0.5f * d, u.right, u.centerY() + 0.5f * d, fill)
                    }
                    else -> {
                        val bh = max(2f * d, min(u.height(), u.width()) * 0.5f)
                        if (u.height() >= u.width()) {
                            m.set(u.centerX() - bh / 2f, u.top, u.centerX() + bh / 2f, u.bottom)
                        } else {
                            m.set(u.left, u.centerY() - bh / 2f, u.right, u.centerY() + bh / 2f)
                        }
                        fill.color = Retro.withAlpha(Retro.INK, 0.5f)
                        c.drawRoundRect(m, bh / 2f, bh / 2f, fill)
                    }
                }
            }
            c.restore()
        }
    }

    /** A rounded group of rows, under an optional small heading. */
    private fun group(heading: String? = null) {
        val p = building ?: return
        if (heading != null) p.col.addView(Controls.label(context, heading).apply { setPadding(dp(8), dp(22), 0, dp(8)) })
        val c = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        cards.add(c)
        p.col.addView(c, lp().apply { if (heading == null) topMargin = dp(18) })
        card = c
    }

    private fun addRow(v: View, title: String, keywords: String = ""): View {
        val c = card ?: run { group(); card!! }
        if (c.childCount > 0) c.addView(View(context).apply { setBackgroundColor(Retro.withAlpha(Retro.INK, 0.08f)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        c.addView(v, lp())
        val p = building
        if (p != null) items.add(Item(p.index, title, "$title $keywords ${p.title}".lowercase(), v))
        return v
    }

    private fun titleView(title: String) = TextView(context).apply {
        text = title
        typeface = Fonts.body
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
        setTextColor(Retro.INK)
    }

    private fun subView() = TextView(context).apply {
        typeface = Fonts.body
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(Retro.DIM)
        setPadding(0, dp(2), 0, 0)
    }

    /** A setting that's on or off: the whole row flips it. */
    private fun switchRow(title: String, sub: (() -> String?)? = null, keywords: String = "", get: () -> Boolean, set: (Boolean) -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(titleView(title))
        val s = subView()
        texts.addView(s)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(16) })
        val sw = Switch(context)
        row.addView(sw, LinearLayout.LayoutParams(dp(52), dp(32)))
        refreshers.add {
            sw.set(get(), false)
            val st = sub?.invoke()
            s.text = st ?: ""
            s.visibility = if (st.isNullOrEmpty()) GONE else VISIBLE
        }
        row.setOnClickListener {
            tick()
            val v = !get()
            set(v)
            sw.set(get(), true)
            changed()
        }
        return addRow(row, title, keywords)
    }

    /** A setting with a few choices, shown as pills. */
    private fun pillRow(title: String, options: List<String>, keywords: String = "", faces: ((Int) -> Typeface)? = null,
                        sub: (() -> String?)? = null, get: () -> Int, set: (Int) -> Unit): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        box.addView(titleView(title))
        val s = subView()
        box.addView(s)
        val pills = PillRow(options, faces) { i ->
            tick()
            set(i)
            changed()
        }
        box.addView(pills, lp().apply { topMargin = dp(10) })
        refreshers.add {
            pills.select(get())
            val st = sub?.invoke()
            s.text = st ?: ""
            s.visibility = if (st.isNullOrEmpty()) GONE else VISIBLE
        }
        return addRow(box, title, keywords + " " + options.joinToString(" "))
    }

    /** A number on a slider. */
    private fun sliderRow(title: String, min: Int, max: Int, step: Int, keywords: String = "", format: (Int) -> String,
                          get: () -> Int, set: (Int) -> Unit): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(8))
        }
        val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(titleView(title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(context).apply {
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Retro.RING[1])
            fontFeatureSettings = "tnum"
        }
        head.addView(value)
        box.addView(head)
        val n = (max - min) / step
        val slider = GlassSlider(context, 0, n, (get() - min) / step, ::tick, {}) { v, final ->
            val real = min + v * step
            value.text = format(real)
            if (final) { set(real); changed() }
        }
        box.addView(slider, lp().apply { height = dp(38) })
        refreshers.add {
            value.text = format(get())
            slider.set((get() - min) / step)
        }
        return addRow(box, title, keywords)
    }

    /** Opens something, or does it. */
    private fun linkRow(title: () -> String, sub: (() -> String?)? = null, keywords: String = "", onTap: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val t = titleView("")
        texts.addView(t)
        val s = subView()
        texts.addView(s)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "›"
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Retro.FAINT)
        })
        refreshers.add {
            t.text = title()
            val st = sub?.invoke()
            s.text = st ?: ""
            s.visibility = if (st.isNullOrEmpty()) GONE else VISIBLE
        }
        row.setOnClickListener { tick(); onTap() }
        return addRow(row, title(), keywords)
    }

    /** Something changed: show it everywhere, and let the home screen know. */
    private fun changed() {
        refreshAll()
        actions.settingsChanged()
    }

    private fun report(): (String) -> Unit = { msg -> setStatus(msg) }

    private lateinit var photoRows: List<View>
    private lateinit var grainRow: View
    private lateinit var dayRow: View
    private lateinit var glucoseRows: List<View>

    private fun buildPages() {
        // ---- Home screen
        page(0)
        group()
        linkRow({ "Arrange home widgets" }, { "Move, size and style the clock, date, verse and more" }, "widgets layout move clock date position") {
            actions.openWidgetEditor()
        }
        pillRow("Built-in layout", listOf("Tidy", "Classic"), "tidy classic",
            sub = { if (HomeWidgets.load(store) != null) "You've arranged your own, so this is used only if you go back" else null },
            get = { store.homeLayout.coerceIn(0, 1) }, set = { store.homeLayout = it })
        group("PROFILES")
        profilesRow()
        group("READY-MADE LAYOUTS")
        layoutRow()
        group("ON THE HOME SCREEN")
        switchRow("Status bar", { "Time, battery and signal along the top" }, "status bar notifications icons top",
            get = { !store.hideStatusBar }, set = { store.hideStatusBar = !it })
        pillRow("Night mode", listOf("Off", "After sunset", "Always"), "night dark warm dim evening",
            sub = { "Warmer and dimmer, easy on the eyes" }, get = { store.nightMode.coerceIn(0, 2) }, set = { store.nightMode = it })
        pillRow("Daily verse", listOf("Off", "World English", "King James", "NIV"), "verse bible scripture",
            get = { store.verseMode.coerceIn(0, 3) }, set = { store.verseMode = it })
        pages.last().col.addView(pages.last().status)

        // ---- Wallpaper & look
        page(1)
        group()
        pillRow("Backdrop", listOf("None", "Film grain", "Photo"), "background wallpaper image",
            get = { store.backdrop.coerceIn(0, 2) }) { v ->
            // Photo becomes the backdrop once you pick one.
            if (v == 2) {
                if (store.backdrop != 2) actions.pickPhoto()
            } else {
                store.backdrop = v
            }
            Unit
        }
        val change = linkRow({ "Change the photo" }, null, "picture image wallpaper") { actions.pickPhoto() }
        val sets = setsRow()
        val album = albumRow()
        val place = linkRow({ "Place each photo" }, {
            if (actions.albumFiles().isEmpty()) "Add photos above first" else "Go through them full screen: pinch to size, drag to move"
        }, "place move size resize zoom crop position fit album photos") { actions.placeAlbumPhotos() }
        val every = pillRow("Next photo", listOf("Off", "Each unlock", "Hourly", "Every 3 hours", "Daily", "Weekly"),
            "rotate change cycle interval wallpapers slideshow",
            sub = { if (actions.albumFiles().size < 2) "Add two or more photos above" else "It changes while the screen is off or you're in an app, so you never see it swap" },
            get = { store.albumEvery.coerceIn(0, 5) }, set = { store.albumEvery = it })
        val order = pillRow("Order", listOf("In order", "Shuffle"), "random shuffle order",
            get = { if (store.albumShuffle) 1 else 0 }, set = { store.albumShuffle = it == 1 })
        val live = linkRow({ "Edit the look live" }, { "Dim, blur, color, grain, shade and weather, as you go" }, "dim blur grain vignette tone shade") {
            actions.openLookEditor()
        }
        grainRow = pillRow("Grain", listOf("Off", "Light", "Medium", "Heavy"), "film noise texture",
            get = { store.bdGrain.coerceIn(0, 3) }) { v -> store.bdGrain = v; actions.lookChanged(false) }
        val rain = switchRow("Weather on the glass", { "Rain, fog and sunset glow on your photo" }, "rain drops fog sunset weather glass",
            get = { store.weatherGlass }, set = { store.weatherGlass = it })
        val day = switchRow("Follows the day", {
            if (store.backdrop == 1) "A sunburst behind the clock: low at dawn, high at noon, stars and the moon at night"
            else "Crisp mornings, a warm glow near sunset, deep and soft at night"
        },
            "film stock day night morning sunset warm time of day tint sunburst sun stars moon", get = { store.filmStock }) { v -> store.filmStock = v; actions.lookChanged(false) }
        val behind = switchRow("Clock behind the subject", { "The clock tucks behind whoever's in your photo" }, "subject person depth clock behind",
            get = { store.clockBehind }) { v -> store.clockBehind = v; actions.clockBehindChanged() }
        val develop = switchRow("Develop in the morning", { "The first unlock each day, home develops like a Polaroid" },
            "polaroid develop morning fade unlock instant film", get = { store.developMorning }, set = { store.developMorning = it })
        linkRow({ "See it develop" }, null, "preview polaroid develop") { actions.previewDevelop() }
        photoRows = listOf(change, sets, album, place, every, order, live, rain, behind)
        dayRow = day
        linkRow({ if (actions.liveWallpaperOn()) "Smooth home wallpaper: on" else "Turn on the smooth home wallpaper" },
            { "No zoom when you swipe home" }, "live wallpaper zoom smooth") { actions.setupLiveWallpaper(report()) }
        group("LETTERS")
        pillRow("App font", Fonts.clockNames.toList(), "typeface text letters", faces = { Fonts.clock(it) },
            get = { store.appFont.coerceIn(0, Fonts.clockNames.size - 1) }) { v -> store.appFont = v; actions.appFontChanged() }
        pillRow("Clock font", Fonts.clockNames.toList(), "time typeface digits", faces = { Fonts.clock(it) },
            get = { store.clockFont.coerceIn(0, Fonts.clockNames.size - 1) }, set = { store.clockFont = it })
        pages.last().col.addView(pages.last().status)

        // ---- Rings & dot
        page(2)
        group("NAMES")
        for (i in 0 until Store.MAX_RINGS) {
            val r = nameRow(ringFields[i], i)
            r.setPadding(0, dp(6), 0, dp(6))
            ringFieldRows.add(r)
            addRow(r, "Ring ${i + 1} name", "rename ring name category")
        }
        group("RINGS")
        pillRow("Rings", (3..Store.MAX_RINGS).map { "$it" }, "how many categories",
            get = { store.ringCount - 3 }, set = { store.ringCount = it + 3 })
        pillRow("Slots per ring", (5..Store.MAX_SLOTS).map { "$it" }, "apps per ring",
            get = { store.slotCount - 5 }, set = { store.slotCount = it + 5 })
        pillRow("Ring size", listOf("Small", "Medium", "Large"), "bigger smaller", get = { store.ringSize.coerceIn(0, 2) }, set = { store.ringSize = it })
        pillRow("Ring style", listOf("Glass", "Solid", "Outline", "Soft glass", "Glass pane", "Discs only"), "look appearance",
            get = { store.ringStyle.coerceIn(0, 5) }, set = { store.ringStyle = it })
        group("COLORS")
        pillRow("Ring colors", listOf("Retro", "From photo"), "palette colours",
            sub = { if (store.ringPalette == 1 && !actions.photoColorsReady()) "Pick a photo first" else null },
            get = { store.ringPalette.coerceIn(0, 1) }) { v -> store.ringPalette = v; actions.ringColorsChanged() }
        for (i in 0 until Store.MAX_RINGS) addSwatchRow(i)
        group("THE DOT")
        pillRow("Quick apps by the dot", listOf("Off", "3", "5"), "shortcuts favorites",
            get = { when (store.quickCount) { 0 -> 0; 3 -> 1; else -> 2 } }, set = { store.quickCount = intArrayOf(0, 3, 5)[it] })
        pillRow("Quick app sets", listOf("One", "Two"), "swipe switch second set",
            sub = { if (store.quickSets == 2) "Swipe the quick arc up or down to switch" else null },
            get = { store.quickSets.coerceIn(1, 2) - 1 }, set = { store.quickSets = it + 1 })
        switchRow("Lock layout", { "No accidental swaps" }, "lock protect accidental", get = { store.lockLayout }, set = { store.lockLayout = it })
        linkRow({ "Fill empty slots with my most-used apps" }, null, "auto fill usage") { actions.fillRings(report()) }
        linkRow({ "Move the dot" }, null, "position anchor drag") { saveNames(); hide(); actions.moveDot() }
        linkRow({ "Reset the dot's position" }, null, "anchor default") {
            store.resetAnchor()
            actions.settingsChanged()
            setStatus("The dot's back at the right edge.")
        }
        pages.last().col.addView(pages.last().status)

        // ---- Apps & icons
        page(3)
        group()
        pillRow("Icons", Glyph.styleNames.toList(), "themed duotone color letters icon pack",
            get = { store.iconStyle.coerceIn(0, 3) }, set = { store.iconStyle = it })
        pillRow("Icon shape", listOf("Inside discs", "Fill the circle"), "round size", get = { store.iconFit.coerceIn(0, 1) }, set = { store.iconFit = it })
        pillRow("Icon color", listOf("Cream", "Ring color"), "tint", get = { if (store.iconTint) 1 else 0 }, set = { store.iconTint = it == 1 })
        group("APPS")
        switchRow("Notification dots", {
            if (store.notifDots && !actions.musicReady()) "Needs notification access (the same as Now playing)"
            else "A small dot on apps and rings with something waiting. Pane only looks at which app, not at what it says"
        }, "badges unread notifications dots", get = { store.notifDots && actions.musicReady() }) { v ->
            store.notifDots = v
            if (v && !actions.musicReady()) actions.requestMusic(report()) else actions.dotsChanged()
        }
        linkRow({ "Hidden apps (${store.hidden.size})" }, { "Hold an app in the list to change its icon" }, "hide unhide") {
            saveNames(); hide(); actions.openHidden()
        }
        linkRow({ "Web apps (${actions.webAppCount()})" }, { "Tap one to delete it" }, "websites shortcuts pwa") {
            saveNames(); hide(); actions.manageWebApps()
        }
        pages.last().col.addView(pages.last().status)

        // ---- Info
        page(4)
        group("WEATHER")
        switchRow("Weather", { if (store.showWeather && !actions.weatherReady()) "Needs your location" else null }, "temperature forecast",
            get = { store.showWeather && actions.weatherReady() }) { v ->
            if (!v) store.showWeather = false else { store.showWeather = true; actions.requestWeather(report()) }
        }
        linkRow({ "Tapping weather opens" }, { actions.appLabel(store.weatherApp) ?: "Ask me" }, "weather app") {
            saveNames(); actions.pickWeatherApp()
        }
        group("STATUS")
        switchRow("Battery", null, "charge power", get = { store.showBattery }, set = { store.showBattery = it })
        linkRow({ "Glucose (Dexcom)" }, { actions.glucoseState() }, "diabetes cgm sugar blood") { actions.setupGlucose(report()) }
        val low = sliderRow("Glucose low line", 60, 90, 5, "low alert", { "$it mg/dL" }, get = { store.glucoseLow }, set = { store.glucoseLow = it })
        val high = sliderRow("Glucose high line", 140, 260, 10, "high alert", { "$it mg/dL" }, get = { store.glucoseHigh }, set = { store.glucoseHigh = it })
        glucoseRows = listOf(low, high)
        group("MUSIC")
        switchRow("Now playing", { if (store.showMusic && !actions.musicReady()) "Needs notification access" else null }, "music song media",
            get = { store.showMusic && actions.musicReady() }) { v ->
            if (!v) store.showMusic = false else { store.showMusic = true; actions.requestMusic(report()) }
        }
        pages.last().col.addView(pages.last().status)

        // ---- Gestures & feel
        page(5)
        group("GESTURES")
        switchRow("Swipe down for notifications", null, "shade pull down", get = { store.swipeDownShade }, set = { store.swipeDownShade = it })
        switchRow("Double-tap to lock", { if (store.doubleTapLock && !actions.lockReady()) "Needs accessibility access" else null }, "screen off sleep",
            get = { store.doubleTapLock && actions.lockReady() }) { v ->
            if (!v) store.doubleTapLock = false else { store.doubleTapLock = true; actions.requestLock(report()) }
        }
        switchRow("Double-tap the dot for the last app", null, "recent previous switch", get = { store.doubleTapDot }, set = { store.doubleTapDot = it })
        switchRow("Swipe left for the scratchpad", { "A drawing pad that goes into Notes when you leave it" }, "scratchpad notes jot swipe left",
            get = { store.scratchOn }, set = { store.scratchOn = it })
        linkRow({ "Show the tour again" }, { "Try each gesture on your own home screen, about a minute" }, "tutorial help guide onboarding how") { actions.showTour() }
        pillRow("Search's app row", listOf("Left to right", "Right to left"), "recents search drawer order reverse direction right to left",
            sub = { if (store.recentsRight) "The newest recent app and the best match sit on the right" else "The newest recent app and the best match sit on the left" },
            get = { if (store.recentsRight) 1 else 0 }, set = { store.recentsRight = it == 1 })
        group("FEEL")
        pillRow("Vibration", listOf("Off", "Light", "Strong"), "haptics buzz", get = { store.haptics.coerceIn(0, 2) }, set = { store.haptics = it })
        pillRow("Opening a ring", listOf("One buzz", "A ripple"), "haptics buzz vibration ripple category",
            sub = { "A ripple buzzes once for each app bubble as it rises" },
            get = { if (store.hapticRipple) 1 else 0 }, set = { store.hapticRipple = it == 1 })
        val openVals = intArrayOf(0, 1, 2, 3, 5)
        pillRow("Opening apps", listOf("Color + name", "Color", "Fade", "Zoom from icon", "Glass zoom"), "launch animation",
            get = { openVals.indexOf(if (store.openAnim == 4) 2 else store.openAnim).coerceAtLeast(0) }, set = { store.openAnim = openVals[it] })
        pillRow("Animation", listOf("Calm", "Normal", "Snappy", "Even snappier"), "speed motion fast faster quick snappier",
            sub = { if (store.animSpeed == 3) "Everything moves about twice as fast as Normal" else null },
            get = { store.animSpeed.coerceIn(0, 3) }, set = { store.animSpeed = it })
        pages.last().col.addView(pages.last().status)

        // ---- Updates & backup
        page(6)
        group()
        linkRow({ "Check for updates" }, { "Version ${Updater.versionName(context)}" }, "update version new") { actions.checkUpdates(report()) }
        linkRow({ "What's new" }, { "The changes in build ${Updater.build(context)}" }, "update log changelog patch notes new changes") { actions.whatsNew(report()) }
        switchRow("Update by itself", { "New builds install on their own while you're in another app, then Pane says it updated" },
            "update automatic auto install", get = { store.autoUpdate }, set = { store.autoUpdate = it })
        if (VaultUpdates.installedBuild(context) != null) {
            linkRow({ "Check for Vault updates" }, { VaultUpdates.summary(context, store) }, "vault password update check version") {
                VaultUpdates.checkNow(context, store, report())
            }
            switchRow("Keep Vault up to date", { "Vault has no internet, so Pane fetches its new builds and installs them while you're on the home screen" },
                "vault password update", get = { store.vaultUpdates }, set = { store.vaultUpdates = it })
        }
        linkRow({ "Match home wallpaper to the launcher" }, null, "wallpaper sync") { actions.matchWallpaper(report()) }
        group("BACKUP")
        linkRow({ "Save my layout to a file" }, null, "export backup") { saveNames(); actions.exportBackup(report()) }
        linkRow({ "Restore from a file" }, null, "import restore") { actions.importBackup(report()) }
        pages.last().col.addView(pages.last().status)
        building = null
        card = null
    }

    private fun addSwatchRow(i: Int) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(10))
        }
        val label = TextView(context).apply {
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        box.addView(label)
        val sw = SwatchRow(context, Retro.SWATCHES, { store.haptics != 0 }) { color ->
            store.setRingColor(i, color)
            actions.ringColorsChanged()
            refreshAll()
        }
        box.addView(sw, lp().apply { topMargin = dp(4) })
        refreshers.add {
            label.text = "${store.name(i)} ring"
            label.setTextColor(Retro.RING[i])
            sw.selected = store.ringColor(i)
            sw.autoColor = actions.autoRingColor(i)
        }
        swatchRows.add(box)
        addRow(box, "Ring ${i + 1} color", "colour swatch ${store.name(i)}")
    }

    // ================================================================ moving between pages

    private fun openPage(i: Int, highlight: View?) {
        val p = pages.getOrNull(i) ?: return
        hideKeyboard()
        current?.scroll?.visibility = GONE
        current = p
        refreshAll()
        p.scroll.scrollTo(0, 0)
        p.status.text = ""
        p.intro?.let { it.visibility = if (store.introSeen(i)) GONE else VISIBLE; it.alpha = 1f; it.translationY = 0f }
        p.scroll.visibility = VISIBLE
        val w = width.toFloat().coerceAtLeast(1f)
        p.scroll.translationX = w * 0.6f
        p.scroll.alpha = 0f
        Motion.glide(p.scroll, Motion.sheet(), x = 0f, alpha = 1f) { if (highlight != null) reveal(p, highlight) }
        // Its sections follow one after another.
        for (k in 1 until p.col.childCount) ease(p.col.getChildAt(k), 60L + (k - 1) * 34L, 18f)
        showBack(true)
        Motion.glide(hub, Motion.settle(), x = -w * 0.25f, alpha = 0f)
        watchBack(true)
    }

    /** Opens page [i] straight away (screenshots). */
    internal fun debugPage(i: Int) = openPage(i, null)
    /** Screenshots only: scrolls the open page to the group called [name]. */
    internal fun debugScroll(name: String) {
        fun find(v: View): View? = if (v is TextView && v.text.toString() == name) v
            else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        val at = find(this) ?: return
        val r = android.graphics.Rect()
        at.getDrawingRect(r)
        var s = at.parent
        while (s is View && s !is android.widget.ScrollView) s = s.parent
        (s as? android.widget.ScrollView)?.let { sv -> sv.offsetDescendantRectToMyCoords(at, r); sv.scrollTo(0, r.top - dp(70)) }
    }

    /** Back to the tiles. [swiped]: the page was already on its way out under your finger, so it keeps going. */
    private fun closePage(swiped: Boolean = false, keepTyping: Boolean = false) {
        val p = current ?: return
        current = null
        swiping = false
        watchBack(false)
        if (!keepTyping) hideKeyboard()
        showBack(false)
        val w = width.toFloat().coerceAtLeast(1f)
        Motion.glide(p.scroll, Motion.leave(), x = if (swiped) w else w * 0.6f, alpha = 0f) { if (current !== p) p.scroll.visibility = GONE }
        hub.visibility = VISIBLE
        Motion.glide(hub, Motion.settle(), x = 0f, alpha = 1f)
    }

    /** The dock's back button comes in beside the search box on a page, and leaves with it. */
    private fun showBack(on: Boolean) {
        if (on == (dockBack.visibility == VISIBLE)) return
        dockBack.visibility = if (on) VISIBLE else GONE
        if (on) Motion.squeeze(dockBack, 1f, from = 0.6f)
    }

    // ================================================================ swiping back from a page

    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    private var swipeX = 0f
    private var swipeY = 0f
    private var swiping = false
    private var swipeBlocked = false
    private var swipeVel: VelocityTracker? = null

    /** Somewhere under ([x], [y]) inside [v] that scrolls sideways and still has room to go back left. */
    private fun sidewaysAt(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != VISIBLE) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        if (x < loc[0] || x > loc[0] + v.width || y < loc[1] || y > loc[1] + v.height) return false
        if (v is HorizontalScrollView && v.canScrollHorizontally(-1)) return true
        if (v is GlassSlider) return true
        if (v is ViewGroup) for (i in v.childCount - 1 downTo 0) if (sidewaysAt(v.getChildAt(i), x, y)) return true
        return false
    }

    private fun swipeDown(e: MotionEvent) {
        swipeX = e.x
        swipeY = e.y
        swiping = false
        val p = current
        // A row of pills that's been scrolled along gets the swipe, unless you start right at the edge.
        swipeBlocked = p == null || (e.x > 28f * d && sidewaysAt(p.scroll, e.rawX, e.rawY))
        swipeVel?.recycle()
        swipeVel = VelocityTracker.obtain().also { it.addMovement(e) }
    }

    /** True once a sideways drag to the right has clearly started. */
    private fun swipeStarts(e: MotionEvent): Boolean {
        if (swipeBlocked || swiping) return swiping
        val dx = e.x - swipeX
        val dy = e.y - swipeY
        if (abs(dy) > touchSlop * 1.2f && abs(dy) > abs(dx)) { swipeBlocked = true; return false }
        if (dx > touchSlop && dx > abs(dy) * 1.4f) {
            swiping = true
            swipeX += touchSlop // no jump: the page starts moving from here
            current?.scroll?.let { Motion.stop(it) }
            Motion.stop(hub)
            hideKeyboard()
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        return false
    }

    /** The page [f] (0..1) of the way off to the right, the tiles coming back in behind it. */
    private fun dragPage(f: Float) {
        val p = current ?: return
        val w = width.toFloat().coerceAtLeast(1f)
        val t = f.coerceIn(0f, 1f)
        p.scroll.translationX = t * w
        p.scroll.alpha = 1f - 0.6f * t
        hub.visibility = VISIBLE
        hub.translationX = -w * 0.25f * (1f - t)
        hub.alpha = (t * 1.3f).coerceAtMost(1f)
    }

    /** Changed your mind: the page springs back. */
    private fun keepPage() {
        val p = current ?: return
        val w = width.toFloat().coerceAtLeast(1f)
        Motion.glide(p.scroll, Motion.sheet(), x = 0f, alpha = 1f)
        Motion.glide(hub, Motion.settle(), x = -w * 0.25f, alpha = 0f)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (current == null) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> swipeDown(e)
            MotionEvent.ACTION_MOVE -> {
                swipeVel?.addMovement(e)
                if (swipeStarts(e)) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { swipeVel?.recycle(); swipeVel = null }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (current == null && !swiping) return super.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> swipeDown(e)
            MotionEvent.ACTION_MOVE -> {
                swipeVel?.addMovement(e)
                if (swipeStarts(e)) dragPage((e.x - swipeX) / width.toFloat().coerceAtLeast(1f))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swiping) {
                    val vt = swipeVel
                    vt?.addMovement(e)
                    vt?.computeCurrentVelocity(1000)
                    val vx = (vt?.xVelocity ?: 0f) / d
                    val f = (e.x - swipeX) / width.toFloat().coerceAtLeast(1f)
                    val go = e.actionMasked == MotionEvent.ACTION_UP && vx > -200f && (f > 0.33f || vx > 700f)
                    if (go) closePage(swiped = true) else keepPage()
                    swiping = false
                }
                swipeVel?.recycle()
                swipeVel = null
            }
        }
        return true
    }

    // ---------------------------------------------------------------- the system back gesture, previewed

    private var backDispatcher: OnBackInvokedDispatcher? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var backCovered = false

    /** Something open on top of Settings (a sheet, a menu) that back should close first. */
    var covered: () -> Boolean = { false }
    /** Back for whatever's on top, when [covered]. */
    var otherBack: () -> Unit = {}

    /** While a page is open, the back gesture slides it aside as you swipe (Android 14 and up). */
    private fun watchBack(on: Boolean) {
        if (Build.VERSION.SDK_INT < 34) return
        if (on) {
            if (backCallback != null) return
            val disp = findOnBackInvokedDispatcher() ?: return
            val cb = pageBack()
            disp.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backDispatcher = disp
            backCallback = cb
        } else {
            val cb = backCallback ?: return
            try { backDispatcher?.unregisterOnBackInvokedCallback(cb) } catch (e: Exception) { }
            backCallback = null
            backDispatcher = null
        }
    }

    @TargetApi(34)
    private fun pageBack(): OnBackInvokedCallback = object : OnBackAnimationCallback {
        override fun onBackStarted(backEvent: BackEvent) {
            backCovered = covered()
            if (backCovered) return
            current?.scroll?.let { Motion.stop(it) }
            Motion.stop(hub)
            hideKeyboard()
        }
        override fun onBackProgressed(backEvent: BackEvent) {
            if (!swiping && !backCovered) dragPage(backEvent.progress * 0.45f)
        }
        override fun onBackInvoked() {
            if (backCovered || covered()) { backCovered = false; otherBack(); return }
            if (current != null) closePage(swiped = true)
        }
        override fun onBackCancelled() {
            if (!swiping && !backCovered) keepPage()
            backCovered = false
        }
    }

    /** Scrolls to a setting you searched for and makes it glow for a moment. */
    private fun reveal(p: Page, v: View) {
        val r = Rect()
        v.getDrawingRect(r)
        try { p.col.offsetDescendantRectToMyCoords(v, r) } catch (e: Exception) { return }
        p.scroll.smoothScrollTo(0, max(0, r.top - dp(140)))
        val glow = GradientDrawable().apply { cornerRadius = 14f * d }
        val before = v.background
        v.background = glow
        val anim = ValueAnimator.ofFloat(0f, 1f, 0f, 0.7f, 0f)
        anim.duration = 1500L
        anim.startDelay = 180L
        anim.addUpdateListener { glow.setColor(Retro.withAlpha(Retro.RING[1], 0.26f * (it.animatedValue as Float))) }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) { v.background = before }
        })
        anim.start()
    }

    /** Back: out of a search, then out of a page. False when there's nothing left to go back from. */
    fun back(): Boolean {
        if (!isShowing || !store.setupDone) return false
        if (current != null) { closePage(); return true }
        if (search.text.isNotEmpty()) { search.setText(""); hideKeyboard(); return true }
        return false
    }

    private fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        search.clearFocus()
    }

    // ================================================================ showing

    fun refreshAll() {
        refreshers.forEach { it() }
        for (i in 0 until Store.MAX_RINGS) {
            val on = i < store.ringCount
            welcomeRows.getOrNull(i)?.visibility = if (on) VISIBLE else GONE
            ringFieldRows.getOrNull(i)?.visibility = if (on) VISIBLE else GONE
            swatchRows.getOrNull(i)?.visibility = if (on) VISIBLE else GONE
        }
        nameDots.forEachIndexed { k, dot -> dot.setColor(Retro.RING[k % Store.MAX_RINGS]) }
        for (k in stripeViews.indices) stripeViews[k].setBackgroundColor(Retro.STRIPE[k % Retro.STRIPE.size])
        val photo = store.backdrop == 2
        for (v in photoRows) v.visibility = if (photo) VISIBLE else GONE
        dayRow.visibility = if (store.backdrop != 0) VISIBLE else GONE
        grainRow.visibility = if (store.backdrop == 1) VISIBLE else GONE // with a photo it's in the live editor
        val g = actions.glucoseOn()
        for (v in glucoseRows) v.visibility = if (g) VISIBLE else GONE
        (start.background as? Lens)?.accent = Retro.RING[1]
        start.setTextColor(Lens.on(Retro.RING[1]))
    }

    /** The backdrop photo or its look changed: redo the frosted glass behind Settings. */
    fun backdropChanged() {
        applyLook()
        invalidate()
    }

    /** Settings sits on the same frosted glass as the app list when there's a backdrop photo. */
    private fun applyLook() {
        val src = glassSource?.invoke()
        onGlass = src != null
        background = if (src != null) GlassDrawable(this, src.first, src.second, 0f, d) else GradientDrawable().apply { setColor(Retro.BG) }
        // Panes of the house glass: see-through, so the frosted photo (or the plain dark) carries on through them.
        for (c in cards) if (c.background !is Glass) c.background = Glass(22f * d, d)
        dock.background = Glass.over(dock, src, DOCK / 2f * d, d, Glass.Depth.FLOAT)
        // Each tile is lit from inside in its icon's colour, as the siblings' are.
        tileViews.forEachIndexed { i, t ->
            val g = t.background as? Glass ?: Glass(24f * d, d, Glass.Depth.FLOAT).also { it.glowX = 31f * d; it.glowY = 31f * d; t.background = it }
            val col = Retro.RING[(tileIcons.getOrNull(i) ?: 0) % Retro.RING.size]
            if (g.glow != col) g.glow = col
        }
    }

    /** On its way out: closed already, only fading. */
    private var leaving = false
    val isShowing get() = visibility == VISIBLE && !leaving

    fun show(first: Boolean) {
        leaving = false
        welcome.visibility = if (first) VISIBLE else GONE
        hub.visibility = if (first) GONE else VISIBLE
        dock.visibility = if (first) GONE else VISIBLE
        dockBack.visibility = GONE
        hub.translationX = 0f
        hub.alpha = 1f
        current?.scroll?.visibility = GONE
        current = null
        swiping = false
        watchBack(false)
        search.setText("")
        nameFields = if (first) welcomeFields else ringFields
        for (i in 0 until Store.MAX_RINGS) {
            welcomeFields[i].setText(store.rawName(i))
            ringFields[i].setText(store.rawName(i))
        }
        hubStatus.text = "Version ${Updater.versionName(context)} · hold the home screen for the quick menu"
        refreshUpdateCard()
        applyLook()
        refreshAll()
        hub.scrollTo(0, 0)
        welcome.scrollTo(0, 0)
        visibility = VISIBLE
        if (Motion.on) { alpha = 0f; translationY = 24f * d }
        Motion.glide(this, Motion.sheet(), y = 0f, alpha = 1f)
        // The tiles arrive one after another.
        if (!first) tileViews.forEachIndexed { i, t -> ease(t, 90L + i * 38L, 22f) }
    }

    /** Fades [v] in from a little below, after [delay]. */
    private fun ease(v: View, delay: Long, rise: Float) {
        Motion.enter(v, delay, rise)
    }

    /** The name boxes showing right now (null when Settings hasn't been opened, so nothing's saved from them). */
    private var nameFields: Array<EditText>? = null

    fun hide() {
        if (!isShowing) return
        // Leaving Settings any way (Done, back, home) keeps the ring names you typed.
        if (store.setupDone) saveNames()
        hideKeyboard()
        watchBack(false)
        swiping = false
        leaving = true
        Motion.glide(this, Motion.leave(), y = -16f * d, alpha = 0f) {
            leaving = false
            visibility = GONE
            current?.scroll?.visibility = GONE
            current = null
            Motion.stop(hub)
            hub.translationX = 0f
            hub.alpha = 1f
        }
    }

    /** Set by the home screen: a few words on its pill, above the dock. */
    var say: (String) -> Unit = {}

    fun setStatus(text: String) {
        (current?.status ?: hubStatus).text = text
        if (text.isNotEmpty()) say(text)
        refreshAll()
    }

    private fun saveNames() {
        val src = nameFields ?: return
        for (i in 0 until Store.MAX_RINGS) store.setName(i, src[i].text?.toString() ?: "")
    }

    private fun finish() {
        saveNames()
        nameFields = null
        store.setupDone = true
        hide()
        actions.onDone()
    }

    // ================================================================ small views

    /** On/off, as in Notes, Crate and Chime: a mustard track when on, the knob springing across and turning dark. */
    private inner class Switch(ctx: Context) : View(ctx) {
        private var on = false
        private val spring = Spring(0f)
        private val clock = Motion.Clock()
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = android.graphics.RectF()

        fun set(v: Boolean, animate: Boolean) {
            if (v == on && spring.target == (if (v) 1f else 0f)) return
            on = v
            if (animate && Motion.on) spring.to(if (v) 1f else 0f) else spring.snap(if (v) 1f else 0f)
            clock.rest()
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val moving = spring.step(clock.dt(), clock.nowMs)
            val f = spring.value.coerceIn(-0.1f, 1.1f)
            val h = 26 * d
            r.set(3 * d, (height - h) / 2f, width - 3 * d, (height + h) / 2f)
            p.color = Retro.blend(Retro.withAlpha(Retro.INK, 0.14f), Retro.RING[1], f.coerceIn(0f, 1f))
            c.drawRoundRect(r, h / 2, h / 2, p)
            val kr = h / 2 - 3 * d
            val x = r.left + h / 2 + (r.width() - h) * f
            p.color = if (f > 0.5f) Retro.BG else Retro.INK
            c.drawCircle(x, r.centerY(), kr, p)
            if (moving) postInvalidateOnAnimation() else clock.rest()
        }
    }

    /** Pills in a sideways-scrolling row; the chosen one is filled. */
    private inner class PillRow(options: List<String>, private val faces: ((Int) -> Typeface)?, private val onPick: (Int) -> Unit) : HorizontalScrollView(context) {
        private val row = LinearLayout(context)
        private val views = ArrayList<TextView>()
        private var cur = -1

        init {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            row.orientation = LinearLayout.HORIZONTAL
            options.forEachIndexed { i, o ->
                val t = TextView(context)
                t.text = o
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                t.setPadding(dp(14), dp(7), dp(14), dp(7))
                t.setOnClickListener {
                    if (cur == i) return@setOnClickListener
                    select(i)
                    onPick(i)
                }
                views.add(t)
                row.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            addView(row)
        }

        fun select(i: Int) {
            cur = i
            for ((k, t) in views.withIndex()) {
                Controls.paintPill(t, k == i)
                faces?.let { t.typeface = it(k) }
            }
        }
    }

    /** The magnifier in the search bar. */
    private inner class SearchGlyph(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        override fun onDraw(c: Canvas) {
            p.color = Retro.DIM
            p.strokeWidth = 1.8f * d
            val r = width * 0.32f
            c.drawCircle(width * 0.42f, height * 0.42f, r, p)
            c.drawLine(width * 0.42f + r * 0.7f, height * 0.42f + r * 0.7f, width * 0.92f, height * 0.92f, p)
        }
    }

    /** A small line drawing on each tile. */
    private inner class TileGlyph(ctx: Context, private val kind: Int) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val accent = Retro.RING[kind % Retro.RING.size]
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.8f * d
            p.color = accent
            when (kind) {
                0 -> { // home: a little screen with a clock line
                    c.drawRoundRect(w * 0.2f, h * 0.06f, w * 0.8f, h * 0.94f, 5f * d, 5f * d, p)
                    c.drawLine(w * 0.32f, h * 0.28f, w * 0.62f, h * 0.28f, p)
                    c.drawLine(w * 0.32f, h * 0.4f, w * 0.52f, h * 0.4f, p)
                }
                1 -> { // wallpaper: a hill and a sun in a frame
                    c.drawRoundRect(w * 0.06f, h * 0.16f, w * 0.94f, h * 0.84f, 5f * d, 5f * d, p)
                    val path = android.graphics.Path()
                    path.moveTo(w * 0.12f, h * 0.76f); path.lineTo(w * 0.4f, h * 0.46f); path.lineTo(w * 0.6f, h * 0.64f)
                    path.lineTo(w * 0.72f, h * 0.54f); path.lineTo(w * 0.88f, h * 0.76f)
                    c.drawPath(path, p)
                    p.style = Paint.Style.FILL
                    c.drawCircle(w * 0.7f, h * 0.34f, 2.6f * d, p)
                }
                2 -> { // rings: arcs around a dot
                    for (k in 1..3) c.drawArc(w * 0.5f - k * 4.5f * d, h * 0.5f - k * 4.5f * d, w * 0.5f + k * 4.5f * d, h * 0.5f + k * 4.5f * d,
                        140f, 120f, false, p)
                    p.style = Paint.Style.FILL
                    c.drawCircle(w * 0.5f, h * 0.5f, 2.6f * d, p)
                }
                3 -> { // apps: a grid of rounded squares
                    val s = w * 0.32f
                    val g = w * 0.1f
                    for (k in 0..3) {
                        val x = w * 0.14f + (k % 2) * (s + g)
                        val y = h * 0.14f + (k / 2) * (s + g)
                        c.drawRoundRect(x, y, x + s, y + s, 3.5f * d, 3.5f * d, p)
                    }
                }
                4 -> { // info: a drop and a line
                    c.drawCircle(w * 0.5f, h * 0.5f, w * 0.38f, p)
                    c.drawLine(w * 0.5f, h * 0.44f, w * 0.5f, h * 0.7f, p)
                    p.style = Paint.Style.FILL
                    c.drawCircle(w * 0.5f, h * 0.31f, 1.8f * d, p)
                }
                5 -> { // gestures: a finger swipe
                    c.drawLine(w * 0.18f, h * 0.72f, w * 0.82f, h * 0.28f, p)
                    c.drawLine(w * 0.82f, h * 0.28f, w * 0.58f, h * 0.28f, p)
                    c.drawLine(w * 0.82f, h * 0.28f, w * 0.82f, h * 0.52f, p)
                }
                else -> { // backup: a box with an arrow
                    c.drawRoundRect(w * 0.14f, h * 0.44f, w * 0.86f, h * 0.9f, 4f * d, 4f * d, p)
                    c.drawLine(w * 0.5f, h * 0.1f, w * 0.5f, h * 0.66f, p)
                    c.drawLine(w * 0.36f, h * 0.24f, w * 0.5f, h * 0.1f, p)
                    c.drawLine(w * 0.64f, h * 0.24f, w * 0.5f, h * 0.1f, p)
                }
            }
        }
    }


    companion object {
        /** The dock's height, dp. */
        private const val DOCK = 64
        private val tileInfo = arrayOf(
            Triple("Home screen", "Widgets, profiles, layouts, night mode", 0),
            Triple("Wallpaper & look", "Your photo, its look, rain on the glass, fonts", 1),
            Triple("Rings & dot", "Names, colors, slots and the quick apps", 2),
            Triple("Apps & icons", "Icon style, dots, hidden and web apps", 3),
            Triple("Info", "Weather, battery, glucose and music", 4),
            Triple("Gestures & feel", "Swipes, taps, vibration and speed", 5),
            Triple("Updates & backup", "Get the newest Pane, save or restore your layout", 6),
        )

        /** What each section is for, shown the first time it's opened. */
        private val introText = arrayOf(
            "Your widgets and how they're laid out, the daily verse, and night mode. Quickest way to edit widgets: hold the home screen and tap Widgets, then drag them where you want.",
            "Your background photo (or a set that takes turns), how blurred and tinted it is, rain on the glass, and the fonts.",
            "Name and color your rings, choose how many app spots each has, and set the quick apps beside the dot.",
            "How app icons look, which apps are hidden from search, and web apps you've added.",
            "Connect what your widgets show: weather, battery, glucose from a Dexcom account, and what's playing.",
            "What swipes and double-taps do, how strong the vibration is, and how fast everything moves. The tour lives here too.",
            "Check for a newer version of Pane, and save your whole setup to a file (or bring one back) to move it to another phone.",
        )
    }
}

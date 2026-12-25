package tv.latentdiffusion.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/** Bottom sheet used to pick an app for a slot, swap/clear a slot, or search everything. */
@SuppressLint("ViewConstructor")
class PickerSheet(ctx: Context, private val repo: AppRepo, private val store: Store) : FrameLayout(ctx) {

    enum class Mode { PICK, EDIT, SEARCH, HIDDEN, FOLDER }

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val scrim = View(ctx)
    private val panel = LinearLayout(ctx)
    private val kicker = TextView(ctx)
    private val title = TextView(ctx)
    private val cancel = TextView(ctx)
    private val action = TextView(ctx)
    private val selected = LinkedHashSet<String>()
    private var selecting = false
    private var baseKicker = ""
    private var baseColor = Retro.INK
    private val clear = TextView(ctx)
    private val makeFolder = TextView(ctx)
    private val nameField = EditText(ctx)
    private val recentLabel = TextView(ctx)
    private val recentBox = LinearLayout(ctx)
    private val extrasBox = LinearLayout(ctx)
    private var onMakeFolder: (() -> Unit)? = null
    private val iconRow = TextView(ctx)
    private var currentKey: String? = null
    private var onIconChanged: (() -> Unit)? = null
    private var baseOrder: List<View> = emptyList()
    private var onSaveFolder: ((String, List<String>) -> Unit)? = null
    private val search = EditText(ctx)
    private val grid = GridView(ctx)
    private val adapter = AppAdapter()

    private var mode = Mode.PICK
    private var onChoose: ((AppEntry) -> Unit)? = null
    /** Set by the home screen: adds a typed web address as a web app. */
    var onAddWebApp: ((String) -> Unit)? = null
    /** Set by the home screen: a few words on its pill. */
    var say: (String) -> Unit = {}
    /** Set by the home screen: puts a plan typed here on the calendar. */
    var onPlan: ((PlanWords.Found) -> Unit)? = null
    var planWords: (PlanWords.Found) -> String = { "" }
    /** What Go does when no app matches: the note, plan or call the words ask for. */
    private var command: (() -> Unit)? = null
    private var onClear: (() -> Unit)? = null
    private var filtered: List<AppEntry> = emptyList()
    /**
     * What the grid shows. While searching, the best [TOP] app matches sit in their own row right above
     * the search box (always in full view, nearest your thumb), so the grid only holds the rest.
     */
    private var gridApps: List<AppEntry> = emptyList()

    var isOpen = false
        private set
    /** Open for searching, rather than for picking an app. */
    val isSearch get() = mode == Mode.SEARCH

    init {
        visibility = GONE
        scrim.setBackgroundColor(Color.argb(160, 13, 11, 9))
        scrim.alpha = 0f
        scrim.setOnClickListener { hide() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        panel.orientation = LinearLayout.VERTICAL
        panel.isClickable = true
        val r = 28f * d
        panel.background = Glass(r, d, solid = true, corners = Glass.Corners.TOP)
        panel.setPadding(dp(24), dp(12), dp(24), dp(16))

        val handle = View(ctx).apply {
            background = GradientDrawable().apply { setColor(Retro.withAlpha(Retro.INK, 0.4f)); cornerRadius = 2f * d }
        }
        panel.addView(handle, LinearLayout.LayoutParams(dp(44), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(16)
        })

        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        kicker.typeface = Fonts.bodyMedium
        kicker.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        kicker.letterSpacing = 0.16f
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
        title.setTextColor(Retro.INK)
        titles.addView(kicker)
        titles.addView(title)
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        action.typeface = Fonts.bodyMedium
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        action.setPadding(dp(18), dp(12), dp(18), dp(12))
        Lens.main(action)
        action.visibility = GONE
        action.setOnClickListener { applySelection() }
        header.addView(action)
        cancel.text = "Cancel"
        cancel.typeface = Fonts.body
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        cancel.setTextColor(Retro.DIM)
        cancel.setPadding(dp(8), dp(14), dp(4), dp(14))
        cancel.setOnClickListener { hide() }
        header.addView(cancel)
        panel.addView(header)

        nameField.hint = "Folder name"
        nameField.typeface = Fonts.display
        nameField.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        nameField.setTextColor(Retro.INK)
        nameField.setHintTextColor(Retro.FAINT)
        nameField.isSingleLine = true
        nameField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        nameField.background = Glass(22f * d, d, Glass.Depth.WELL)
        nameField.setPadding(dp(16), dp(10), dp(16), dp(10))
        nameField.visibility = GONE
        panel.addView(nameField, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        search.hint = "search apps…"
        search.typeface = Fonts.body
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        search.setTextColor(Retro.INK)
        search.setHintTextColor(Retro.FAINT)
        search.isSingleLine = true
        search.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        search.imeOptions = EditorInfo.IME_ACTION_GO
        search.background = Glass(22f * d, d, Glass.Depth.WELL)
        search.setPadding(dp(18), dp(14), dp(18), dp(14))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = refilter(s?.toString() ?: "")
        })
        search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                val q = search.text.toString()
                val timer = if (mode == Mode.SEARCH) SearchSmarts.timerSeconds(q) else null
                val first = filtered.firstOrNull()
                val sum = if (mode == Mode.SEARCH && first == null) Calc.answer(q) else null
                if (timer != null) startTimer(timer)
                else if (first != null) choose(first)
                else if (sum != null) {
                    // Math with no app match: Go copies the answer.
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("result", sum.copy))
                    hide()
                } else if (command != null) command?.invoke()
                else if (mode == Mode.SEARCH) webSearch(q)
                true
            } else {
                false
            }
        }
        panel.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        recentLabel.text = "RECENT"
        recentLabel.typeface = Fonts.bodyMedium
        recentLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        recentLabel.letterSpacing = 0.16f
        recentLabel.setTextColor(Retro.DIM)
        recentLabel.setPadding(0, dp(14), 0, dp(8))
        panel.addView(recentLabel)
        recentBox.orientation = LinearLayout.HORIZONTAL
        panel.addView(recentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        extrasBox.orientation = LinearLayout.VERTICAL
        panel.addView(extrasBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        clear.text = "Clear this slot"
        clear.typeface = Fonts.bodyMedium
        clear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        clear.setTextColor(Retro.RING[0])
        clear.setPadding(0, dp(14), 0, dp(4))
        clear.setOnClickListener {
            val cb = onClear
            hide()
            cb?.invoke()
        }
        panel.addView(clear)

        makeFolder.text = "Make this slot a folder"
        makeFolder.typeface = Fonts.bodyMedium
        makeFolder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        makeFolder.setTextColor(Retro.RING[2])
        makeFolder.setPadding(0, dp(12), 0, dp(4))
        makeFolder.setOnClickListener {
            val cb = onMakeFolder
            hide()
            cb?.invoke()
        }
        panel.addView(makeFolder)

        iconRow.typeface = Fonts.bodyMedium
        iconRow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        iconRow.setTextColor(Retro.RING[1])
        iconRow.setPadding(0, dp(12), 0, dp(4))
        iconRow.setOnClickListener {
            val key = currentKey ?: return@setOnClickListener
            val next = store.iconOverride(key) + 1 // -1 auto → 0 … 3 → back to auto
            store.setIconOverride(key, if (next > 3) -1 else next)
            updateIconRow()
            onIconChanged?.invoke()
        }
        panel.addView(iconRow)

        grid.numColumns = 4
        grid.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        grid.verticalSpacing = dp(14)
        grid.selector = ColorDrawable(Color.TRANSPARENT)
        grid.isVerticalScrollBarEnabled = false
        grid.clipToPadding = true
        grid.setPadding(0, 0, 0, 0)
        // Soft fades where the list runs under the title and into the recents row.
        grid.isVerticalFadingEdgeEnabled = true
        grid.setFadingEdgeLength(dp(64))
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, position, _ ->
            val app = gridApps.getOrNull(position) ?: return@setOnItemClickListener
            if (selecting || mode == Mode.HIDDEN || mode == Mode.FOLDER) toggle(app) else choose(app)
        }
        grid.setOnItemLongClickListener { _, _, position, _ ->
            val app = gridApps.getOrNull(position)
            when {
                app == null || selecting || mode == Mode.FOLDER -> false
                mode == Mode.HIDDEN -> {
                    selecting = true
                    toggle(app)
                    if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    true
                }
                else -> {
                    // Hold an app: change its icon (and, in the app list, hide it or pick several).
                    if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    val cb = onAppMenu
                    if (cb != null) cb(app, mode == Mode.SEARCH) else { selecting = true; toggle(app) }
                    true
                }
            }
        }
        // A little room between the search box (or title) and the first row of apps.
        panel.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })

        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.BOTTOM))
        baseOrder = (0 until panel.childCount).map { panel.getChildAt(it) }

        setOnApplyWindowInsetsListener { _, insets ->
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            val bars = insets.getInsets(WindowInsets.Type.systemBars()).bottom
            panel.setPadding(dp(24), dp(12), dp(24), max(ime, bars) + dp(8))
            insets
        }
    }

    fun show(
        mode: Mode,
        kickerText: String,
        color: Int,
        titleText: String,
        onChoose: (AppEntry) -> Unit,
        onClear: (() -> Unit)? = null,
        onMakeFolder: (() -> Unit)? = null,
        currentKey: String? = null,
        onIconChanged: (() -> Unit)? = null,
        only: ((AppEntry) -> Boolean)? = null,
    ) {
        this.mode = mode
        this.only = only
        applyLook()
        this.currentKey = currentKey
        this.onIconChanged = onIconChanged
        iconRow.visibility = if (currentKey != null && mode == Mode.EDIT) VISIBLE else GONE
        updateIconRow()
        arrange(mode == Mode.SEARCH)
        this.onMakeFolder = onMakeFolder
        this.onSaveFolder = null
        makeFolder.visibility = if (onMakeFolder != null) VISIBLE else GONE
        nameField.visibility = GONE
        clear.text = "Clear this slot"
        this.onChoose = onChoose
        this.onClear = onClear
        baseKicker = kickerText
        baseColor = color
        selected.clear()
        selecting = false
        title.text = titleText
        clear.visibility = if (mode == Mode.EDIT) VISIBLE else GONE
        search.setText("")
        refilter("")
        updateHeader()
        grid.setSelection(0)
        // Once the new list is laid out too (a data change can otherwise bring back the old scroll spot).
        grid.post { grid.setSelection(0) }

        val h = resources.displayMetrics.heightPixels
        (panel.layoutParams as LayoutParams).topMargin = (h * if (mode == Mode.SEARCH) 0.16f else 0.30f).toInt()
        panel.requestLayout()

        visibility = VISIBLE
        isOpen = true
        Motion.glide(scrim, Motion.text(), alpha = 1f)
        panel.translationY = h.toFloat()
        Motion.glide(panel, Motion.sheet(), y = 0f)

        // No keyboard until you tap the search box (it sits at the bottom, under your thumb).
    }

    private fun updateIconRow() {
        val key = currentKey ?: return
        val ov = store.iconOverride(key)
        iconRow.text = "Icon for this app: " + (if (ov < 0) "Auto" else Glyph.styleNames[ov.coerceIn(0, 3)]) + "  ·  tap to change"
    }

    /** In search, the grid sits on top and recents + the search box sit at the bottom, near your thumb. */
    private fun arrange(searchAtBottom: Boolean) {
        if (baseOrder.isEmpty()) return
        val order = if (searchAtBottom) {
            val head = baseOrder.take(2) // handle, header
            val bottom = listOf(extrasBox, recentLabel, recentBox, search)
            head + baseOrder.drop(2).filter { it !in bottom } + bottom
        } else {
            baseOrder
        }
        panel.removeAllViews()
        order.forEach { panel.addView(it) }
        search.hint = if (searchAtBottom) "tap to search apps, contacts, settings…" else "search apps…"
    }

    fun hide() {
        if (!isOpen) return
        isOpen = false
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
        Motion.glide(scrim, Motion.leave(), alpha = 0f)
        Motion.glide(panel, Motion.leave(), y = max(panel.height, dp(600)).toFloat()) {
            if (!isOpen) {
                grid.setSelection(0)
                visibility = GONE
            }
        }
    }

    fun refresh() = refilter(search.text?.toString() ?: "")

    // Swipe down anywhere on the sheet to close it (the list only gives way when it's scrolled to the top).
    private var gridAtTop = true
    private var dragStartY = 0f
    private var dragStartX = 0f
    private var draggingSheet = false
    private var dragStartTime = 0L

    private var velocity: android.view.VelocityTracker? = null

    /**
     * Watches every touch before the list gets it (the list can't steal it from here): dragging
     * down pulls the sheet away only when the list was already at the top when your finger landed
     * (or you started outside the list). Mid-list, swiping down just scrolls back up.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (!isOpen) return super.dispatchTouchEvent(ev)
        val dy = ev.rawY - dragStartY
        val dx = ev.rawX - dragStartX
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                dragStartY = ev.rawY
                dragStartX = ev.rawX
                dragStartTime = ev.eventTime
                draggingSheet = false
                gridAtTop = !grid.canScrollVertically(-1)
                velocity?.recycle()
                velocity = android.view.VelocityTracker.obtain()
                velocity?.addMovement(ev)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(ev)
                if (!draggingSheet && dy > 10f * d && dy > kotlin.math.abs(dx) * 1.3f) {
                    val loc = IntArray(2)
                    grid.getLocationOnScreen(loc)
                    val inGrid = dragStartY >= loc[1] && dragStartY <= loc[1] + grid.height
                    if (!inGrid || gridAtTop) {
                        draggingSheet = true
                        val cancel = android.view.MotionEvent.obtain(ev)
                        cancel.action = android.view.MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (draggingSheet) {
                    Motion.stop(panel)
                    Motion.stop(scrim)
                    val pull = (dy - 10f * d).coerceAtLeast(0f)
                    panel.translationY = pull
                    scrim.alpha = (1f - pull / panel.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    return true
                }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                velocity?.addMovement(ev)
                velocity?.computeCurrentVelocity(1000)
                val vy = velocity?.yVelocity ?: 0f
                velocity?.recycle()
                velocity = null
                if (draggingSheet) {
                    draggingSheet = false
                    if (dy > 100f * d || vy > 900f * d) {
                        hide()
                    } else {
                        Motion.glide(panel, Motion.sheet(), y = 0f)
                        Motion.glide(scrim, Motion.text(), alpha = 1f)
                    }
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Where the frosted look comes from: (photo, blurred photo), or null for the plain dark sheet. */
    var glassSource: (() -> Pair<android.graphics.Bitmap, android.graphics.Bitmap>?)? = null
    /** Runs a layout change with a few seconds to undo it. */
    var undoable: ((String, () -> Unit) -> Unit)? = null
    /** Holding an app: (app, opened from the app list). */
    var onAppMenu: ((AppEntry, Boolean) -> Unit)? = null

    /** Screenshots only: as if [q] had been typed. */
    internal fun debugType(q: String) { search.setText(q); search.setSelection(q.length) }

    /** Start picking several apps (to hide), beginning with [app]. */
    fun startSelecting(app: AppEntry) {
        if (mode != Mode.SEARCH) return
        selecting = true
        toggle(app)
    }

    /** Icons changed (style or picture): redraw what's showing. */
    fun refreshIcons() {
        grid.invalidateViews()
        fun walk(v: View) {
            v.invalidate()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(recentBox)
        walk(extrasBox)
    }

    private fun applyLook() {
        val src = glassSource?.invoke()
        val r = 28f * d
        panel.background = Glass.over(panel, src, r, d, corners = Glass.Corners.TOP)
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, if (src != null) 0.28f else 0.62f))
    }

    /** Edit a folder: name it and tap the apps that go in it. */
    fun showFolder(name: String, keys: List<String>, color: Int, onSave: (String, List<String>) -> Unit, onRemove: () -> Unit) {
        show(Mode.FOLDER, "FOLDER", color, "Folder", onChoose = { }, onClear = onRemove)
        onSaveFolder = onSave
        selected.clear()
        selected.addAll(keys)
        nameField.setText(if (name == "Folder") "" else name)
        nameField.visibility = VISIBLE
        title.text = "What's inside?"
        clear.text = "Remove this folder"
        clear.visibility = VISIBLE
        refresh()
        updateHeader()
    }

    private fun webSearch(q: String) {
        if (q.isBlank()) return
        val i = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(i)
        } catch (e: Exception) {
            val v = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(v) } catch (e2: Exception) { }
        }
        hide()
    }

    private fun openIntent(i: Intent) {
        try { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
        hide()
    }

    private fun extraRow(kickerText: String, label: String, color: Int, into: LinearLayout = extrasBox, onTap: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(10))
            isClickable = true
            setOnClickListener { onTap() }
        }
        row.addView(TextView(context).apply {
            text = kickerText
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.16f
            setTextColor(color)
        })
        row.addView(TextView(context).apply {
            text = label
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Retro.INK)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        into.addView(row)
    }

    /** Someone you know, with Call and Text beside them. [texting]: which of the two was asked for (it's lit), or null. */
    private fun contactRow(p: People.Person, texting: Boolean?, into: LinearLayout) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val kicker = when { p.number == null || texting == null -> "CONTACT"; texting && p.words.isNotEmpty() -> "TEXT “${p.words}”"; texting -> "TEXT"; else -> "CALL" }
        val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        extraRow(kicker, p.name, Retro.RING[0], names) {
            when {
                p.number == null || texting == null -> openIntent(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.getLookupUri(p.id, p.lookup)))
                texting -> text(p)
                else -> call(p)
            }
        }
        row.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (p.number != null) for ((label, main, act) in listOf(Triple("Call", texting == false) { call(p) }, Triple("Text", texting == true) { text(p) })) {
            row.addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                typeface = Fonts.bodyMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(16), 0, dp(16), 0)
                if (main) Lens.main(this) else Lens.plain(this)
                setOnClickListener { act() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { leftMargin = dp(8) })
        }
        into.addView(row)
    }

    /** The phone app with the number in, for you to press call. */
    private fun call(p: People.Person) = openIntent(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", p.number, null)))

    private fun text(p: People.Person) =
        openIntent(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", p.number, null)).apply { if (p.words.isNotEmpty()) putExtra("sms_body", p.words) })

    private fun startTimer(secs: Int) {
        // Chime takes it quietly (and the ring round the dot shows it); otherwise the phone's clock app.
        if (ChimeLink(context) {}.startTimer(secs)) {
            say("Timer set: ${SearchSmarts.describeSeconds(secs)}")
            hide()
            return
        }
        val i = Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
            .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, secs)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(i)
            say("Timer set: ${SearchSmarts.describeSeconds(secs)}")
        } catch (e: Exception) {
            say("No clock app could set a timer.")
        }
        hide()
    }

    // Contacts are looked up off the main thread; results only land if the search hasn't changed since.
    private val contactsWorker get() = CONTACTS_WORKER
    private var contactsGen = 0

    private val settingsShortcuts = listOf(
        Triple(listOf("wifi", "wi-fi", "internet", "network"), "Wi-Fi", Settings.ACTION_WIFI_SETTINGS),
        Triple(listOf("bluetooth", "bt", "headphones"), "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS),
        Triple(listOf("battery", "power"), "Battery", Intent.ACTION_POWER_USAGE_SUMMARY),
        Triple(listOf("display", "brightness", "screen", "dark mode"), "Display", Settings.ACTION_DISPLAY_SETTINGS),
        Triple(listOf("sound", "volume", "ringtone", "vibrate"), "Sound & vibration", Settings.ACTION_SOUND_SETTINGS),
        Triple(listOf("location", "gps"), "Location", Settings.ACTION_LOCATION_SOURCE_SETTINGS),
        Triple(listOf("storage", "space"), "Storage", Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        Triple(listOf("airplane", "flight"), "Airplane mode", Settings.ACTION_AIRPLANE_MODE_SETTINGS),
        Triple(listOf("data", "mobile", "cellular", "sim"), "Network & internet", Settings.ACTION_WIRELESS_SETTINGS),
        Triple(listOf("apps", "applications"), "Apps", Settings.ACTION_APPLICATION_SETTINGS),
        Triple(listOf("accessibility"), "Accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS),
        Triple(listOf("date", "time"), "Date & time", Settings.ACTION_DATE_SETTINGS),
        Triple(listOf("settings"), "Phone settings", Settings.ACTION_SETTINGS),
    )

    private fun buildExtras(q: String) {
        extrasBox.removeAllViews()
        command = null
        val gen = ++contactsGen
        if (mode != Mode.SEARCH || q.isBlank()) { extrasBox.visibility = GONE; return }
        val needle = q.trim().lowercase()
        SearchSmarts.timerSeconds(needle)?.let { secs ->
            extraRow("TIMER · TAP TO START", SearchSmarts.describeSeconds(secs), Retro.RING[0]) { startTimer(secs) }
        }
        SearchSmarts.convert(needle)?.let { text ->
            extraRow("CONVERT · TAP TO COPY", text, Retro.RING[2]) {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("result", text.substringAfter("= ")))
                hide()
            }
        }
        Calc.answer(q)?.let { ans ->
            extraRow("MATH · TAP TO COPY", ans.text, Retro.RING[1]) {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("result", ans.copy))
                hide()
            }
        }
        val noted = PlanWords.note(q)?.takeIf { NotesLink.there(context) }
        if (noted != null) {
            val keep = {
                val ok = NotesLink.keep(context, noted)
                hide()
                say(if (ok) "Kept in Notes" else "Notes couldn't take that.")
            }
            command = keep
            extraRow("KEEP IN NOTES", noted, Retro.RING[1]) { keep() }
        }
        val reach = PlanWords.reach(q)
        // A sum or a timer isn't a plan, nor is a web address.
        if (noted == null && !q.contains("://") && SearchSmarts.timerSeconds(needle) == null && Calc.answer(q) == null) {
            PlanWords.read(q)?.takeIf { it.said }?.let { f ->
                val add = { hide(); onPlan?.invoke(f); Unit }
                if (reach == null) command = add
                extraRow("ADD TO CALENDAR", "${f.title} · ${planWords(f)}", Retro.RING[2]) { add() }
            }
        }
        val contactsBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        // When apps match too, keep the rest short so the apps row and the box never get squeezed.
        val appsToo = filtered.isNotEmpty()
        val maxContacts = if (appsToo) 2 else 3
        if (needle.length >= 2) {
            settingsShortcuts.filter { (keys, _, _) -> keys.any { it.startsWith(needle) || needle.startsWith(it) } }.take(if (appsToo) 1 else 2).forEach { (_, label, act) ->
                extraRow("SETTINGS", label, Retro.RING[2]) { openIntent(Intent(act)) }
            }
            extrasBox.addView(contactsBox)
            val act = context as? Activity
            if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                val query = q.trim()
                contactsWorker.execute {
                    val found = if (reach == null) People.find(context, query, maxContacts) else People.reach(context, reach.second, maxContacts)
                    post {
                        if (gen != contactsGen) return@post
                        for ((i, p) in found.withIndex()) {
                            contactRow(p, reach?.first, contactsBox)
                            // "call mom", then Go: the first one that has a number.
                            if (i == 0 && reach != null && p.number != null) command = { if (reach.first) text(p) else call(p) }
                        }
                    }
                }
            } else if (act != null && !store.contactsDeclined) {
                extraRow("CONTACTS", "Search your contacts too · tap to allow", Retro.RING[0], contactsBox) {
                    act.requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
                }
            }
        }
        // Typed a web address: open it. From Chrome's menu, "Add to home screen" then brings it here as an app.
        val raw = q.trim()
        if (Regex("^(https?://)?([A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(:\\d+)?(/\\S*)?$").matches(raw)) {
            val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
            extraRow("ADD AS A WEB APP", raw, Retro.RING[0]) {
                hide()
                onAddWebApp?.invoke(url)
            }
            extraRow("OPEN WEBSITE", raw, Retro.RING[2]) {
                openIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
        extraRow("WEB", "Search the web for \u201C${q.trim()}\u201D", Retro.DIM) { webSearch(q) }
        extrasBox.visibility = VISIBLE
    }

    private fun buildRecents(q: String) {
        recentBox.removeAllViews()
        val hidden = store.hidden
        val searching = mode == Mode.SEARCH && q.isNotBlank()
        val recents = when {
            mode == Mode.SEARCH && q.isBlank() -> store.recents().mapNotNull { repo.get(it) }.filter { it.key !in hidden }.take(TOP)
            // Typing: the best app matches take this row, right above the box (Go opens the first).
            searching -> filtered.take(TOP)
            else -> emptyList()
        }
        recentLabel.text = if (searching) "APPS" else "RECENT"
        val show = recents.isNotEmpty()
        recentLabel.visibility = if (show) VISIBLE else GONE
        recentBox.visibility = if (show) VISIBLE else GONE
        // Right to left when asked: the newest recent app, or the best match while typing, sits on the right.
        val flip = store.recentsRight
        for (k in 0 until TOP) {
            val app = recents.getOrNull(if (flip) TOP - 1 - k else k)
            val cell = AppCell(context)
            if (app != null) {
                cell.bind(app, app.key in selected)
                cell.setOnClickListener { if (selecting) toggle(app) else choose(app) }
                cell.setOnLongClickListener {
                    if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    val cb = onAppMenu
                    if (cb != null) cb(app, mode == Mode.SEARCH) else { selecting = true; toggle(app) }
                    true
                }
            } else {
                cell.visibility = INVISIBLE
            }
            recentBox.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun toggle(app: AppEntry) {
        if (mode == Mode.FOLDER && app.key !in selected && selected.size >= Store.MAX_SLOTS) {
            if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
            return
        }
        if (!selected.add(app.key)) selected.remove(app.key)
        if (selected.isEmpty() && mode != Mode.HIDDEN) selecting = false
        adapter.notifyDataSetChanged()
        if (mode == Mode.SEARCH) buildRecents(search.text?.toString() ?: "")
        updateHeader()
    }

    private fun updateHeader() {
        val n = selected.size
        if (mode == Mode.FOLDER) {
            kicker.text = "FOLDER · TAP APPS TO ADD · $n OF ${Store.MAX_SLOTS}"
            kicker.setTextColor(baseColor)
            action.text = "Save"
            action.visibility = VISIBLE
            return
        }
        if (n > 0) {
            kicker.visibility = VISIBLE
            kicker.text = "$n SELECTED · TAP MORE"
            kicker.setTextColor(Retro.RING[1])
            action.text = if (mode == Mode.HIDDEN) "Unhide $n" else "Hide $n"
            action.visibility = VISIBLE
        } else {
            kicker.text = when {
                mode == Mode.HIDDEN && filtered.isEmpty() -> "NOTHING HIDDEN YET"
                mode == Mode.HIDDEN -> "TAP APPS TO SELECT · THEN UNHIDE"
                mode == Mode.SEARCH -> ""
                else -> baseKicker
            }
            kicker.setTextColor(baseColor)
            kicker.visibility = if (kicker.text.isNullOrEmpty()) GONE else VISIBLE
            action.visibility = GONE
        }
    }

    private fun applySelection() {
        if (mode == Mode.FOLDER) {
            val cb = onSaveFolder
            val name = nameField.text?.toString() ?: ""
            val keys = selected.toList()
            hide()
            cb?.invoke(name, keys)
            return
        }
        val now = store.hidden.toMutableSet()
        if (mode == Mode.HIDDEN) now.removeAll(selected) else now.addAll(selected)
        val n = selected.size
        val message = (if (mode == Mode.HIDDEN) "Unhid " else "Hid ") + (if (n == 1) "1 app" else "$n apps")
        val u = undoable
        if (u != null) u(message) { store.hidden = now } else store.hidden = now
        selected.clear()
        selecting = false
        refresh()
        updateHeader()
    }

    private fun choose(app: AppEntry) {
        val cb = onChoose
        hide()
        cb?.invoke(app)
    }

    /** Show only some apps (e.g. just web apps, to delete one). */
    private var only: ((AppEntry) -> Boolean)? = null

    private fun refilter(q: String) {
        val needle = q.trim().lowercase()
        val hidden = store.hidden
        val keep = only
        val base = when {
            keep != null -> repo.apps.filter(keep)
            mode == Mode.HIDDEN -> repo.apps.filter { it.key in hidden }
            mode == Mode.FOLDER -> repo.apps.filter { it.key !in hidden || it.key in selected }
            else -> repo.apps.filter { it.key !in hidden }
        }
        filtered = if (needle.isEmpty()) base else {
            // Fuzzy: "yts" finds YT Studio. Apps you open a lot float up among similar matches.
            val uses = if (mode == Mode.SEARCH) store.launchCounts() else emptyMap()
            base.map { it to SearchSmarts.score(it.label, needle) }
                .filter { it.second >= 0 }
                .sortedByDescending { it.second + SearchSmarts.useBonus(uses[it.first.key] ?: 0) }
                .map { it.first }
        }
        gridApps = if (mode == Mode.SEARCH && needle.isNotEmpty()) filtered.drop(TOP) else filtered
        adapter.notifyDataSetChanged()
        buildRecents(q)
        buildExtras(q)
    }

    private inner class AppAdapter : BaseAdapter() {
        override fun getCount() = gridApps.size
        override fun getItem(position: Int): Any = gridApps[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val cell = (convertView as? AppCell) ?: AppCell(context)
            val app = gridApps[position]
            cell.bind(app, app.key in selected)
            return cell
        }
    }

    companion object {
        const val REQ_CONTACTS = 42
        /** How many app matches get the row above the search box. */
        private const val TOP = 4
        /** One background thread for contact lookups, shared across restarts (not one per sheet). */
        private val CONTACTS_WORKER = java.util.concurrent.Executors.newSingleThreadExecutor()
    }

    private class AppCell(ctx: Context) : LinearLayout(ctx) {
        private val glyph = GlyphView(ctx)
        private val label = TextView(ctx)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val d = resources.displayMetrics.density
            addView(glyph, LayoutParams((56 * d).toInt(), (56 * d).toInt()))
            label.typeface = Fonts.body
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            label.setTextColor(Retro.withAlpha(Retro.INK, 0.86f))
            label.gravity = Gravity.CENTER_HORIZONTAL
            label.isSingleLine = true
            label.ellipsize = TextUtils.TruncateAt.END
            addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = (6 * d).toInt() })
        }

        fun bind(app: AppEntry, isSelected: Boolean) {
            glyph.app = app
            glyph.picked = isSelected
            label.text = app.label
            label.setTextColor(if (isSelected) Retro.RING[1] else Retro.withAlpha(Retro.INK, 0.86f))
            contentDescription = app.label
        }
    }

    private class GlyphView(ctx: Context) : View(ctx) {
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Retro.RING[1]
            strokeWidth = 3f * resources.displayMetrics.density
        }
        var app: AppEntry? = null
            set(v) { field = v; invalidate() }
        var picked = false
            set(v) { field = v; invalidate() }

        override fun onDraw(canvas: Canvas) {
            val a = app ?: return
            val dd = resources.displayMetrics.density
            val inset = if (picked) 6f * dd else 1f * dd
            val r = width / 2f - inset
            val cx = width / 2f
            val cy = height / 2f
            disc.color = Retro.withAlpha(Retro.INK, 0.09f)
            canvas.drawCircle(cx, cy, r, disc)
            edge.color = Retro.withAlpha(Retro.INK, 0.2f)
            edge.strokeWidth = 1f * dd
            canvas.drawCircle(cx, cy, r, edge)
            edge.shader = android.graphics.LinearGradient(cx - r, cy - r, cx + r * 0.5f, cy + r * 0.5f,
                intArrayOf(Retro.withAlpha(Color.WHITE, 0.6f), Color.TRANSPARENT), null, android.graphics.Shader.TileMode.CLAMP)
            edge.strokeWidth = 1.3f * dd
            canvas.drawCircle(cx, cy, r - 0.6f * dd, edge)
            edge.shader = null
            Glyph.drawInside(canvas, a, cx, cy, r, if (picked) 0.6f else 1f, Retro.RING[1], 0f)
            if (picked) canvas.drawCircle(cx, cy, width / 2f - ring.strokeWidth / 2f, ring)
            else if (a.badge) {
                // Something's waiting from it: the same small dot as on home.
                val bx = cx + r * 0.72f
                val by = cy - r * 0.72f
                disc.color = Retro.withAlpha(Retro.BG, 0.75f)
                canvas.drawCircle(bx, by, 6.6f * dd, disc)
                disc.color = Retro.RETRO_RING[0]
                canvas.drawCircle(bx, by, 5f * dd, disc)
            }
        }
    }
}

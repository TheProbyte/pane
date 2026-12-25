package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * The home screen: a clock, a dot, and a small arc of quick apps around the dot.
 * Tap a quick app to open it. Press the dot and drag: rings bloom out; slide onto one and its
 * slots fly out (the ring locks once you're past the names); let go on a slot to open it,
 * or slide back onto the dot to cancel.
 */
@SuppressLint("ViewConstructor")
class ArcView(context: Context, private val host: Host) : View(context) {

    interface Host {
        val prefs: Store
        fun slotApp(ring: Int, slot: Int): AppEntry?
        fun quickApp(index: Int): AppEntry?
        fun openApp(app: AppEntry, bounds: Rect)
        fun pickForSlot(ring: Int, slot: Int, editing: Boolean)
        fun pickForQuick(index: Int, editing: Boolean)
        fun openSearch()
        /** Swipe right from the home screen: the calendar page follows your finger ([start] on the first move). */
        fun calendarDrag(dx: Float, start: Boolean, fromX: Float)
        fun calendarRelease(vx: Float)
        /** Editing home widgets: one was picked (-1: none), one is being dragged, or the layout changed. */
        fun widgetSelected(id: Int)
        fun widgetDragging(on: Boolean)
        fun widgetsChanged()
        /** The piece being worked on is here now (the bar keeps out of its way). */
        fun widgetBox(r: RectF?)
        /** A piece was removed (offer to undo). */
        fun widgetRemoved(p: HomeWidgets.Piece, index: Int)
        /** Offer to put the home widget layout back to [before] (after joining pills). */
        fun widgetUndo(message: String, before: String)
        fun openBattery()
        /** A home piece's button: "torch", "dnd", "wifi", "volume", "steps". */
        fun pieceAction(action: String)
        /** Where the real Android widgets go now. */
        fun appWidgets(spots: List<WidgetLayer.Spot>)
        /** From the home hold menu: "look", "widgets", "photo", "settings", or "toggled:night|weather|lock". */
        fun homeAction(key: String)
        /** The countdown you've pinned (soonest first), or null. */
        fun countdown(): Countdowns.Line?
        /** Tapping the countdown: the calendar, on that day. */
        fun openCountdown(day: java.time.LocalDate)
        fun openSettings()
        fun backdropBitmap(): Bitmap?
        fun backdropBlurred(): Bitmap?
        val glance: Glance
        val glucose: Glucose
        /** Chime's timers, for the ring round the dot. */
        val chime: ChimeLink
        /** Swipe left: the scratchpad follows the finger in, as the calendar does from the other side. */
        fun scratchDrag(dx: Float, start: Boolean, fromX: Float)
        fun scratchRelease(vx: Float)
        /** A timer cancelled: the pill, with Undo. */
        fun timerCancelled(t: ChimeLink.T)
        /** A timer paused or started again from the dot ([t] as it was before). */
        fun timerToggled(t: ChimeLink.T)
        fun openGlucoseApp()
        /** Today's Daily Portrait status, and opening its camera. */
        fun portraitToday(): DailyPortrait.Today?
        fun openPortrait()
        fun slotFolder(ring: Int, slot: Int): FolderInfo?
        fun editFolder(ring: Int, slot: Int)
        fun expandShade()
        fun lockScreen()
        fun openClock()
        fun openCalendar()
        fun openWeather()
        fun openPlayer()
        fun openAppInfo(app: AppEntry)
        fun clearQuick(index: Int)
        fun clearSlot(ring: Int, slot: Int)
        /** Steps this app's icon style (Auto → Themed → … ) and returns the new label. */
        fun cycleIconStyle(app: AppEntry): String
        /** The icon menu for [app]: its style, or a picture of your own. */
        fun iconMenu(app: AppEntry)
        fun iconStyleLabel(app: AppEntry): String
        /** The app you were in most recently (for double-tapping the dot). */
        fun lastApp(): AppEntry?
        /** The color [app] starts on, so the open animation can end on it. */
        fun appBackground(app: AppEntry): Int
        /** The system wallpaper is an exact copy of the home background, so it can show through. */
        val wallpaperIsBackdrop: Boolean
        /** A short message at the bottom of the screen. */
        fun notice(text: String)
        /** Opens today's verse in the Bible app (or bible.com). */
        fun openVerse()
        fun openCamera()
        /** Fetch fresh weather (for the forecast card) if what we have is old. */
        fun refreshWeatherIfOld()
        fun deleteWebApp(app: AppEntry)
        /** What an app offers when it's held (its own shortcuts), its label, picture and how to open it. */
        fun appShortcuts(app: AppEntry): List<AppShortcut>
        fun removable(app: AppEntry): Boolean
        fun uninstall(app: AppEntry)
        /** What the hold menu can switch right now: "next", "sets", "profiles". */
        fun menuExtras(): Set<String>
    }

    class AppShortcut(val label: String, val icon: android.graphics.drawable.Drawable?, val open: () -> Unit)
    class FolderInfo(val id: Int, val name: String, val apps: List<AppEntry>)

    private val d = resources.displayMetrics.density
    private val maxRings = Store.MAX_RINGS
    private val maxSlots = Store.MAX_SLOTS

    // Settings (refreshed by applySettings)
    private var rings = 3
    private var slots = 5
    private var quickN = 5
    private var speed = 1f
    private var catRadius = 150f * d
    private var slotRadius = 272f * d
    private val quickRadius = 100f * d
    private val slotR0 = 28f * d
    private val quickR0 = 24f * d
    private val cancelR = 52f * d

    // Geometry (px). Rings fan from the dot toward the middle of the screen,
    // tilted up or down when needed so everything stays on screen.
    private var ax = 0f
    private var ay = 0f
    private var side = 1f // 1 = rings fan left (dot on right half), -1 = fan right
    private var tilt = 0f
    private val edgeInset = 12f * d

    private fun catSpan() = when (rings) { 3 -> 45f; 4 -> 54f; else -> 60f }
    private fun catAngle(i: Int) = catSpan() - 2f * catSpan() * i / (rings - 1)
    private fun slotSpan() = 64f + 4f * (slots - 5)
    private fun slotAngle(j: Int) = slotSpan() - 2f * slotSpan() * j / (slots - 1)
    private fun quickAngle(i: Int) = if (quickN <= 1) 0f else { val s = if (quickN == 3) 50f else 72f; s - 2f * s * i / (quickN - 1) }

    // A snapshot of settings and placed apps, refreshed only when something changes (Store.version),
    // so drawing a frame never goes back to the saved settings.
    private var snapVer = -1
    private var sRingStyle = 0
    private var sBackdrop = 0
    private var sHoldBlur = 1
    private var sTextShade = 0
    private var sClockBehind = true
    private var sWeatherGlass = true
    private var sRainStyle = WeatherGlass.Style()
    private var sHomeLayout = 0
    private var sShadeOpacity = 0.35f

    /** The live look editor is open: always paint our own copy of the photo so every change shows at once. */
    var previewLook = false
        set(v) { field = v; invalidate() }
    /** Weather to show while editing: -1 the real weather, 0 drizzle, 1 rain, 2 storm, 3 fog, 4 sunset. */
    var previewWeather = -1
        set(v) { field = v; invalidate() }
    /** A few seconds of rain after you turn rain on from the hold menu, so you can see it's on (-1: none). */
    private var demoWeather = -1
    private val rainDemoEnd = Runnable { demoWeather = -1; invalidate() }

    // ---------------------------------------------------------------- Develop
    /** When this morning's develop began (0: not developing). */
    private var developAt = 0L
    private val developPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * The first unlock of the morning: home arrives like a Polaroid. Milky and soft at first, then
     * warm, then sharp, with one light leak drifting across.
     */
    fun develop() {
        if (width == 0 || height == 0) return
        developAt = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun drawDevelop(c: Canvas, now: Long): Boolean {
        if (developAt == 0L) return false
        val t = ((now - developAt) / DEVELOP_MS.toFloat()).coerceAtLeast(0f)
        if (t >= 1f) {
            developAt = 0L
            setRenderEffect(null)
            return false
        }
        // Soft focus that sharpens (everything Pane draws: the pieces, the dot, the photo when it's ours).
        val blur = 26f * d * (1f - smooth(0.05f, 0.75f, t))
        setRenderEffect(if (blur > 0.5f && !HomeBackdrop.soft) android.graphics.RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP) else null)
        val w = width.toFloat()
        val h = height.toFloat()
        // The milky cream of a fresh print.
        val milk = 1f - smooth(0f, 0.6f, t)
        if (milk > 0.003f) {
            developPaint.shader = null
            developPaint.color = Color.argb((235 * milk).toInt(), 238, 230, 214)
            c.drawRect(0f, 0f, w, h, developPaint)
        }
        // Then a warm cast that cools away.
        val warm = smooth(0.1f, 0.4f, t) * (1f - smooth(0.45f, 1f, t))
        if (warm > 0.003f) {
            developPaint.shader = null
            developPaint.color = Color.argb((70 * warm).toInt(), 232, 146, 72)
            c.drawRect(0f, 0f, w, h, developPaint)
        }
        // One light leak, drifting in from the edge.
        val leak = smooth(0.15f, 0.45f, t) * (1f - smooth(0.55f, 0.95f, t))
        if (leak > 0.003f) {
            val x = -0.4f * w + 1.6f * w * smooth(0.1f, 1f, t)
            developPaint.shader = android.graphics.LinearGradient(x - 0.45f * w, 0f, x + 0.45f * w, h * 0.35f,
                intArrayOf(Color.TRANSPARENT, Color.argb((150 * leak).toInt(), 255, 112, 52), Color.argb((90 * leak).toInt(), 255, 190, 110), Color.TRANSPARENT),
                floatArrayOf(0f, 0.42f, 0.6f, 1f), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, developPaint)
            developPaint.shader = null
        }
        return true
    }

    /** Held on a real Android widget: the home menu opens there, like holding the home screen. */
    fun openHomeMenuAt(x: Float, y: Float) {
        if (placing || editingWidgets || homeMenu.isOpen) return
        buzz(LONG)
        homeMenu.open(x, y)
    }

    /** A layout was put back (undo): its pieces start fresh. */
    fun forgetPieces() { pieces.forget(); invalidate() }

    /** Closes the home menu (Pane went to the background). */
    /** Where the dot is. */
    fun dotX() = ax
    fun dotY() = ay

    /** Nothing's being held, opened or arranged: home may change underneath. */
    val resting get() = !dragging && !menuOpen && folder == null && !homeMenu.isOpen && !editingWidgets && !placing && !revealing &&
        !gCardOpen && !mCardOpen && !wCardOpen && !bCardOpen

    /** For the tour: what's going on here, "" when it's just home. */
    val busyWith: String get() = when { dragging -> "dot"; homeMenu.isOpen -> "menu"; resting -> ""; else -> "other" }

    fun closeHomeMenu() { if (homeMenu.isOpen) homeMenu.close() }

    /** Shows rain for a moment (rain on the glass then follows the real weather). */
    fun showRainBriefly() {
        demoWeather = 1
        removeCallbacks(rainDemoEnd)
        postDelayed(rainDemoEnd, 6500L)
        invalidate()
    }
    /** A slider is being dragged: skip slow rebuilds (the subject cut-out) until it's let go. */
    var liveAdjusting = false
        set(v) { field = v; if (!v) invalidate() }
    private var snapshotting = false
    private var sOpenAnim = 0
    private var sQuickSets = 1
    private var sLock = false
    private var sIconFit = 0
    private var sHaptics = 1
    private var sRipple = false
    private var sDoubleTapLock = true
    private var sDoubleTapDot = true
    private var sSwipeDown = true
    private var sShowWeather = true
    private var sShowBattery = true
    private var sShowMusic = true
    private var sAnyFilled = false
    private var sVerse: String? = null
    private var sGlucoseOn = false
    private var sLow = 70
    private var sHigh = 180
    private var sVerseRef: String? = null
    private val sNames = Array(maxRings) { "" }
    private val sSlot = Array(maxRings) { arrayOfNulls<AppEntry>(maxSlots) }
    private val sFolder = Array(maxRings) { arrayOfNulls<FolderInfo>(maxSlots) }
    private val sQuick = arrayOfNulls<AppEntry>(Store.MAX_QUICK)

    /** Apps were reloaded (or something else changed outside Settings): re-read everything. */
    fun dataChanged() {
        snapVer = -1
        timeKey = -1L
        invalidate()
    }

    private fun sync() {
        val p = host.prefs
        if (p.version == snapVer) return
        snapVer = p.version
        sRingStyle = p.ringStyle
        sBackdrop = p.backdrop
        sHoldBlur = p.holdBlur
        sTextShade = p.textShade
        sClockBehind = p.clockBehind
        sWeatherGlass = p.weatherGlass
        sRainStyle = WeatherGlass.Style.from(p)
        sHomeLayout = p.homeLayout
        sShadeOpacity = p.shadeOpacity.coerceIn(0, 90) / 100f
        sOpenAnim = p.openAnim
        sQuickSets = p.quickSets
        sLock = p.lockLayout
        sIconFit = p.iconFit
        sHaptics = p.haptics
        sRipple = p.hapticRipple
        sDoubleTapLock = p.doubleTapLock
        sDoubleTapDot = p.doubleTapDot
        sSwipeDown = p.swipeDownShade
        sScratch = p.scratchOn
        if (sFilm != p.filmStock) { sFilm = p.filmStock; filmAt = 0L }
        sShowWeather = p.showWeather
        sShowBattery = p.showBattery
        sShowMusic = p.showMusic
        sAnyFilled = p.anySlotFilled()
        sGlucoseOn = (p.dexcomUser != null && p.dexcomPass != null) || p.glucoseFromBug
        gSpan = p.glucoseSpan
        sLow = p.glucoseLow
        sHigh = p.glucoseHigh
        if (p.verseMode != 0 && p.verseFor == p.verseMode) {
            sVerse = p.verseText
            sVerseRef = p.verseRef?.uppercase()
        } else {
            sVerse = null
            sVerseRef = null
        }
        for (r in 0 until maxRings) {
            sNames[r] = p.name(r)
            for (j in 0 until maxSlots) {
                val f = host.slotFolder(r, j)
                sFolder[r][j] = f
                sSlot[r][j] = if (f == null) host.slotApp(r, j) else null
            }
        }
        for (i in 0 until Store.MAX_QUICK) sQuick[i] = host.quickApp(i)
    }

    private fun slotAppAt(r: Int, j: Int): AppEntry? = sSlot[r][j]
    private fun folderAt(r: Int, j: Int): FolderInfo? = sFolder[r][j]
    private fun quickAppAt(i: Int): AppEntry? = sQuick[i]

    // Points on the arcs, worked out once whenever the dot moves or the layout changes.
    private val catPts = Array(maxRings) { PointF() }
    private val slotPts = Array(maxSlots) { PointF() }
    private val quickPts = Array(Store.MAX_QUICK) { PointF() }
    private val tmpPt = PointF()

    private fun updateGeom() {
        for (i in 0 until rings) ptTo(catPts[i], catRadius, catAngle(i))
        for (j in 0 until slots) ptTo(slotPts[j], slotRadius, slotAngle(j))
        for (i in 0 until quickN) ptTo(quickPts[i], quickRadius, quickAngle(i))
        sweepShader = null
    }

    // Springs
    private val bloom = Spring(0f, 300f, 0.7f)
    private val topFade = Spring(0f, 360f, 0.85f)
    private val press = Spring(0f, 500f, 0.5f)
    private val quickVis = Spring(1f, 320f, 0.75f)
    private val quickPressS = Array(Store.MAX_QUICK) { Spring(0f, 600f, 0.5f) }
    // Hold-an-app menu (frosted glass bubble)
    private class AppMenu(val app: AppEntry, val quick: Int, val ring: Int, val slot: Int, val x: Float, val y: Float)
    private var menu: AppMenu? = null
    private var menuOpen = false
    private val menuP = Spring(0f, 420f, 0.72f)
    private val menuRect = RectF()
    private val menuLabels = ArrayList<String>()
    private val menuActions = ArrayList<() -> Unit>()
    /** The app's own shortcuts come first, each with its picture (null further down, for Pane's rows). */
    private val menuPics = ArrayList<android.graphics.drawable.Drawable?>()
    private var menuDown = -1
    private val menuRowH get() = 50f * d
    private val menuHeadH get() = 36f * d
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lensPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val lensFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
        setSaturation(0.8f)
        postConcat(android.graphics.ColorMatrix(floatArrayOf(
            0.5f, 0f, 0f, 0f, 14f,
            0f, 0.5f, 0f, 0f, 12f,
            0f, 0f, 0.5f, 0f, 10f,
            0f, 0f, 0f, 1f, 0f,
        )))
    })
    private var qDragging = false
    private var swallow = false
    private var qStartRot = 0f
    private var qStartTarget = 0

    // Revolver: the quick arc spins half a turn around the dot to swap between two sets.
    private val quickRot = Spring(0f, 150f, 0.78f)
    private var quickRotTarget = 0
    private var qSwipe = false
    private var qDownX = 0f
    private var qDownY = 0f
    private fun quickPage() = Math.floorMod(quickRotTarget, 2).coerceAtMost(sQuickSets - 1)
    private fun quickIndex(i: Int) = quickPage() * 5 + i
    private val catP = Array(maxRings) { Spring(0f, 340f, 0.62f) }
    private val catHi = Array(maxRings) { Spring(0f, 520f, 0.55f) }
    private val slotP = Array(maxRings) { Array(maxSlots) { Spring(0f, 320f, 0.58f) } }
    private val slotSel = Array(maxRings) { Array(maxSlots) { Spring(0f, 420f, 0.38f) } }
    private val selSince = Array(maxRings) { LongArray(maxSlots) }
    private var frameNow = 0L
    private val revealFade = Spring(0f, 200f, 1f)
    // Coming home: the quick apps pop out of the glass one after another.
    private val arriveS = Array(5) { Spring(1f, 430f, 0.52f) }
    private val puckArrive = Spring(1f, 380f, 0.5f)
    private val topArrive = Spring(1f, 240f, 1f)
    // Folder apps rise out of the glass like ring slots do.
    private val folderRise = Array(maxSlots) { Spring(0f, 320f, 0.58f) }
    // One sweep of light across the glass band as it blooms.
    private var sweepStart = 0L
    private var sweepShader: android.graphics.SweepGradient? = null
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sweepM = android.graphics.Matrix()
    // Soft ticks as each bubble rises, cancelled when you switch rings.
    private val tickHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // Double-tap the dot: back to the last app.
    private var dragStartTime = 0L
    private var lastDotTap = 0L
    // Hold the glucose: a three-hour graph on a glass card.
    private var gCardOpen = false
    private val gCardP = Spring(0f, 380f, 0.8f)
    private val gCardRect = RectF()
    /** How far back the card looks (3, 6 or 24 hours), on its way there while it switches, and its three pills. */
    private var gSpan = 3
    private val gSpanP = Spring(3f, 190f, 0.92f)
    private val gPills = Array(3) { RectF() }
    private var glucoseHold = false
    private var urgentPhase0 = 0L

    // Moving the dot (from Settings)
    private var placing = false
    private var placingGrab = false
    private val doneRect = RectF()

    // Drag state
    private var dragging = false
    private var fx = 0f
    private var fy = 0f
    private var fingerDist = 0f
    private var movedOut = false
    /**
     * Once your finger has gone out toward a ring, that ring is yours until you come all the way back
     * to the dot: sliding straight down from the top ring to a low app no longer grabs the middle ring.
     */
    private var catLocked = false
    private var cat = -1
    private var slot = -1
    private var armSearch = false
    private var editArmed = false
    private var lastFrame = 0L

    // An open folder (let go on a folder slot): its apps sit on the slot arc; tap one to open.
    private var folder: FolderInfo? = null
    private var folderRing = 0
    private var folderSlot = 0
    private val folderP = Spring(0f, 320f, 0.7f)
    private var folderDown = -1
    // Spring-loaded: hold a folder slot for a moment mid-drag and it opens under your thumb;
    // keep sliding to pick one of its apps and let go to open it.
    private var folderInDrag = false
    private var folderSel = -1
    private val folderSelS = Array(maxSlots) { Spring(0f, 420f, 0.38f) }
    private val folderSelSince = LongArray(maxSlots)
    private val folderEditRect = RectF()
    private var folderEditDown = false
    private val folderRunnable = Runnable {
        if (dragging && !folderInDrag && cat >= 0 && slot >= 0) {
            val f = folderAt(cat, slot)
            if (f != null && f.apps.isNotEmpty()) openFolderInDrag(f, cat, slot)
        }
    }
    // Hold the music line: a glass card with the track and play/pause/skip.
    private var mCardOpen = false
    private val mCardP = Spring(0f, 380f, 0.8f)
    private val mCardRect = RectF()
    private val mButtons = Array(3) { RectF() }
    private var mDown = -1
    private var musicHold = false
    // Hold the weather: the next 12 hours on a glass card.
    private var wCardOpen = false
    private val wCardP = Spring(0f, 380f, 0.8f)
    private val wCardRect = RectF()
    private var wCardTop = 0f
    private var wCardPivot = 0f
    private var weatherHold = false
    // Hold the battery: how long until it's full, or since it came off the charger and about how long is left.
    private var bCardOpen = false
    private val bCardP = Spring(0f, 380f, 0.8f)
    private val bCardRect = RectF()
    private var bCardTop = 0f
    private var bCardPivot = 0f
    private var batteryHold = false
    private val batteryRect = RectF()
    private var sScratch = true
    private var scDragging = false
    private var scStartX = 0f
    private var sFilm = true
    // The music card's scrub line: drag along it to move through the track.
    private var mScrub = false
    private var mScrubFrac = 0f
    private val mBarRect = RectF()
    // A Chime timer as a ring round the dot, its time inside the dot; tap the dot to pause or go on.
    private var timerShown = false
    private var timerRinging = false
    private val timerTap = Runnable { tapTimer() }
    // Flick down from the dot: camera.
    private var armCamera = false

    // Glance tap targets (set while drawing)
    private val clockRect = RectF()
    private val dateRect = RectF()
    private val weatherRect = RectF()
    private val musicRect = RectF()
    private val glucoseRect = RectF()
    private val verseRect = RectF()
    private val countdownRect = RectF()
    private var countdownDay: java.time.LocalDate? = null
    private val cdArc = RectF()
    // Today's verse, laid out once (rebuilt only when the text, width or font changes).
    private val versePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var verseLayout: android.text.StaticLayout? = null
    private var verseLaidOut = ""
    private var verseLaidW = 0
    private var verseFace: android.graphics.Typeface? = null
    private val tetherDrop = android.graphics.Path()
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var bgDownTime = 0L
    private var bgTapCandidate = false
    private var bgSwiped = false
    private var bgTracking = false

    // Glass rings over a photo
    private var glassSrc: Bitmap? = null
    private var glassShader: BitmapShader? = null
    private var glassW = 0
    private var glassH = 0
    private val glassFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassDiscFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
        setSaturation(0.55f)
        // Darken a little, then lift everything toward cream: frosted rather than smoked.
        postConcat(android.graphics.ColorMatrix(floatArrayOf(
            0.74f, 0f, 0f, 0f, 26f,
            0f, 0.74f, 0f, 0f, 23f,
            0f, 0f, 0.74f, 0f, 19f,
            0f, 0f, 0f, 1f, 0f,
        )))
    })
    private val frostGrain = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Fine grain plus a cream veil over glass, so it reads as frosted. */
    private inline fun frost(draw: (Paint) -> Unit, a: Float) {
        ensureGrain()
        frostGrain.shader = grainPaint.shader
        frostGrain.alpha = (40 * a).toInt().coerceIn(0, 255)
        draw(frostGrain)
        fill.color = Retro.withAlpha(Retro.INK, 0.08f * a)
        draw(fill)
    }
    private val tether = android.graphics.Path()
    private val printPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val printOval = RectF()
    private val dragX = Spring(0f, 650f, 0.78f)
    private val dragY = Spring(0f, 650f, 0.78f)
    private var glassSmall: Bitmap? = null
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glassFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
        setSaturation(0.45f)
        postConcat(android.graphics.ColorMatrix().apply { setScale(0.58f, 0.58f, 0.58f, 1f) })
    })

    // Quick-app press state
    private var quickDown = -1
    private var quickDownX = 0f
    private var quickDownY = 0f

    // Reveal (open) animation
    private var revealing = false
    private var revealStart = 0L
    private var revealLaunched = false
    private var revealApp: AppEntry? = null
    private var revealColor = Retro.RING[0]
    private var revealX = 0f
    private var revealY = 0f

    // Long presses
    private val editRunnable = Runnable {
        if (dragging && cat >= 0 && slot >= 0 && !sLock &&
            (slotAppAt(cat, slot) != null || folderAt(cat, slot) != null)) {
            editArmed = true
            buzz(LONG)
            invalidate()
        }
    }
    private val lockedRunnable = Runnable {
        if (dragging && cat >= 0 && slot >= 0) {
            buzz(LONG)
            host.notice("Layout is locked. Turn off Lock layout in Settings to change apps.")
        }
    }
    private val quickLongRunnable = Runnable {
        val i = quickDown
        if (i >= 0 && sLock) {
            // Layout locked: holding can't change anything, but say so instead of doing nothing.
            buzz(LONG)
            host.notice("Layout is locked. Turn off Lock layout in Settings to change apps.")
        } else if (i >= 0) {
            quickDown = -1
            quickPressS[i].to(0f)
            buzz(LONG)
            val app = quickAppAt(quickIndex(i))
            if (app != null) {
                val p = quickPt(i)
                openMenu(AppMenu(app, quickIndex(i), -1, -1, p.x, p.y))
            } else {
                host.pickForQuick(quickIndex(i), false)
            }
            invalidate()
        }
    }
    private var bgDownX = 0f
    private var calDragging = false
    private var calStartX = 0f
    private var calLastX = 0f
    private var calLastT = 0L
    private var calVx = 0f
    private var bgDownY = 0f
    private var bgPressing = false
    private val bgRunnable = Runnable {
        if (bgPressing) {
            bgPressing = false
            bgTapCandidate = false
            buzz(LONG)
            when {
                glucoseHold -> openGlucoseCard()
                musicHold -> openMusicCard()
                weatherHold -> openWeatherCard()
                batteryHold -> openBatteryCard()
                else -> {
                    // The home menu springs out of your finger; keep holding and slide to pick.
                    bgTracking = false
                    homeMenu.open(bgDownX, bgDownY)
                }
            }
        }
    }

    // Paints
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        pathEffect = DashPathEffect(floatArrayOf(4f * d, 4f * d), 0f)
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val grainPaint = Paint()
    private var grainReady = false
    private val clockPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 88f * d }
    // Numbers that change in place (the battery, glucose, a song's time) keep their width: tabular figures.
    private val datePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f * d; fontFeatureSettings = "tnum" }
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * d; letterSpacing = 0.16f; fontFeatureSettings = "tnum" }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 58f * d }
    private val catPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 28f * d; textAlign = Paint.Align.CENTER }
    private val revealPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 56f * d; textAlign = Paint.Align.CENTER }
    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)

    init {
        isHapticFeedbackEnabled = true
        sync()
        applySettings()
    }

    /** Re-reads fonts, sizes, counts and the dot's spot from Settings. */
    fun applySettings() {
        val p = host.prefs
        rings = p.ringCount
        slots = p.slotCount
        quickN = p.quickCount
        speed = when (p.animSpeed) { 0 -> 0.72f; 2 -> 1.4f; 3 -> 2f; else -> 1f }
        Motion.speed = speed
        val scale = when (p.ringSize) { 0 -> 0.86f; 2 -> 1.12f; else -> 1f }
        catRadius = 150f * d * scale
        slotRadius = 272f * d * scale
        clockPaint.typeface = Fonts.clock(p.clockFont)
        clockPaint.textSize = (if (p.clockFont == 3 || p.clockFont == 1) 76f else 88f) * d
        labelPaint.typeface = Fonts.display
        catPaint.typeface = Fonts.display
        revealPaint.typeface = Fonts.display
        datePaint.typeface = Fonts.body
        hintPaint.typeface = Fonts.bodyMedium
        timeKey = -1L
        loadAnchor()
        updateGeom()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = loadAnchor()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateScreenGeom()
    }

    private fun loadAnchor() {
        if (width == 0) return
        val fxs = host.prefs.anchorX
        ax = when {
            fxs == -1f -> width - edgeInset
            fxs < 0f -> edgeInset
            else -> (fxs * width).coerceIn(edgeInset, width - edgeInset)
        }
        side = if (ax >= width / 2f) 1f else -1f
        ay = (host.prefs.anchorY * height).coerceIn(minY(), maxY())
        tilt = bestTilt()
        updateGeom()
        invalidate()
    }

    private fun minY() = height * 0.22f
    private fun maxY() = height - 70f * d

    private fun pt(r: Float, deg: Float, t: Float = tilt): PointF = ptTo(PointF(), r, deg, t)

    private fun ptTo(out: PointF, r: Float, deg: Float, t: Float = tilt): PointF {
        val a = Math.toRadians((deg + t).toDouble())
        out.set(ax - side * r * cos(a).toFloat(), ay - r * sin(a).toFloat())
        return out
    }

    private fun catPt(i: Int) = catPts[i]
    private fun slotPt(j: Int) = slotPts[j]
    private fun quickPt(i: Int) = quickPts[i]

    /** Smallest tilt (degrees) that keeps every slot, ring name and quick app on screen. */
    private fun bestTilt(): Float {
        val top = 40f * d
        val bottom = height - 40f * d
        val pad = 30f * d
        var best = 0f
        var bestOver = Float.MAX_VALUE
        for (k in 0..140) {
            val t = if (k % 2 == 0) k / 2f else -(k + 1) / 2f // 0, -1, 1, -2, 2, ...
            var over = 0f
            fun check(r: Float, deg: Float) {
                val p = pt(r, deg, t)
                over += max(0f, top - (p.y - pad)) + max(0f, (p.y + pad) - bottom)
                over += max(0f, pad - p.x) + max(0f, p.x + pad - width)
            }
            for (j in 0 until slots) check(slotRadius, slotAngle(j))
            for (i in 0 until rings) check(catRadius, catAngle(i))
            for (i in 0 until quickN) check(quickRadius, quickAngle(i))
            if (over < 0.5f) return t
            if (over < bestOver) { bestOver = over; best = t }
        }
        return best
    }

    /** The finger's angle in the fan's own frame (0 = straight toward the middle, + = up). */
    private fun fanAngle(x: Float, y: Float): Float {
        val dx = side * (ax - x)
        val dy = ay - y
        return Math.toDegrees(atan2(dy, dx).toDouble()).toFloat() - tilt
    }

    private fun nearestCat(ang: Float): Int {
        val gap = if (rings > 1) 2f * catSpan() / (rings - 1) else 90f
        var best = -1
        var bestD = Float.MAX_VALUE
        for (i in 0 until rings) {
            val dd = abs(ang - catAngle(i))
            if (dd < bestD) { bestD = dd; best = i }
        }
        return if (bestD <= max(22f, gap / 2f + 6f)) best else -1
    }

    private fun nearestSlot(ang: Float): Int {
        val gap = 2f * slotSpan() / (slots - 1)
        var best = -1
        var bestD = Float.MAX_VALUE
        for (j in 0 until slots) {
            val dd = abs(ang - slotAngle(j))
            if (dd < bestD) { bestD = dd; best = j }
        }
        return if (bestD <= gap / 2f + 8f) best else -1
    }

    // ---------------------------------------------------------------- haptics

    private fun buzz(kind: Int) {
        when (sHaptics) {
            0 -> return
            2 -> {
                val effect = when (kind) {
                    SOFT -> VibrationEffect.EFFECT_TICK
                    TICK -> VibrationEffect.EFFECT_CLICK
                    LONG -> VibrationEffect.EFFECT_HEAVY_CLICK
                    else -> VibrationEffect.EFFECT_DOUBLE_CLICK
                }
                try { vibrator?.vibrate(VibrationEffect.createPredefined(effect)) } catch (e: Exception) { }
            }
            else -> {
                val c = when (kind) {
                    SOFT -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    TICK -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
                    LONG -> HapticFeedbackConstants.LONG_PRESS
                    else -> HapticFeedbackConstants.CONFIRM
                }
                performHapticFeedback(c)
            }
        }
    }

    // ---------------------------------------------------------------- touch

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        sync()
        if (placing) { onPlacingTouch(e); return true }
        if (editingWidgets) { editor.onTouch(e); return true }
        if (homeMenu.onTouch(e)) return true
        if (gCardOpen) {
            // A pill looks further back (or less); any other touch closes the glucose card, and does nothing else.
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                val i = gPills.indexOfFirst { e.x >= it.left - 4f * d && e.x <= it.right + 4f * d && e.y >= it.top - 8f * d && e.y <= it.bottom + 8f * d }
                if (i < 0) { closeGlucoseCard(); swallow = true }
                else if (G_SPANS[i] != gSpan) {
                    buzz(TICK)
                    gSpan = G_SPANS[i]
                    host.prefs.glucoseSpan = gSpan
                    gSpanP.to(gSpan.toFloat())
                    host.glucose.lookBack(gSpan)
                    invalidate()
                }
            }
            return true
        }
        if (mCardOpen) { onMusicTouch(e); return true }
        if (wCardOpen) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { closeWeatherCard(); swallow = true }
            return true
        }
        if (bCardOpen) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { closeBatteryCard(); swallow = true }
            return true
        }

        if (swallow) {
            // The rest of a tap that only closed the app menu: ignore it entirely.
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallow = false
            return true
        }
        if (menuOpen) { onMenuTouch(e); return true }
        if (folder != null && !folderInDrag) { onFolderTouch(e, now); return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A new touch: forget anything left over from one that ended early (a card opening, etc.).
                bgTracking = false
                bgSwiped = false
                qDragging = false
                if (revealing) return true
                if (hypot(e.x - ax, e.y - ay) < cancelR + 6f * d) {
                    if (sDoubleTapDot && now - lastDotTap < 330L) {
                        // Second tap on the dot: jump back to the last app.
                        lastDotTap = 0L
                        removeCallbacks(timerTap)
                        swallow = true
                        openLastApp(now)
                        return true
                    }
                    startDrag(e.x, e.y, now)
                    return true
                }
                val qd = hypot(e.x - ax, e.y - ay)
                val inQuickZone = quickN > 0 && qd < quickRadius + 44f * d
                if (inQuickZone) {
                    qSwipe = true
                    qDownX = e.x
                    qDownY = e.y
                }
                val qi = quickHit(e.x, e.y)
                if (qi >= 0) {
                    quickDown = qi
                    quickDownX = e.x
                    quickDownY = e.y
                    quickPressS[qi].to(1f)
                    postDelayed(quickLongRunnable, 550L)
                    invalidate()
                    return true
                }
                if (inQuickZone) {
                    // Between the quick apps: holding still opens the home menu (a swipe turns the arc).
                    bgPressing = true
                    bgTapCandidate = false
                    bgDownX = e.x
                    bgDownY = e.y
                    bgDownTime = now
                    glucoseHold = false; musicHold = false; weatherHold = false; batteryHold = false
                    postDelayed(bgRunnable, 600L)
                    return true
                }
                bgPressing = true
                bgTapCandidate = true
                bgSwiped = false
                bgTracking = true
                bgDownX = e.x
                bgDownY = e.y
                bgDownTime = now
                // Holding the glucose opens its graph (sooner than Settings would).
                glucoseHold = sGlucoseOn && topFade.value < 0.05f && glucoseRect.contains(e.x, e.y)
                musicHold = !glucoseHold && topFade.value < 0.05f && musicRect.contains(e.x, e.y) && host.glance.hasPlayer
                weatherHold = !glucoseHold && !musicHold && topFade.value < 0.05f && weatherRect.contains(e.x, e.y)
                batteryHold = !glucoseHold && !musicHold && !weatherHold && topFade.value < 0.05f && batteryRect.contains(e.x, e.y)
                postDelayed(bgRunnable, if (glucoseHold || musicHold || weatherHold || batteryHold) 420L else 600L)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // A hold between the quick apps gives way as soon as you move.
                if (bgPressing && !bgTracking && hypot(e.x - bgDownX, e.y - bgDownY) > 12f * d) cancelBg()
                if (bgTracking) {
                    val dx = e.x - bgDownX
                    val dy = e.y - bgDownY
                    if (hypot(dx, dy) > 12f * d) { cancelBg(); bgTapCandidate = false }
                    if (calDragging) {
                        val t = SystemClock.uptimeMillis()
                        if (t > calLastT) calVx = (e.x - calLastX) / ((t - calLastT) / 1000f) * 0.6f + calVx * 0.4f
                        calLastX = e.x
                        calLastT = t
                        host.calendarDrag(max(0f, e.x - calStartX), false, 0f)
                        return true
                    }
                    if (!bgSwiped && dx > 22f * d && dx > abs(dy) * 1.4f) {
                        // Swipe right: the month calendar slides in with your finger.
                        bgSwiped = true
                        calDragging = true
                        calStartX = e.x
                        calLastX = e.x
                        calLastT = SystemClock.uptimeMillis()
                        calVx = 0f
                        host.calendarDrag(0f, true, e.x)
                        return true
                    }
                    if (scDragging) {
                        val t = SystemClock.uptimeMillis()
                        if (t > calLastT) calVx = (e.x - calLastX) / ((t - calLastT) / 1000f) * 0.6f + calVx * 0.4f
                        calLastX = e.x
                        calLastT = t
                        host.scratchDrag(max(0f, scStartX - e.x), false, 0f)
                        return true
                    }
                    if (!bgSwiped && sScratch && dx < -22f * d && -dx > abs(dy) * 1.4f) {
                        // Swipe left: the scratchpad slides in with your finger.
                        bgSwiped = true
                        scDragging = true
                        scStartX = e.x
                        calLastX = e.x
                        calLastT = SystemClock.uptimeMillis()
                        calVx = 0f
                        host.scratchDrag(0f, true, e.x)
                        return true
                    }
                    if (!bgSwiped && abs(dy) > 64f * d && abs(dx) < abs(dy) * 0.8f) {
                        if (dy > 0 && sSwipeDown) {
                            bgSwiped = true
                            buzz(TICK)
                            host.expandShade()
                        } else if (dy < 0) {
                            bgSwiped = true
                            buzz(TICK)
                            host.openSearch()
                        }
                    }
                }
                if (qSwipe && sQuickSets == 2) {
                    val dx = e.x - qDownX
                    val dy = e.y - qDownY
                    if (!qDragging && quickDown < 0 && abs(dy) > 16f * d && abs(dy) > abs(dx) * 1.3f ||
                        !qDragging && abs(dy) > 22f * d && abs(dy) > abs(dx) * 1.3f) {
                        qDragging = true
                        cancelBg()
                        cancelQuick()
                        qStartRot = quickRot.value
                        qStartTarget = quickRotTarget
                    }
                    if (qDragging) {
                        // The arc turns with your finger: drag down and the apps roll down.
                        quickRot.snap(qStartRot + dy / (230f * d))
                        invalidate()
                    }
                }
                if (quickDown >= 0 && hypot(e.x - quickDownX, e.y - quickDownY) > 16f * d) cancelQuick()
                if (dragging) onDragMove(e.x, e.y, now)
                return true
            }
            MotionEvent.ACTION_UP -> {
                qSwipe = false
                if (calDragging) {
                    calDragging = false
                    bgTracking = false
                    cancelBg()
                    host.calendarRelease(calVx)
                    return true
                }
                if (scDragging) {
                    scDragging = false
                    bgTracking = false
                    cancelBg()
                    host.scratchRelease(calVx)
                    return true
                }
                if (qDragging) {
                    qDragging = false
                    val delta = quickRot.value - qStartRot
                    val step = when {
                        delta > 0.18f -> 1
                        delta < -0.18f -> -1
                        else -> 0
                    }
                    quickRotTarget = qStartTarget + step
                    quickRot.to(quickRotTarget.toFloat())
                    if (step != 0) buzz(TICK)
                    invalidate()
                    return true
                }
                val wasTap = bgTapCandidate && !bgSwiped && now - bgDownTime < 350L
                bgTracking = false
                cancelBg()
                bgTapCandidate = false
                if (wasTap) onBackgroundTap(e.x, e.y, now)
                if (quickDown >= 0) {
                    val i = quickDown
                    cancelQuick()
                    val app = quickAppAt(quickIndex(i))
                    if (app != null) startReveal(app, Retro.QUICK, quickPt(i), now) else host.pickForQuick(quickIndex(i), false)
                }
                if (dragging) onDragEnd(now)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                bgTracking = false
                if (calDragging) { calDragging = false; host.calendarRelease(-1f) }
                if (scDragging) { scDragging = false; host.scratchRelease(1f) }
                if (qDragging) { qDragging = false; quickRot.to(quickRotTarget.toFloat()) }
                cancelBg()
                cancelQuick()
                if (dragging) endDrag(now)
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun onBackgroundTap(x: Float, y: Float, now: Long) {
        if (topFade.value < 0.05f) {
            // Your own layout: pieces with their own buttons and taps.
            if (HomeWidgets.load(host.prefs) != null) {
                val hp = pieces.hit(x, y, 4f * d)
                val act = if (hp != null) pieces.tapAction(hp, x, y) else null
                if (act != null) {
                    buzz(TICK)
                    when {
                        act == "battery" -> host.openBattery()
                        act.startsWith("day:") -> try { host.openCountdown(java.time.LocalDate.parse(act.substring(4))) } catch (e: Exception) { }
                        act == "prev" -> host.glance.previous()
                        act == "play" -> host.glance.playPause()
                        act == "next" -> host.glance.next()
                        act == "open" -> host.openPlayer()
                        act == "weather" -> host.openWeather()
                        act == "clock" -> host.openClock()
                        act == "glucose" -> host.openGlucoseApp()
                        act == "portrait" -> host.openPortrait()
                        act.startsWith("note:") -> host.notice(act.substring(5))
                        else -> host.pieceAction(act)
                    }
                    invalidate()
                    return
                }
            }
            when {
                clockRect.contains(x, y) -> { buzz(TICK); host.openClock(); return }
                weatherRect.contains(x, y) -> { buzz(TICK); host.openWeather(); return }
                musicRect.contains(x, y) -> { buzz(TICK); host.openPlayer(); return }
                glucoseRect.contains(x, y) -> { buzz(TICK); host.openGlucoseApp(); return }
                dateRect.contains(x, y) -> { buzz(TICK); host.openCalendar(); return }
                verseRect.contains(x, y) -> { buzz(TICK); host.openVerse(); return }
                countdownRect.contains(x, y) -> { buzz(TICK); countdownDay?.let { host.openCountdown(it) }; return }
            }

        }
        if (sDoubleTapLock && now - lastTapTime < 320L && hypot(x - lastTapX, y - lastTapY) < 60f * d) {
            lastTapTime = 0L
            host.lockScreen()
        } else {
            lastTapTime = now
            lastTapX = x
            lastTapY = y
        }
    }

    private fun flipQuick(dir: Int) {
        if (sQuickSets < 2) return
        quickRotTarget += dir
        quickRot.to(quickRotTarget.toFloat())
        buzz(TICK)
        invalidate()
    }

    private fun quickHit(x: Float, y: Float): Int {
        if (quickN <= 0) return -1
        var best = -1
        var bestD = quickR0 + 8f * d
        for (i in 0 until quickN) {
            val dd = hypot(x - quickPt(i).x, y - quickPt(i).y)
            if (dd < bestD) { bestD = dd; best = i }
        }
        return best
    }

    private fun cancelBg() {
        bgPressing = false
        removeCallbacks(bgRunnable)
    }

    private fun cancelQuick() {
        if (quickDown >= 0) quickPressS[quickDown].to(0f)
        quickDown = -1
        removeCallbacks(quickLongRunnable)
        invalidate()
    }

    /** A choreography wait at the chosen Animation speed. */
    private fun ms(v: Long): Long = (v / speed).toLong()

    private fun startDrag(x: Float, y: Float, now: Long) {
        dragging = true
        dragStartTime = now
        fx = x
        fy = y
        dragX.snap(x)
        dragY.snap(y)
        fingerDist = 0f
        movedOut = false
        catLocked = false
        cat = -1
        slot = -1
        armSearch = false
        editArmed = false
        // A tiny wait before the rings bloom, so a quick tap (or the first of a double-tap) doesn't flash them.
        // Like every wait in the choreography, it follows the Animation speed.
        val wait = ms(70L)
        bloom.to(1f, wait, now)
        topFade.to(1f, wait, now)
        press.to(1f)
        quickVis.to(0f, wait, now)
        for (i in 0 until rings) catP[i].to(1f, wait + ms(i * 40L), now)
        sweepStart = now + wait + ms(60L)
        buzz(TICK)
        invalidate()
    }

    private fun openLastApp(now: Long) {
        val app = host.lastApp()
        if (app == null) { buzz(LONG); return }
        press.snap(0.6f)
        press.to(0f)
        startReveal(app, Retro.QUICK, PointF(ax, ay), now)
    }

    /** Soft ticks, one per bubble as it rises. */
    private fun tickRise(count: Int, stepMs: Long) {
        tickHandler.removeCallbacksAndMessages(null)
        for (j in 0 until count) tickHandler.postDelayed({ buzz(SOFT) }, j * stepMs)
    }

    private fun onDragMove(x: Float, y: Float, now: Long) {
        fx = x
        fy = y
        dragX.to(x)
        dragY.to(y)
        fingerDist = hypot(x - ax, y - ay)
        if (fingerDist > 90f * d) movedOut = true
        val ang = fanAngle(x, y)
        val switchR = (catRadius + slotRadius) / 2f

        if (folderInDrag) {
            val f = folder
            if (f == null || fingerDist < catRadius * 0.72f) {
                // Pulled back toward the dot: leave the folder, back to the ring.
                leaveFolderInDrag(now)
            } else {
                val k = if (fingerDist >= switchR) nearestFolderApp(ang, f.apps.size) else -1
                if (k != folderSel) {
                    if (folderSel >= 0) folderSelS[folderSel].to(0f)
                    if (k >= 0) {
                        folderSelS[k].to(1f)
                        folderSelSince[k] = now
                        buzz(TICK)
                    }
                    folderSel = k
                }
                invalidate()
                return
            }
        }

        var newCat: Int
        var newSlot = -1
        when {
            fingerDist < cancelR -> { newCat = -1; catLocked = false } // back on the dot: cancel, pick again
            // A picked ring stays picked anywhere off the dot, so you can slide across (or past) the other
            // rings to reach any of its slots. Only the dot lets go of it.
            cat >= 0 && (catLocked || fingerDist > catRadius * 0.72f) -> {
                newCat = cat
                catLocked = true
                if (fingerDist >= switchR) newSlot = nearestSlot(ang)
            }
            fingerDist < switchR -> newCat = nearestCat(ang) // inner band: choose a ring
            else -> {
                // Outer band: the ring is locked, so you can sweep across to any of its slots.
                newCat = if (cat >= 0) cat else nearestCat(ang)
                if (newCat >= 0) newSlot = nearestSlot(ang)
            }
        }
        val screenAng = ang + tilt
        val newArm = newCat < 0 && fingerDist > 130f * d && screenAng > 66f && screenAng < 114f
        // Straight down from the dot (a quick flick is enough): the camera.
        val newCam = newCat < 0 && fingerDist > 70f * d && screenAng < -62f && screenAng > -118f
        if (newCam != armCamera) {
            armCamera = newCam
            if (armCamera) buzz(TICK)
        }

        if (newCat != cat) {
            if (cat >= 0) {
                catHi[cat].to(0f)
                for (j in 0 until slots) { slotP[cat][j].to(0f); slotSel[cat][j].to(0f) }
            }
            if (newCat >= 0) {
                catHi[newCat].to(1f)
                for (j in 0 until slots) slotP[newCat][j].to(1f, ms(j * 30L), now)
                // One buzz for the ring, or a little ripple, one per bubble as they rise.
                if (sRipple) tickRise(slots, ms(30L)) else { tickHandler.removeCallbacksAndMessages(null); buzz(TICK) }
            } else {
                tickHandler.removeCallbacksAndMessages(null)
                buzz(TICK)
            }
            cat = newCat
            slot = -1
            removeCallbacks(editRunnable)
            removeCallbacks(lockedRunnable)
            removeCallbacks(folderRunnable)
            editArmed = false
        }
        if (newSlot != slot) {
            removeCallbacks(editRunnable)
            removeCallbacks(lockedRunnable)
            removeCallbacks(folderRunnable)
            editArmed = false
            if (cat >= 0) {
                if (slot >= 0) slotSel[cat][slot].to(0f)
                if (newSlot >= 0) {
                    slotSel[cat][newSlot].to(1f)
                    selSince[cat][newSlot] = now
                }
            }
            slot = newSlot
            if (slot >= 0) {
                buzz(TICK)
                if (folderAt(cat, slot) != null) postDelayed(folderRunnable, FOLDER_HOLD)
                else if (slotAppAt(cat, slot) != null) postDelayed(if (sLock) lockedRunnable else editRunnable, HOLD_MS)
            }
        }
        if (newArm != armSearch) {
            armSearch = newArm
            if (armSearch) buzz(TICK)
        }
        invalidate()
    }

    private fun onDragEnd(now: Long) {
        removeCallbacks(editRunnable)
        removeCallbacks(lockedRunnable)
        removeCallbacks(folderRunnable)
        if (folderInDrag) {
            val f = folder
            val k = folderSel
            if (f != null && k in f.apps.indices) {
                val p = folderPt(k, f.apps.size)
                val app = f.apps[k]
                val ring = folderRing
                endDrag(now)
                startReveal(app, Retro.RING[ring], p, now)
            } else {
                // Let go without picking: the folder stays open so you can tap an app (or Edit).
                keepFolderOpenAfterDrag()
            }
            return
        }
        val c = cat
        val s = slot
        val arm = armSearch
        val edit = editArmed
        if (c >= 0) {
            val j = if (s >= 0) s else 0
            val app = slotAppAt(c, j)
            val fold = folderAt(c, j)
            val origin = if (s >= 0) slotPt(s) else catPt(c)
            endDrag(now)
            when {
                edit && s >= 0 && fold != null -> host.editFolder(c, s)
                edit && s >= 0 && app != null -> openMenu(AppMenu(app, -1, c, s, origin.x, origin.y))
                edit && s >= 0 -> host.pickForSlot(c, s, true)
                fold != null -> openFolder(fold, c, j)
                app != null -> startReveal(app, Retro.RING[c], origin, now)
                else -> host.pickForSlot(c, j, false)
            }
        } else {
            val cam = armCamera
            val tap = !movedOut && !arm && !cam && now - dragStartTime < 260L
            endDrag(now)
            if (arm) host.openSearch()
            if (cam) { buzz(CONFIRM); host.openCamera() }
            if (tap) {
                lastDotTap = now
                // With a timer showing, a tap pauses or goes on (after the double-tap's wait, when that's on).
                if (host.chime.shown() != null) { if (sDoubleTapDot) postDelayed(timerTap, 340L) else tapTimer() }
            }
        }
    }

    private fun endDrag(now: Long) {
        removeCallbacks(editRunnable)
        removeCallbacks(lockedRunnable)
        removeCallbacks(folderRunnable)
        tickHandler.removeCallbacksAndMessages(null)
        if (folderInDrag) {
            folderInDrag = false
            folder = null
            folderP.to(0f)
            for (r in folderRise) r.to(0f)
            for (s in folderSelS) s.to(0f)
            folderSel = -1
        }
        dragging = false
        editArmed = false
        armSearch = false
        armCamera = false
        bloom.to(0f)
        topFade.to(0f)
        press.to(0f)
        quickVis.to(1f, ms(120L), now)
        for (i in 0 until maxRings) {
            catP[i].to(0f, (rings - 1 - i).coerceAtLeast(0) * 25L, now)
            catHi[i].to(0f)
            for (j in 0 until maxSlots) { slotP[i][j].to(0f); slotSel[i][j].to(0f) }
        }
        cat = -1
        slot = -1
        invalidate()
    }

    private fun startReveal(app: AppEntry, color: Int, origin: PointF, now: Long) {
        if (sOpenAnim == 3) {
            // Fade / zoom / instant: no color flood, just hand off to Android right away.
            buzz(CONFIRM)
            val size = (56f * d).toInt()
            host.openApp(app, Rect((origin.x - size / 2).toInt(), (origin.y - size / 2).toInt(), (origin.x + size / 2).toInt(), (origin.y + size / 2).toInt()))
            return
        }
        host.appBackground(app) // start looking up its color now, if it isn't known yet
        removeCallbacks(revealSafety)
        revealing = true
        revealLaunched = false
        revealStart = now
        revealApp = app
        revealColor = color
        revealX = origin.x
        revealY = origin.y
        revealFade.snap(1f)
        buzz(CONFIRM)
        invalidate()
    }

    private fun folderPt(k: Int, n: Int, out: PointF = PointF()): PointF {
        val span = slotSpan()
        val a = if (n <= 1) 0f else span - 2f * span * k / (n - 1)
        return ptTo(out, slotRadius, a)
    }

    private fun nearestFolderApp(ang: Float, n: Int): Int {
        if (n <= 0) return -1
        if (n == 1) return if (abs(ang) < 32f) 0 else -1
        val span = slotSpan()
        val gap = 2f * span / (n - 1)
        var best = -1
        var bestD = Float.MAX_VALUE
        for (k in 0 until n) {
            val dd = abs(ang - (span - gap * k))
            if (dd < bestD) { bestD = dd; best = k }
        }
        return if (bestD <= gap / 2f + 8f) best else -1
    }

    /** Held on a folder mid-drag: the ring's slots sink and the folder's apps rise in their place. */
    private fun openFolderInDrag(f: FolderInfo, ring: Int, slotIndex: Int) {
        val now = SystemClock.uptimeMillis()
        folderInDrag = true
        folderSel = -1
        for (s in folderSelS) s.snap(0f)
        for (j in 0 until maxSlots) { slotP[ring][j].to(0f); slotSel[ring][j].to(0f) }
        slot = -1
        buzz(LONG)
        showFolderApps(f, ring, slotIndex, now)
    }

    /** Back toward the dot while a folder is open mid-drag: close it and bring the ring back. */
    private fun leaveFolderInDrag(now: Long) {
        folderInDrag = false
        folder = null
        folderP.to(0f)
        for (r in folderRise) r.to(0f)
        for (s in folderSelS) s.to(0f)
        folderSel = -1
        if (cat >= 0) {
            for (j in 0 until slots) slotP[cat][j].to(1f, ms(60L + j * 30L), now)
            tickRise(slots, ms(30L))
        }
        slot = -1
    }

    /** Let go inside a folder without picking an app: end the drag but leave the folder open. */
    private fun keepFolderOpenAfterDrag() {
        folderInDrag = false
        dragging = false
        editArmed = false
        armSearch = false
        topFade.to(0f)
        press.to(0f)
        for (i in 0 until maxRings) {
            catP[i].to(0f)
            catHi[i].to(0f)
            for (j in 0 until maxSlots) { slotP[i][j].to(0f); slotSel[i][j].to(0f) }
        }
        for (s in folderSelS) s.to(0f)
        folderSel = -1
        cat = -1
        slot = -1
        invalidate()
    }

    private fun openFolder(f: FolderInfo, ring: Int, slotIndex: Int) {
        if (f.apps.isEmpty()) { host.editFolder(ring, slotIndex); return }
        showFolderApps(f, ring, slotIndex, SystemClock.uptimeMillis())
    }

    private fun showFolderApps(f: FolderInfo, ring: Int, slotIndex: Int, now: Long) {
        folder = f
        folderShown = f
        folderSlot = slotIndex
        folderRing = ring
        folderDown = -1
        folderP.snap(0f)
        folderP.to(1f)
        bloom.to(1f)
        quickVis.to(0f)
        for (k in 0 until maxSlots) {
            folderRise[k].snap(0f)
            if (k < f.apps.size) folderRise[k].to(1f, ms(40L + k * 35L), now)
        }
        tickRise(f.apps.size, ms(35L))
        invalidate()
    }

    private fun closeFolder() {
        folder = null
        folderP.to(0f)
        bloom.to(0f)
        quickVis.to(1f)
        for (r in folderRise) r.to(0f)
        invalidate()
    }

    private fun onFolderTouch(e: MotionEvent, now: Long) {
        val f = folder ?: return
        fun hit(x: Float, y: Float): Int {
            for (k in f.apps.indices) {
                val p = folderPt(k, f.apps.size)
                if (hypot(x - p.x, y - p.y) < slotR0 + 14f * d) return k
            }
            return -1
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                folderEditDown = folderEditRect.contains(e.x, e.y)
                folderDown = if (folderEditDown) -2 else hit(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val k = hit(e.x, e.y)
                if (folderEditDown && folderEditRect.contains(e.x, e.y)) {
                    folderEditDown = false
                    folderDown = -1
                    buzz(TICK)
                    val ring = folderRing
                    val s = folderSlot
                    closeFolder()
                    host.editFolder(ring, s)
                    return
                }
                folderEditDown = false
                if (k >= 0 && k == folderDown) {
                    val app = f.apps[k]
                    val p = folderPt(k, f.apps.size)
                    folder = null
                    folderP.to(0f)
                    bloom.to(0f)
                    for (r in folderRise) r.to(0f)
                    quickVis.to(1f, ms(300L), now)
                    startReveal(app, Retro.RING[folderRing], p, now)
                } else if (folderDown == -1) {
                    closeFolder()
                }
                folderDown = -1
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { folderDown = -1; invalidate() }
        }
    }

    /** An app is being opened (its animation is playing or it was just handed to Android). */
    val isOpening get() = revealing

    /** The app being opened has already been handed to Android. */
    val openHandedOver get() = revealLaunched

    /** Called when the launcher comes back to the front: never replay the open animation. */
    fun onReturned() {
        // Only once the app was actually handed over: a pause/resume mid-animation (Android
        // briefly flashing another app) must not cancel the opening.
        if (revealLaunched) clearReveal()
    }

    /** Back home (or the screen just turned on): the dot settles and the quick apps pop out one by one. */
    fun arrive() {
        if (dragging || revealing || placing || menuOpen || folder != null || gCardOpen || mCardOpen || wCardOpen || bCardOpen) return
        val now = SystemClock.uptimeMillis()
        sunburst.wake(now)
        puckArrive.snap(0.55f)
        puckArrive.to(1f, 0L, now)
        topArrive.snap(0f)
        topArrive.to(1f, ms(40L), now)
        for (i in arriveS.indices) {
            arriveS[i].snap(0f)
            arriveS[i].to(1f, ms(70L + i * 55L), now)
        }
        invalidate()
    }

    /** If the app never covers the home screen, fade the opening cover away after a while. */
    private val revealSafety = Runnable { if (revealing) { revealing = false; revealFade.to(0f); invalidate() } }

    /** Drops the color flood instantly (the app it opened now covers us). */
    fun clearReveal() {
        removeCallbacks(revealSafety)
        revealing = false
        revealApp = null
        revealFade.snap(0f)
        invalidate()
    }

    /** Home pressed while already home: put everything away. */
    fun reset() {
        val now = SystemClock.uptimeMillis()
        if (gCardOpen) closeGlucoseCard()
        if (mCardOpen) closeMusicCard()
        if (wCardOpen) closeWeatherCard()
        if (bCardOpen) closeBatteryCard()
        if (placing) stopPlacing()
        if (menuOpen) closeMenu()
        if (homeMenu.isOpen) homeMenu.close()
        if (folder != null) closeFolder()
        if (dragging) endDrag(now)
        if (revealing) { revealing = false; revealFade.to(0f) }
        invalidate()
    }

    // ---------------------------------------------------------------- moving the dot

    /** Shows the rings faintly and lets you drag the dot anywhere on the screen. */
    fun startPlacing() {
        reset()
        // Real widgets step aside while you move the dot (they'd sit on top of it and catch your taps).
        syncWidgets(0f)
        placing = true
        placingGrab = false
        bloom.to(1f)
        invalidate()
    }

    private fun stopPlacing() {
        placing = false
        placingGrab = false
        bloom.to(0f)
        host.prefs.anchorX = ax / width
        host.prefs.anchorY = ay / height
        buzz(CONFIRM)
        invalidate()
    }

    private fun onPlacingTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (doneRect.contains(e.x, e.y)) { stopPlacing(); return }
                placingGrab = true
                press.to(1f)
                movePlacing(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> if (placingGrab) movePlacing(e.x, e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!placingGrab) return
                placingGrab = false
                press.to(0f)
                buzz(TICK)
                invalidate()
            }
        }
    }

    private fun movePlacing(x: Float, y: Float) {
        ax = x.coerceIn(edgeInset, width - edgeInset)
        ay = y.coerceIn(minY(), maxY())
        val newSide = if (ax >= width / 2f) 1f else -1f
        if (newSide != side) buzz(TICK)
        side = newSide
        tilt = bestTilt()
        updateGeom()
        invalidate()
    }

    // ---------------------------------------------------------------- drawing

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private val padX get() = 32f * d
    private val topY get() = 84f * d

    /** Glass ring style over a photo, with the blur ready. Worked out once per frame. */
    private var glassOn = false
    /** A photo backdrop with its blur ready: panels (menu, cards, glass zoom) use frosted glass. */
    private var photoGlass = false
    private var urgentShown = false

    // Reused every frame instead of making new objects.
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val pillRect = RectF()
    private val arcRect = RectF()
    private val boundsRect = RectF()
    private val holdOval = RectF()
    private val zoomRect = RectF()
    private val unitM = android.graphics.Matrix()
    private val lensM = android.graphics.Matrix()
    private val canvasM = android.graphics.Matrix()
    private val invM = android.graphics.Matrix()
    private val alignM = android.graphics.Matrix()
    private val glassBase = android.graphics.Matrix()
    private val glassBase0 = android.graphics.Matrix()
    // The display's size and where this view sits on it. The wallpaper covers the whole display
    // (including the camera cutout strip above this view), so every copy of the photo is cut for
    // the display and shifted by this view's position, or it won't line up.
    private var scrW = 0
    private var scrH = 0
    private var offX = 0f
    private var offY = 0f
    private val locTmp = IntArray(2)
    private val grainM = android.graphics.Matrix()

    /** The wallpaper's display scale changed (switched to or from the live wallpaper): redo every copy. */
    fun backdropGeometryChanged() {
        glassShader = null
        grainReady = false
        invalidate()
    }

    private fun updateScreenGeom() {
        val (w, h) = HomeBackdrop.screenSize(context)
        getLocationOnScreen(locTmp)
        val ox = locTmp[0].toFloat()
        val oy = locTmp[1].toFloat()
        if (w == scrW && h == scrH && ox == offX && oy == offY) return
        scrW = w
        scrH = h
        offX = ox
        offY = oy
        glassShader = null // re-made for the new position
        grainReady = false
        invalidate()
    }
    // Holding the dot leans you into the photo: it zooms in a touch, glass and all.
    private var bgZoom = 1f
    private var bgPx = 0f
    private var bgPy = 0f
    private var glassZoomApplied = -1f
    private val fmCache = Paint.FontMetrics()
    private val graphPath = android.graphics.Path()
    private val holdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { colorFilter = GlassDrawable.SHEET_FILTER }
    private var bandShader: BitmapShader? = null
    private var lensShader: BitmapShader? = null
    private var lensPhoto: Bitmap? = null

    // Gradients made once in a 1×1 space and scaled into place with a matrix.
    private val glintShader = android.graphics.LinearGradient(
        -1f, -1f, 0.5f, 0.5f,
        intArrayOf(Retro.withAlpha(Color.WHITE, 0.7f), Retro.withAlpha(Color.WHITE, 0.12f), Color.TRANSPARENT),
        floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
    )
    private val shadowShader = android.graphics.RadialGradient(
        0f, 0f, 1f, intArrayOf(Retro.withAlpha(Color.BLACK, 0.32f), Color.TRANSPARENT), floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP,
    )
    private val specShader = android.graphics.RadialGradient(
        0f, 0f, 1f, intArrayOf(Retro.withAlpha(Color.WHITE, 0.38f), Color.TRANSPARENT), null, Shader.TileMode.CLAMP,
    )
    private val haloShaders = HashMap<Int, android.graphics.RadialGradient>()
    private fun haloFor(color: Int) = haloShaders.getOrPut(color) {
        android.graphics.RadialGradient(0f, 0f, 1f, intArrayOf(Retro.withAlpha(color, 0.42f), Color.TRANSPARENT), floatArrayOf(0.45f, 1f), Shader.TileMode.CLAMP)
    }

    // Shortened labels, worked out once per text/size/width instead of every frame.
    private val ellCache = HashMap<String, String>()
    private fun ell(text: String, paint: TextPaint, w: Float): String {
        val key = "${w.toInt()}|${paint.textSize.toInt()}|${System.identityHashCode(paint.typeface)}|$text"
        ellCache[key]?.let { return it }
        if (ellCache.size > 96) ellCache.clear()
        return TextUtils.ellipsize(text, paint, w, TextUtils.TruncateAt.END).toString().also { ellCache[key] = it }
    }

    // One light per ring (and one for no ring yet), remade only when that ring's colour changes.
    private val spotColor = IntArray(Store.MAX_RINGS + 1)
    private val spotShader = arrayOfNulls<android.graphics.RadialGradient>(Store.MAX_RINGS + 1)
    private fun spotFor(i: Int, color: Int): android.graphics.RadialGradient {
        val sh = spotShader[i]
        if (sh != null && spotColor[i] == color) return sh
        spotColor[i] = color
        return android.graphics.RadialGradient(0f, 0f, 1f, intArrayOf(Retro.withAlpha(color, 0.30f), Retro.withAlpha(color, 0.11f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP).also { spotShader[i] = it }
    }

    /**
     * Holding the dot: a soft light gathers behind it as the rings bloom, warm at first, then in the colour
     * of the ring the thumb is on. It rides the bloom's own spring and each ring's highlight, so nothing
     * new runs, and it's gone when the rings are.
     */
    private fun drawSpot(c: Canvas) {
        val b = bloom.value.coerceIn(0f, 1f)
        if (b <= 0.01f || sBackdrop == 0 || placing) return
        val rad = slotRadius * 1.5f * (0.55f + 0.45f * b)
        var lit = 0f
        for (i in 0 until rings) {
            val hi = catHi[i].value.coerceIn(0f, 1f)
            if (hi <= 0.01f) continue
            unitShade(c, spotFor(i, Retro.RING[i]), ax, ay, rad, b * hi)
            lit = max(lit, hi)
        }
        if (lit < 0.99f) unitShade(c, spotFor(Store.MAX_RINGS, Retro.blend(Retro.INK, Retro.RING[1], 0.5f)), ax, ay, rad, b * (1f - lit) * 0.6f)
    }

    /** Draws a 1×1 radial [shader] as a circle of [rad] at (x, y). */
    private fun unitShade(c: Canvas, shader: Shader, x: Float, y: Float, rad: Float, alpha: Float) {
        if (alpha <= 0.01f) return
        unitM.setScale(rad, rad)
        unitM.postTranslate(x, y)
        shader.setLocalMatrix(unitM)
        shadowPaint.shader = shader
        shadowPaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        c.drawCircle(x, y, rad, shadowPaint)
        shadowPaint.alpha = 255
    }

    override fun onDraw(canvas: Canvas) {
        sync()
        if (scrW == 0) updateScreenGeom()
        val now = SystemClock.uptimeMillis()
        val raw = if (lastFrame == 0L) 1f / 60f else min((now - lastFrame) / 1000f, 1f / 20f)
        // A snapshot (for the calendar's glass) draws the scene as it is, without moving anything on.
        val dt = if (snapshotting) 0f else raw * speed
        if (!snapshotting) lastFrame = now
        frameNow = now
        var moving = false
        moving = bloom.step(dt, now) or moving
        moving = topFade.step(dt, now) or moving
        moving = press.step(dt, now) or moving
        moving = quickVis.step(dt, now) or moving
        moving = revealFade.step(dt, now) or moving
        moving = folderP.step(dt, now) or moving
        moving = dragX.step(dt, now) or moving
        moving = quickRot.step(dt, now) or moving
        moving = menuP.step(dt, now) or moving
        moving = textSwap.step(dt, now) or moving
        moving = dragY.step(dt, now) or moving
        moving = puckArrive.step(dt, now) or moving
        moving = topArrive.step(dt, now) or moving
        moving = gCardP.step(dt, now) or moving
        moving = gSpanP.step(dt, now) or moving
        moving = mCardP.step(dt, now) or moving
        moving = wCardP.step(dt, now) or moving
        moving = bCardP.step(dt, now) or moving
        for (q in folderSelS) moving = q.step(dt, now) or moving
        for (q in quickPressS) moving = q.step(dt, now) or moving
        for (q in arriveS) moving = q.step(dt, now) or moving
        for (q in folderRise) moving = q.step(dt, now) or moving
        for (i in 0 until maxRings) {
            moving = catP[i].step(dt, now) or moving
            moving = catHi[i].step(dt, now) or moving
            for (j in 0 until maxSlots) {
                moving = slotP[i][j].step(dt, now) or moving
                moving = slotSel[i][j].step(dt, now) or moving
            }
        }
        // Opening with Glass zoom keeps leaning in, as if you're moving into the photo.
        val dive = if (revealing && revealApp != null && sOpenAnim == 5) {
            val t = ((now - revealStart) / (440f / speed)).coerceIn(0f, 1f)
            1f - (1f - t) * (1f - t) * (1f - t)
        } else 0f
        bgZoom = if (sBackdrop == 2 && !placing) 1f + BG_ZOOM * max(bloom.value.coerceIn(0f, 1f), dive) + 0.07f * dive else 1f
        // Like a camera pulling focus: the photo softens as the rings bloom (same spring as the zoom,
        // so it's sharp again exactly when the real wallpaper takes back over).
        bgBlur = if (sBackdrop == 2 && !placing && sHoldBlur > 0)
            HOLD_BLUR_DP[sHoldBlur.coerceIn(1, 2)] * d * max(bloom.value.coerceIn(0f, 1f), dive) else 0f
        bgPx = (ax + width / 2f) / 2f
        bgPy = (ay + height / 2f) / 2f
        photoGlass = computePhotoGlass()
        if (photoGlass) zoomGlass()
        val rs = sRingStyle
        glassOn = photoGlass && (rs == 0 || rs == 3 || rs == 4 || rs == 5)

        // At rest the real wallpaper (an exact copy of the background) shows through, so Android's
        // own wallpaper zoom when you swipe home plays out smoothly. We only paint our own copy
        // while we're zooming it ourselves, or if the wallpaper doesn't match yet.
        if (previewLook || !host.wallpaperIsBackdrop || abs(bgZoom - 1f) > 0.0005f) {
            canvas.drawColor(Retro.BG)
            drawBackdrop(canvas)
        }
        // Film grain alone: the day's sunburst behind the clock (its rays turn while the dot is held).
        if (sBackdrop == 1 && sFilm && !placing) {
            val p = host.prefs
            if (sunburst.draw(canvas, width, height, p.lastLat, p.lastLon, dragging && !snapshotting, now) && !snapshotting) moving = true
        }
        if (drawWeatherGlass(canvas, now)) moving = true
        frameDt = dt
        piecesMoving = false
        if (placing) {
            drawPlacing(canvas)
        } else {
            drawRestTop(canvas)
            if (piecesMoving) moving = true
            drawDragTop(canvas)
            if (editingWidgets && !snapshotting && editor.draw(canvas, raw, now)) moving = true
        }
        if (sBackdrop != 0) {
            val dim = max(bloom.value, folderP.value).coerceIn(0f, 1f)
            if (dim > 0.01f) {
                fill.color = Retro.withAlpha(Retro.BG, 0.35f * dim)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
            }
        }
        drawSpot(canvas)
        drawRings(canvas, now)
        drawCategories(canvas)
        drawSlots(canvas)
        drawFolder(canvas)
        drawQuick(canvas)
        drawFinger(canvas)
        drawPuck(canvas)
        drawMenu(canvas)
        if (!snapshotting && homeMenu.draw(canvas, raw, now)) moving = true
        drawGlucoseCard(canvas)
        drawMusicCard(canvas)
        drawWeatherCard(canvas)
        drawBatteryCard(canvas)
        if (drawReveal(canvas, now)) moving = true
        if (drawDevelop(canvas, now)) moving = true
        // Keep going while the hold ring fills, a bubble wobbles, the clock rolls or light sweeps the band.
        if (dragging && cat >= 0 && slot >= 0 && !editArmed && now - selSince[cat][slot] < HOLD_MS + 60L) moving = true
        if (folderInDrag && folderSel >= 0 && now - folderSelSince[folderSel] < 700L) moving = true
        if (now - clockRollAt < CLOCK_ROLL_MS) moving = true
        if (dragging && now - sweepStart < (SWEEP_MS / speed).toLong() + 40L) moving = true

        if (snapshotting) return
        if (moving) {
            postInvalidateOnAnimation()
        } else {
            lastFrame = 0L
            // Still drops: wake up just in time for the next one to run (nothing redraws meanwhile).
            removeCallbacks(rainWake)
            if (weatherGlass.raining && sWeatherGlass && sBackdrop == 2) postDelayed(rainWake, weatherGlass.msUntilNext(now))
            // An urgent low pulses gently; a calmer redraw rate is plenty for that.
            if (urgentShown) postInvalidateDelayed(40L)
            // A timer's ring ticks down once a second; the music card's line moves while it plays.
            else if (mCardOpen && host.glance.playing) postInvalidateDelayed(250L)
            // Done, it breathes: a steady 30 or so redraws a second, only until you stop it.
            else if (timerRinging) postInvalidateDelayed(28L)
            else if (timerShown) postInvalidateDelayed(1000L - System.currentTimeMillis() % 1000L + 15L)
        }
    }

    private fun drawBackdrop(c: Canvas) {
        val mode = sBackdrop
        if (mode == 0) return
        if (mode == 2) {
            val bmp = host.backdropBitmap()
            if (bmp != null) {
                val vw = width.toFloat()
                val vh = height.toFloat()
                HomeBackdrop.crop(bmp, scrW, scrH, srcRect)
                dstRect.set(-offX, -offY, scrW - offX, scrH - offY)
                val node = if (bgBlur > 0.6f && c.isHardwareAccelerated) (blurNode ?: android.graphics.RenderNode("backdrop").also { blurNode = it }) else null
                val pc = if (node != null) {
                    node.setPosition(0, 0, width, height)
                    node.beginRecording(width, height)
                } else c
                pc.save()
                if (bgZoom != 1f) pc.scale(bgZoom, bgZoom, bgPx, bgPy)
                // Android shows the wallpaper slightly enlarged around the display's center; match it.
                val ws = HomeBackdrop.wallpaperScale()
                pc.scale(ws, ws, scrW / 2f - offX, scrH / 2f - offY)
                pc.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
                pc.restore()
                if (node != null) {
                    node.endRecording()
                    if (abs(bgBlur - blurApplied) > 0.25f && !HomeBackdrop.soft) {
                        node.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(bgBlur, bgBlur, Shader.TileMode.CLAMP))
                        blurApplied = bgBlur
                    }
                    c.drawRenderNode(node)
                }
                val lk = HomeBackdrop.look
                film()
                fill.color = Retro.withAlpha(Retro.BG, lk.dim)
                c.drawRect(0f, 0f, vw, vh, fill)
                drawFilm(c, null)
                if (lk.vignette) {
                    ensureGrain()
                    c.drawRect(0f, 0f, vw, vh, vignettePaint)
                }
            }
        }
        ensureGrain()
        film()
        val baseGrain = HomeBackdrop.look.grain
        grainPaint.alpha = (baseGrain * filmGrain).toInt().coerceIn(0, 255)
        if (grainPaint.alpha > 0) c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), grainPaint)
        grainPaint.alpha = baseGrain
    }

    private val vignettePaint = Paint()
    private val sunburst = Sunburst(d)
    private var bgBlur = 0f
    private var blurApplied = -1f
    private var blurNode: android.graphics.RenderNode? = null
    private val fitTmp = FloatArray(3)

    private fun ensureGrain() {
        if (!grainReady) {
            val sh = BitmapShader(HomeBackdrop.grainBitmap(), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            // Same grain pattern, same place on the display as the wallpaper's.
            val ws = HomeBackdrop.wallpaperScale()
            grainM.setScale(ws, ws, scrW / 2f, scrH / 2f)
            grainM.postTranslate(-offX, -offY)
            sh.setLocalMatrix(grainM)
            grainPaint.shader = sh
            grainPaint.alpha = HomeBackdrop.look.grain
            // The vignette sits on the wallpaper the same way (centered on the display, same enlargement).
            vignettePaint.shader = HomeBackdrop.vignetteShader(scrW / 2f - offX, scrH / 2f - offY, scrW * ws, scrH * ws)
            grainReady = true
        }
    }

    // ---------------------------------------------------------------- time (worked out once a minute)

    private var timeKey = -1L
    private var timeStr = ""
    private var dateStr = ""
    private var timeFmt: SimpleDateFormat? = null
    private var timeFmt24 = false
    private var dateFmt: SimpleDateFormat? = null

    /** The time zone or clock format changed. */
    fun timeChanged() {
        pieces.timeChanged()
        timeFmt = null
        dateFmt = null
        timeKey = -1L
        invalidate()
    }

    private fun refreshTime() {
        val ms = System.currentTimeMillis()
        val key = ms / 60000L
        if (key == timeKey) return
        timeKey = key
        val h24 = DateFormat.is24HourFormat(context)
        if (timeFmt == null || h24 != timeFmt24) {
            timeFmt = SimpleDateFormat(if (h24) "H:mm" else "h:mm", Locale.getDefault())
            timeFmt24 = h24
        }
        val df = dateFmt ?: SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).also { dateFmt = it }
        val date = Date(ms)
        timeStr = timeFmt!!.format(date)
        dateStr = df.format(date)
    }

    private fun timeText(): String {
        refreshTime()
        return timeStr
    }

    // The clock: when the minute changes, the digits that changed roll over like a flip counter.
    private var clockShown = ""
    private var clockPrev = ""
    private var clockRollAt = 0L

    private fun easeOutBack(t: Float): Float {
        val c1 = 1.2f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    private fun drawClock(c: Canvas, x: Float, base: Float, a: Float) {
        val time = timeStr
        if (time != clockShown) {
            if (clockShown.isNotEmpty()) {
                clockPrev = clockShown
                clockRollAt = frameNow
            }
            clockShown = time
        }
        clockPaint.color = Retro.withAlpha(Retro.INK, a)
        val el = frameNow - clockRollAt
        if (clockPrev.isEmpty() || el >= CLOCK_ROLL_MS) {
            c.drawText(time, x, base, clockPaint)
            return
        }
        clockPaint.getFontMetrics(fmCache)
        val h = -fmCache.ascent * 0.92f
        val n = max(time.length, clockPrev.length)
        c.save()
        c.clipRect(x - 12f * d, base + fmCache.ascent - 2f * d, width.toFloat(), base + fmCache.descent)
        for (k in 0 until n) {
            // Line both times up on the right, so "9:59" → "10:00" rolls the right digits.
            val ni = k - (n - time.length)
            val oi = k - (n - clockPrev.length)
            val nc = if (ni >= 0) time[ni] else ' '
            val oc = if (oi >= 0) clockPrev[oi] else ' '
            val nx = if (ni >= 0) x + clockPaint.measureText(time, 0, ni) else 0f
            val ox = if (oi >= 0) x + clockPaint.measureText(clockPrev, 0, oi) else 0f
            if (nc == oc) {
                if (ni >= 0) c.drawText(time, ni, ni + 1, nx, base, clockPaint)
                continue
            }
            val delay = (n - 1 - k) * 90L
            val t = ((el - delay) / 430f).coerceIn(0f, 1f)
            val e = easeOutBack(t)
            if (oi >= 0 && oc != ' ') {
                clockPaint.color = Retro.withAlpha(Retro.INK, a * (1f - t))
                c.drawText(clockPrev, oi, oi + 1, ox, base - h * e, clockPaint)
            }
            if (ni >= 0 && nc != ' ') {
                clockPaint.color = Retro.withAlpha(Retro.INK, a * min(1f, t * 1.6f))
                c.drawText(time, ni, ni + 1, nx, base + h * (1f - e), clockPaint)
            }
            clockPaint.color = Retro.withAlpha(Retro.INK, a)
        }
        c.restore()
    }

    private fun drawPlacing(c: Canvas) {
        datePaint.color = Retro.DIM
        datePaint.textSize = 13f * d
        c.drawText("SETTINGS", padX, topY + 14f * d, datePaint)
        labelPaint.color = Retro.INK
        c.drawText("Move the dot", padX - 2f * d, topY + 76f * d, labelPaint)
        datePaint.textSize = 15f * d
        c.drawText("Drag it anywhere your thumb rests.", padX, topY + 110f * d, datePaint)
        c.drawText("The rings fan toward the middle.", padX, topY + 132f * d, datePaint)
        datePaint.textSize = 16f * d
        val w = 104f * d
        val h = 48f * d
        doneRect.set(padX, topY + 156f * d, padX + w, topY + 156f * d + h)
        fill.color = Retro.RING[0]
        c.drawRoundRect(doneRect, h / 2f, h / 2f, fill)
        hintPaint.textAlign = Paint.Align.CENTER
        hintPaint.textSize = 15f * d
        hintPaint.letterSpacing = 0.04f
        hintPaint.color = Retro.BG
        hintPaint.getFontMetrics(fmCache)
        c.drawText("Done", doneRect.centerX(), doneRect.centerY() - (fmCache.ascent + fmCache.descent) / 2f, hintPaint)
        hintPaint.textAlign = Paint.Align.LEFT
        hintPaint.textSize = 12f * d
        hintPaint.letterSpacing = 0.16f
        catPaint.getFontMetrics(fmCache)
        for (i in 0 until rings) {
            val p = catPt(i)
            catPaint.color = Retro.withAlpha(Retro.RING[i], 0.7f)
            c.drawText(sNames[i], p.x, p.y - (fmCache.ascent + fmCache.descent) / 2f, catPaint)
        }
        dashed.color = Retro.DASH
        for (j in 0 until slots) { val p = slotPt(j); c.drawCircle(p.x, p.y, slotR0, dashed) }
    }

    private val musicBars = floatArrayOf(0.55f, 1f, 0.75f)

    private fun drawRestTop(c: Canvas) {
        urgentShown = false
        val arr = topArrive.value.coerceIn(0f, 1f)
        val a = (1f - topFade.value.coerceIn(0f, 1f)) * (1f - folderP.value.coerceIn(0f, 1f)) *
            (1f - 0.6f * gCardP.value.coerceIn(0f, 1f)) * (1f - 0.6f * mCardP.value.coerceIn(0f, 1f)) *
            (1f - 0.6f * wCardP.value.coerceIn(0f, 1f)) * (1f - 0.6f * bCardP.value.coerceIn(0f, 1f)) * arr
        if (a <= 0.01f) {
            clockRect.setEmpty(); dateRect.setEmpty(); weatherRect.setEmpty(); musicRect.setEmpty(); glucoseRect.setEmpty(); verseRect.setEmpty(); batteryRect.setEmpty()
            countdownRect.setEmpty()
            syncWidgets(0f)
            return
        }
        refreshTime()
        c.save()
        c.translate(0f, -14f * d * (1f - a) + 8f * d * (1f - arr))
        // Your own layout (Settings → Home widgets) draws its pieces instead.
        val layout = HomeWidgets.load(host.prefs)
        if (layout != null) {
            drawPiecesTop(c, layout, a)
            c.restore()
            return
        }
        val g = host.glance
        // On a bright photo: a soft pool of shade behind the text, and a gentle halo on the letters.
        val shade = textShade() * a
        if (shade > 0.01f) {
            drawTextShade(c, shade)
            setTextShadows(shade)
        }

        // Clock (tap: clock app)
        val clockBase = topY + 74f * d
        drawClock(c, padX - 4f * d, clockBase, a)
        drawSubjectOverClock(c, a, arr, shade, topY - 26f * d, topY + 98f * d)
        val cw = clockPaint.measureText(timeStr)
        clockRect.set(padX - 8f * d, clockBase - 80f * d, padX + cw + 8f * d, clockBase + 12f * d)

        // Date (tap: calendar) · weather (tap: weather app)
        val date = dateStr
        val dy = clockBase + 34f * d
        datePaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText(date, padX, dy, datePaint)
        val dw = datePaint.measureText(date)
        dateRect.set(padX - 8f * d, dy - 22f * d, padX + dw + 8f * d, dy + 10f * d)
        val w = if (sShowWeather) g.weather else null
        if (w != null) {
            val wx = padX + dw + 14f * d
            fill.color = Retro.withAlpha(Retro.FAINT, a)
            c.drawCircle(wx - 7f * d, dy - 5f * d, 1.6f * d, fill)
            // Weather that hasn't refreshed in a couple of hours (offline) shows dimmed.
            val fresh = g.weatherAge < 2L * 60 * 60 * 1000
            datePaint.color = Retro.withAlpha(Retro.INK, a * (if (fresh) 0.9f else 0.45f))
            c.drawText(w, wx, dy, datePaint)
            weatherRect.set(wx - 8f * d, dy - 22f * d, wx + datePaint.measureText(w) + 8f * d, dy + 10f * d)
        } else {
            weatherRect.setEmpty()
        }

        // Retro stripe
        val sy = clockBase + 56f * d
        for (k in Retro.STRIPE.indices) {
            fill.color = Retro.withAlpha(Retro.STRIPE[k], a)
            c.drawRect(padX + k * 30f * d, sy, padX + (k + 1) * 30f * d, sy + 6f * d, fill)
        }

        // Battery: a small pill with its level, right after the stripe
        val showBattery = sShowBattery && g.batteryPct >= 0
        var afterBattery = padX + Retro.STRIPE.size * 30f * d + 14f * d
        if (showBattery) {
            val bx = afterBattery
            val bw = 22f * d
            val bh = 10f * d
            val by = sy + 3f * d - bh / 2f
            val low = g.batteryPct <= 15 && !g.charging
            val col = when { g.charging -> Retro.RETRO_RING[2]; low -> Retro.RETRO_RING[3]; else -> Retro.INK }
            stroke.color = Retro.withAlpha(Retro.INK, a * 0.55f)
            stroke.strokeWidth = 1.2f * d
            pillRect.set(bx, by, bx + bw, by + bh)
            c.drawRoundRect(pillRect, 3f * d, 3f * d, stroke)
            fill.color = Retro.withAlpha(Retro.INK, a * 0.55f)
            pillRect.set(bx + bw + 1.5f * d, by + 3f * d, bx + bw + 3.5f * d, by + bh - 3f * d)
            c.drawRoundRect(pillRect, 1f * d, 1f * d, fill)
            fill.color = Retro.withAlpha(col, a)
            val inner = (bw - 4f * d) * (g.batteryPct / 100f)
            pillRect.set(bx + 2f * d, by + 2f * d, bx + 2f * d + max(1.5f * d, inner), by + bh - 2f * d)
            c.drawRoundRect(pillRect, 1.5f * d, 1.5f * d, fill)
            hintPaint.color = Retro.withAlpha(Retro.DIM, a)
            val pct = g.batteryText
            c.drawText(pct, bx + bw + 9f * d, by + bh - 0.5f * d, hintPaint)
            afterBattery = bx + bw + 9f * d + hintPaint.measureText(pct) + 18f * d
        }

        // Glucose (Dexcom): a small drop, the number and its trend arrow. Tap: Dexcom. Hold: the last 3 hours.
        val gl = host.glucose
        val gv = gl.value
        if (sGlucoseOn) {
            val ageMin = if (gv == null) 0 else ((System.currentTimeMillis() - gl.takenAt) / 60000L).toInt()
            val stale = gv == null || ageMin >= 15
            val col = glucoseColor(gv)
            var ga = a * (if (stale) 0.45f else 1f)
            val cy = sy + 3f * d
            val dr = 4.2f * d
            val dropX = afterBattery + dr
            if (gl.urgent) {
                // Urgently low: a slow, gentle pulse around the drop so it's noticed at a glance.
                urgentShown = true
                if (urgentPhase0 == 0L) urgentPhase0 = frameNow
                val ph = ((frameNow - urgentPhase0) % 1600L) / 1600f
                val pulse = 0.5f - 0.5f * cos(ph * 2.0 * Math.PI).toFloat()
                unitShade(c, haloFor(Retro.RETRO_RING[3]), dropX, cy, dr * (3.2f + 1.6f * pulse), a * (0.5f + 0.5f * pulse))
                ga *= 0.72f + 0.28f * pulse
            } else {
                urgentPhase0 = 0L
            }
            tetherDrop.reset()
            tetherDrop.addCircle(dropX, cy + 1.2f * d, dr, android.graphics.Path.Direction.CW)
            tetherDrop.moveTo(dropX - dr * 0.86f, cy - 0.6f * d)
            tetherDrop.lineTo(dropX, cy - dr * 2.1f)
            tetherDrop.lineTo(dropX + dr * 0.86f, cy - 0.6f * d)
            tetherDrop.close()
            fill.color = Retro.withAlpha(col, ga)
            c.drawPath(tetherDrop, fill)
            datePaint.textSize = 15f * d
            datePaint.color = Retro.withAlpha(col, ga)
            val txt = glucoseText(gl, stale, ageMin)
            val tx = dropX + dr + 7f * d
            c.drawText(txt, tx, cy + 5.5f * d, datePaint)
            glucoseRect.set(afterBattery - 8f * d, cy - 18f * d, tx + datePaint.measureText(txt) + 8f * d, cy + 16f * d)
            datePaint.textSize = 16f * d
        } else {
            glucoseRect.setEmpty()
        }

        // The "now" lines: what's playing, and the countdown you've pinned.
        var y = sy + 40f * d
        // Paused music stays (dimmed) for ten minutes, so you can hold it to resume.
        val recentlyPlaying = g.playing || (g.pausedAt > 0L && System.currentTimeMillis() - g.pausedAt < 10L * 60 * 1000)
        val hasMusic = sShowMusic && recentlyPlaying && !g.trackTitle.isNullOrBlank()
        val cd = host.countdown()
        countdownDay = cd?.day
        val nowMs = SystemClock.uptimeMillis()
        // A newly pinned countdown eases in.
        if (cd != null && !cdWasShown) cdShownAt = nowMs
        cdWasShown = cd != null
        val cdIn = if (cd == null) 1f else easeOutCubic(((nowMs - cdShownAt) / 560f).coerceIn(0f, 1f))
        if (cd != null && cdIn < 1f && !snapshotting) postInvalidateOnAnimation()
        musicRect.setEmpty()
        countdownRect.setEmpty()
        val tidy = sHomeLayout == 0
        nowWidth = 0f
        lineBase = a
        if (tidy && hasMusic && cd != null) {
            // Tidy: one line that takes turns, rolling gently between the song and the countdown.
            val period = 8000L
            val curMusic = (nowMs / period) % 2 == 0L
            val into = nowMs % period
            val t = if (into < 560L) easeOutCubic(into / 560f) else 1f
            if (t < 1f) {
                if (curMusic) drawCountdownLine(c, cd, y - 12f * d * t, a * (1f - t), false, 0f)
                else drawMusicLine(c, g, y - 12f * d * t, a * (1f - t), false)
                if (!snapshotting) postInvalidateOnAnimation()
            } else if (!snapshotting) {
                removeCallbacks(nowWake)
                postDelayed(nowWake, period - into)
            }
            if (curMusic) drawMusicLine(c, g, y + 12f * d * (1f - t), a * t, true)
            else drawCountdownLine(c, cd, y + 12f * d * (1f - t), a * t * cdIn, true, 0f)
            y += 34f * d
        } else {
            if (hasMusic) {
                drawMusicLine(c, g, y, a, true)
                y += 34f * d
            }
            if (cd != null) {
                drawCountdownLine(c, cd, y, a * cdIn, true, 1f - cdIn)
                y += 34f * d
            }
        }
        val topEnd = y

        // Today's verse: in italics, its reference small underneath. Tap: read it.
        // Tidy puts it low on the side away from the dot (the top stays just time and glance).
        val verse = sVerse
        if (verse != null) {
            val roomBeside = ax - quickRadius - quickR0 - 24f * d - padX
            val low = tidy && !placing && ax > width * 0.6f && roomBeside >= 170f * d
            val vw = if (low) min(roomBeside, (width - 2 * padX) * 0.84f).toInt() else ((width - 2 * padX) * 0.84f).toInt()
            val size = if (low) 14.5f * d else 15f * d
            val lay = verseLayoutFor(verse, vw, size, if (low) 6 else 3, 0)
            val blockH = lay.height + 18f * d + 6f * d
            val vy = if (low) height - 76f * d - blockH else y - 4f * d
            if (low) {
                // Its own soft shade, if the photo's bright there.
                val vs = textShadeRect(1, padX, vy - 10f * d, padX + vw, vy + blockH + 6f * d) * a
                if (vs > 0.01f) {
                    drawTextShadeRect(c, vs, padX, vy - 10f * d, padX + vw, vy + blockH + 6f * d)
                    setTextShadows(max(shade, vs))
                }
            }
            versePaint.color = Retro.withAlpha(Retro.INK, a * (if (low) 0.74f else 0.78f))
            c.save()
            c.translate(padX, vy)
            lay.draw(c)
            c.restore()
            val refY = vy + lay.height + 18f * d
            hintPaint.color = Retro.withAlpha(Retro.DIM, a)
            c.drawText(sVerseRef ?: "", padX, refY, hintPaint)
            verseRect.set(padX - 8f * d, vy - 8f * d, padX + vw + 8f * d, refY + 10f * d)
            if (!low) y = refY + 36f * d
        } else {
            verseRect.setEmpty()
        }

        if (!sAnyFilled) {
            hintPaint.color = Retro.withAlpha(Retro.FAINT, a)
            c.drawText("TAP A SMALL CIRCLE TO ADD A QUICK APP", padX, y, hintPaint)
            c.drawText("HOLD THE DOT · DRAG TO A RING", padX, y + 20f * d, hintPaint)
            c.drawText("SWIPE UP ANYWHERE TO SEARCH", padX, y + 40f * d, hintPaint)
            c.drawText("HOLD ANYWHERE ELSE FOR THE MENU", padX, y + 60f * d, hintPaint)
        }
        textBottom = max(topEnd, y) - 26f * d
        clearTextShadows()
        c.restore()
    }

    // ---------------------------------------------------------------- your own layout (Settings → Home widgets)

    private var nowWidth = 0f
    private var lineBase = 1f
    private var frameDt = 0f
    private var piecesMoving = false

    private val pieceEnv = object : HomePieces.Env {
        override val store: Store get() = host.prefs
        override val glance: Glance get() = host.glance
        override val glucose: Glucose get() = host.glucose
        override fun countdown(): Countdowns.Line? = host.countdown()
        override fun verse(): String? = sVerse
        override fun verseRef(): String? = sVerseRef
        override fun showWeather() = sShowWeather
        override fun showBattery() = sShowBattery
        override fun showMusic() = sShowMusic
        override fun glucoseOn() = sGlucoseOn
        override fun portrait(): DailyPortrait.Today? = host.portraitToday()
        override fun glucoseColor(v: Int?): Int = this@ArcView.glucoseColor(v)
        override fun glassPanel(c: Canvas, r: RectF, rad: Float, a: Float) = drawGlassPanel(c, r, rad, a)
        override fun glassPath(c: Canvas, path: android.graphics.Path, bounds: RectF, a: Float) = drawGlassPath(c, path, bounds, a)
        override fun shadeFor(uid: Int, r: RectF): Float = pieceShade(uid, r)
        override fun drawShade(c: Canvas, s: Float, r: RectF) = drawTextShadeRect(c, s, r.left, r.top, r.right, r.bottom)
        override fun subjectOverClock(c: Canvas, a: Float, top: Float, bottom: Float) =
            drawSubjectOverClock(c, a, topArrive.value.coerceIn(0f, 1f), 0f, top, bottom)
        override fun snapshotting(): Boolean = snapshotting
        override fun redrawIn(ms: Long) {
            if (snapshotting) return
            // Several pieces may ask (a ticking ring, a line that takes turns): the soonest wins.
            val at = SystemClock.uptimeMillis() + ms
            val pending = wakeAt
            if (pending > SystemClock.uptimeMillis() && pending <= at) return
            wakeAt = at
            removeCallbacks(pieceWake)
            postDelayed(pieceWake, ms)
        }
        override fun layoutChanged() = host.widgetsChanged()
    }
    private val pieces = HomePieces(this, pieceEnv)
    private var wakeAt = 0L
    private val pieceWake = Runnable { wakeAt = 0L; invalidate() }
    private val spots = ArrayList<WidgetLayer.Spot>()
    private var spotsKey = ""
    private var spotsShown = false

    /** Moves the real Android widgets along with their pieces (only when something changed). */
    private fun syncWidgets(a: Float) {
        if (snapshotting) return
        spots.clear()
        // Hidden widgets just fade out; they're not torn down and rebuilt every time a menu covers them.
        pieces.widgetSpots(a.coerceIn(0f, 1f), spots)
        val sb = StringBuilder()
        for (s in spots) sb.append(s.id).append(',').append(s.left.toInt()).append(',').append(s.top.toInt()).append(',')
            .append(s.w).append(',').append(s.h).append(',').append((s.scale * 1000).toInt()).append(',')
            .append((s.pop * 1000).toInt()).append(',').append((s.alpha * 100).toInt()).append(';')
        val key = sb.toString()
        if (key == spotsKey) return
        spotsKey = key
        spotsShown = spots.isNotEmpty()
        host.appWidgets(ArrayList(spots))
    }

    private val editorEnv = object : PieceEditor.Env {
        override val store: Store get() = host.prefs
        override fun buzz(kind: Int) = this@ArcView.buzz(kind)
        override fun selected(uid: Int) = host.widgetSelected(uid)
        override fun dragging(on: Boolean) = host.widgetDragging(on)
        override fun changed() = host.widgetsChanged()
        override fun selectedBox(r: RectF?) = host.widgetBox(r)
        override fun keepClear(out: MutableList<RectF>) {
            // The dot and its quick apps…
            val rq = if (quickN > 0) quickRadius + quickR0 + 8f * d else cancelR + 8f * d
            out.add(RectF(ax - rq, ay - rq, ax + rq, ay + rq))
            // …and the camera.
            val cut = rootWindowInsets?.displayCutout
            if (cut != null) for (r in cut.boundingRects) {
                val z = RectF(r)
                z.offset(-offX, -offY)
                z.inset(-6f * d, -6f * d)
                if (z.bottom > 0f) out.add(z)
            }
        }
        override fun safeTop(): Float {
            val ins = rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout())
            return (ins?.top ?: (28f * d).toInt()) + 12f * d
        }
        override fun safeBottom(): Float {
            val ins = rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())
            return height - (ins?.bottom ?: (24f * d).toInt()) - 12f * d
        }
        override fun removed(p: HomeWidgets.Piece, index: Int) = host.widgetRemoved(p, index)
        override fun undoable(message: String, before: String) = host.widgetUndo(message, before)
    }
    private val editor = PieceEditor(this, pieces, editorEnv)

    private val menuEnv: HomeMenu.Env = object : HomeMenu.Env {
        override val store: Store get() = host.prefs
        override fun glassPanel(c: Canvas, r: RectF, rad: Float, a: Float) = drawGlassPanel(c, r, rad, a)
        override fun buzz(kind: Int) = this@ArcView.buzz(kind)
        override fun action(key: String) { if (key == "dot") startPlacing() else host.homeAction(key) }
        override fun toggled(key: String) {
            // Turning rain on closes the menu so you can see the rain it shows.
            if (key == "weather" && host.prefs.weatherGlass) homeMenu.close()
            invalidate()
            host.homeAction("toggled:$key")
        }
        override fun extras(): Set<String> = host.menuExtras()
        override fun safeTop(): Float = editorEnv.safeTop()
    }
    private val homeMenu: HomeMenu = HomeMenu(this, menuEnv)

    /** Editing the home widgets (Settings → Home widgets): drag, size and style the pieces. */
    var editingWidgets = false
        set(v) {
            if (field == v) return
            field = v
            if (v) {
                if (HomeWidgets.load(host.prefs) == null) {
                    // First time: start from wherever the built-in layout has everything now.
                    val roomBeside = ax - quickRadius - quickR0 - 24f * d - padX
                    HomeWidgets.save(host.prefs, pieces.defaultLayout(sHomeLayout == 0, ax, roomBeside))
                }
                editor.begin()
            } else {
                editor.end()
            }
            pieces.editing = v
            invalidate()
        }

    /** The pieces as the bar should list them (not ones on their way out). */
    fun widgetPieces(): List<HomeWidgets.Piece>? =
        HomeWidgets.load(host.prefs)?.filter { pieces.liveOrNull(it.uid)?.removing != true }

    fun selectPiece(uid: Int) = editor.select(uid)
    fun addPiece(type: Int): HomeWidgets.Piece? = editor.add(type)
    /** A drawing from the pad, [w] x [h] dp as it was drawn: at a size that leaves room beside it. */
    fun addDoodle(id: String, w: Float, h: Float) = editor.add(HomeWidgets.DOODLE) {
        it.opt.put("doodle", id).put("w", w.toDouble()).put("h", h.toDouble())
        val k = HomeWidgets.kind(HomeWidgets.DOODLE)
        it.shade = 0f // words need a soft shadow on a bright photo; a drawing looks smudged with one
        it.scale = minOf(1f, width / d * 0.5f / w, height / d * 0.24f / h).coerceIn(k.minScale, k.maxScale)
    }
    fun addAppWidgetPiece(id: Int, wDp: Float, hDp: Float, label: String) {
        editor.add(HomeWidgets.APPWIDGET) { it.w = wDp; it.h = hDp; it.opt.put("id", id).put("label", label) }
    }
    fun selectedPiece(): HomeWidgets.Piece? = editor.selectedPiece()
    /** Android widget ids your layout still uses. */
    fun widgetIdsInUse(): Set<Int> =
        HomeWidgets.load(host.prefs)?.filter { it.type == HomeWidgets.APPWIDGET }?.map { it.opt.optInt("id", -1) }?.toSet() ?: emptySet()
    fun removePiece() = editor.removeSelected()
    fun restorePiece(p: HomeWidgets.Piece, index: Int) { editor.restore(p, index); invalidate() }
    fun nudgePiece(dx: Int, dy: Int) = editor.nudge(dx, dy)
    fun nudgeDone() = editor.nudgeDone()
    fun alignPiece(v: Int) = editor.setAlign(v)
    fun vAlignPiece(v: Int) = editor.setVAlign(v)
    fun movePiece(where: Int) = editor.moveTo(where)
    fun piecesStyled() { editor.save(); invalidate() }
    fun piecePartners(p: HomeWidgets.Piece): List<HomeWidgets.Piece> = editor.partners(p)
    fun joinPiece(p: HomeWidgets.Piece, o: HomeWidgets.Piece) = editor.joinWith(p, o)
    fun separatePiece(p: HomeWidgets.Piece) = editor.separate(p)
    fun setPieceScale(p: HomeWidgets.Piece, s: Float) = editor.setScale(p, s)
    fun setPieceStretch(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?) = editor.setStretch(p, wDp, hDp)
    fun setPiecePill(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?) = editor.setPill(p, wDp, hDp)
    fun piecePillSize(p: HomeWidgets.Piece): Pair<Float, Float> = editor.pillSize(p)
    fun matchPiecePill(p: HomeWidgets.Piece, o: HomeWidgets.Piece) = editor.matchPill(p, o)
    fun matchPieceText(p: HomeWidgets.Piece, o: HomeWidgets.Piece) = editor.matchText(p, o)
    fun pieceSizeDone() = editor.sizeDone()
    fun setPiecePadding(p: HomeWidgets.Piece, xDp: Float?, yDp: Float?) = editor.setPadding(p, xDp, yDp)
    fun piecePadding(p: HomeWidgets.Piece): Pair<Float, Float> = editor.padding(p)
    fun setPieceTurn(p: HomeWidgets.Piece, v: Int) = editor.setTurn(p, v)
    fun pieceNaturalSize(p: HomeWidgets.Piece): Pair<Float, Float> = editor.naturalSize(p)

    /** Where the dot's quick apps sit, for ready-made layouts to keep clear of. */
    private fun quickZone(): RectF {
        val rq = quickRadius + quickR0 + 8f * d
        return RectF(ax - rq, ay - rq, ax + rq, ay + rq)
    }

    /** Rough shapes of ready-made layout [which], for its picture in Settings. */
    fun presetShapes(which: Int): List<HomePieces.Shape> {
        if (width == 0 || height == 0) return emptyList()
        val out = ArrayList(pieces.presetShapes(which, quickZone()))
        // And the dot, so you can see where it sits against them.
        out.add(HomePieces.Shape(ax / width, ay / height, ax / width, ay / height, 0, -1, 0))
        return out
    }

    /** Puts ready-made layout [which] on the home screen (it's yours to change from there). */
    fun applyPreset(which: Int): Boolean {
        if (width == 0) return false
        val list = pieces.presetLayout(which, quickZone())
        if (list.isEmpty()) return false
        HomeWidgets.save(host.prefs, list)
        pieces.arriving(list)
        invalidate()
        return true
    }

    private fun drawPiecesTop(c: Canvas, layout: MutableList<HomeWidgets.Piece>, a: Float) {
        pieces.editing = editingWidgets
        if (pieces.draw(c, layout, a, frameDt, frameNow)) piecesMoving = true
        if (pieces.urgent) urgentShown = true
        // Taps and holds go by the first piece of each kind.
        if (!pieces.rectOf(HomeWidgets.CLOCK, clockRect)) clockRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.DATE, dateRect)) dateRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.WEATHER, weatherRect) && !pieces.rectOf(HomeWidgets.WEATHER_DETAIL, weatherRect)) weatherRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.GLUCOSE, glucoseRect) && !pieces.rectOf(HomeWidgets.GLUCOSE_GRAPH, glucoseRect)) glucoseRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.VERSE, verseRect)) verseRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.BATTERY, batteryRect)) batteryRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.MUSIC, musicRect) && !pieces.rectOf(HomeWidgets.NOW, musicRect, true) &&
            !pieces.rectOf(HomeWidgets.PLAYER, musicRect)) musicRect.setEmpty()
        if (!pieces.rectOf(HomeWidgets.COUNTDOWN, countdownRect) && !pieces.rectOf(HomeWidgets.NOW, countdownRect, false)) countdownRect.setEmpty()
        countdownDay = host.countdown()?.day
        textBottom = pieces.bottomOfTop()
        // Real widgets sit above everything drawn here, so they get out of the way of menus and cards.
        val cover = maxOf(gCardP.value, mCardP.value, wCardP.value, bCardP.value, menuP.value, homeMenu.amount).coerceIn(0f, 1f)
        syncWidgets(a * (1f - cover))
    }

    private val pieceShadeKeys = HashMap<Int, String>()
    private val pieceShadeVals = HashMap<Int, Float>()

    /** Shade strength behind one piece (each keeps its own measurement of the photo). */
    private fun pieceShade(uid: Int, r: RectF): Float {
        if (sBackdrop != 2) return 0f
        return when (sTextShade) {
            1 -> sShadeOpacity
            2 -> 0.48f
            3 -> 0f
            else -> {
                val bmp = host.backdropBitmap() ?: return 0f
                if (scrW == 0 || width == 0) return 0f
                val lk = HomeBackdrop.look
                val q = 12f * d
                val key = "${System.identityHashCode(bmp)}|${lk.dim}|${lk.focus}|$scrW|$scrH|$offX|$offY|" +
                    "${(r.left / q).toInt()}|${(r.top / q).toInt()}|${(r.right / q).toInt()}|${(r.bottom / q).toInt()}"
                // While a piece is being dragged it keeps its shade; it's measured again once it's put down.
                if (pieceShadeKeys[uid] != key && (!pieces.isDragging(uid) || pieceShadeVals[uid] == null)) {
                    pieceShadeKeys[uid] = key
                    pieceShadeVals[uid] = try { measureShadeRect(bmp, r.left, r.top, r.right, r.bottom, lk) } catch (e: Exception) { 0f }
                }
                pieceShadeVals[uid] ?: 0f
            }
        }
    }

    private var cdWasShown = false
    private var cdShownAt = 0L
    private val nowWake = Runnable { invalidate() }
    private var verseLaidSize = 0f
    private var verseLaidLines = 0

    private fun easeOutCubic(t: Float): Float { val u = 1f - t; return 1f - u * u * u }

    private var verseLaidAlign = 0

    private fun verseLayoutFor(verse: String, w: Int, size: Float, lines: Int, align: Int = 0): android.text.StaticLayout {
        versePaint.textSize = size
        if (verseFace !== Fonts.display) {
            verseFace = Fonts.display
            versePaint.typeface = android.graphics.Typeface.create(Fonts.display, android.graphics.Typeface.ITALIC)
        }
        val cur = verseLayout
        if (cur != null && verse == verseLaidOut && w == verseLaidW && size == verseLaidSize && lines == verseLaidLines && align == verseLaidAlign) return cur
        val lay = android.text.StaticLayout.Builder.obtain(verse, 0, verse.length, versePaint, w)
            .setAlignment(when (align) { 1 -> android.text.Layout.Alignment.ALIGN_CENTER; 2 -> android.text.Layout.Alignment.ALIGN_OPPOSITE; else -> android.text.Layout.Alignment.ALIGN_NORMAL })
            .setLineSpacing(3f * d, 1f)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        verseLayout = lay
        verseLaidOut = verse
        verseLaidW = w
        verseLaidSize = size
        verseLaidLines = lines
        verseLaidAlign = align
        return lay
    }

    /** What's playing: little bars and the song. */
    private fun drawMusicLine(c: Canvas, g: Glance, y: Float, alpha: Float, hit: Boolean) {
        if (alpha <= 0.01f) return
        haloFade(alpha / max(0.01f, lineBase))
        val ma = if (g.playing) 1f else 0.45f
        for (k in musicBars.indices) {
            fill.color = Retro.withAlpha(Retro.RING[1], alpha * ma)
            val h = 12f * d * musicBars[k]
            pillRect.set(padX + k * 5f * d, y - h, padX + k * 5f * d + 3f * d, y)
            c.drawRoundRect(pillRect, 1.5f * d, 1.5f * d, fill)
        }
        datePaint.color = Retro.withAlpha(Retro.INK, alpha * 0.9f * (0.4f + 0.6f * ma))
        datePaint.textSize = 14f * d
        val shown = ell(g.trackLine, datePaint, width - 2 * padX - 24f * d)
        c.drawText(shown, padX + 22f * d, y, datePaint)
        if (hit) musicRect.set(padX - 8f * d, y - 22f * d, padX + 24f * d + datePaint.measureText(shown) + 8f * d, y + 10f * d)
        nowWidth = max(nowWidth, 22f * d + datePaint.measureText(shown))
        datePaint.textSize = 16f * d
        haloFade(1f)
    }

    /** A countdown you've pinned: a small ring that fills as the day nears, and a quiet line. */
    private fun drawCountdownLine(c: Canvas, cd: Countdowns.Line, y: Float, alpha: Float, hit: Boolean, slide: Float) {
        if (alpha <= 0.01f) return
        haloFade(alpha / max(0.01f, lineBase))
        val dx = -10f * d * slide
        val rx = padX + 6f * d + dx
        val ry = y - 5.5f * d
        val rr = 5.5f * d * (1f - 0.4f * slide)
        stroke.strokeWidth = 1.6f * d
        stroke.color = Retro.withAlpha(Retro.INK, alpha * 0.22f)
        c.drawCircle(rx, ry, rr, stroke)
        stroke.color = Retro.withAlpha(Retro.RING[1], alpha)
        cdArc.set(rx - rr, ry - rr, rx + rr, ry + rr)
        c.drawArc(cdArc, -90f, 360f * max(0.04f, cd.progress) * (1f - slide), false, stroke)
        datePaint.color = Retro.withAlpha(Retro.INK, alpha * 0.84f)
        datePaint.textSize = 14f * d
        val shown = ell(cd.text, datePaint, width - 2 * padX - 22f * d)
        c.drawText(shown, padX + 20f * d + dx, y, datePaint)
        if (hit) countdownRect.set(padX - 8f * d, y - 22f * d, padX + 22f * d + datePaint.measureText(shown) + 8f * d, y + 10f * d)
        nowWidth = max(nowWidth, 20f * d + datePaint.measureText(shown))
        datePaint.textSize = 16f * d
        haloFade(1f)
    }

    /** Draws the home screen as it is right now (no animation steps), for the calendar's frosted glass. */
    fun drawSnapshot(c: Canvas) {
        snapshotting = true
        try {
            draw(c)
        } finally {
            snapshotting = false
        }
    }

    // ---------------------------------------------------------------- weather on the glass

    private val weatherGlass = WeatherGlass(d)
    private val rainWake = Runnable { invalidate() }
    private val rainM = android.graphics.Matrix()
    private var glowAt = 0L
    private var glowAmt = 0f

    /** Raindrops / fog / sunset glow over the photo. True while drops are moving. */
    private fun drawWeatherGlass(c: Canvas, now: Long): Boolean {
        if (!sWeatherGlass || sBackdrop != 2 || placing || width == 0 || scrW == 0) {
            weatherGlass.setup(WeatherGlass.Kind.NONE, width, height, now)
            return false
        }
        weatherGlass.style = sRainStyle
        val g = host.glance
        val code = if (g.weatherAge < 3L * 60 * 60 * 1000) g.nowCode else -1
        // The look editor's preview first, then a moment's demo, then the real weather.
        val pw = if (previewWeather >= 0) previewWeather else demoWeather
        val kind = when (pw) {
            0 -> WeatherGlass.Kind.DRIZZLE
            1 -> WeatherGlass.Kind.RAIN
            2 -> WeatherGlass.Kind.STORM
            3 -> WeatherGlass.Kind.FOG
            4 -> WeatherGlass.Kind.NONE
            else -> WeatherGlass.kindFor(code)
        }
        weatherGlass.setup(kind, width, height, now)
        var moving = false
        if (weatherGlass.raining) {
            val photo = host.backdropBitmap() ?: return false
            if (!snapshotting) moving = weatherGlass.step(now)
            photoToView(photo, rainM)
            weatherGlass.draw(c, photo, rainM, HomeBackdrop.look.dim, now)
        }
        val glow = when {
            pw == 4 -> 1f
            pw >= 0 -> 0f
            code in 0..2 -> sunsetGlow()
            else -> 0f
        }
        weatherGlass.drawAtmosphere(c, kind == WeatherGlass.Kind.FOG, glow)
        return moving
    }

    /** Maps the photo onto this view exactly as the wallpaper shows it (and follows our own zoom). */
    private fun photoToView(photo: Bitmap, out: android.graphics.Matrix) {
        val vw = scrW.toFloat()
        val vh = scrH.toFloat()
        HomeBackdrop.fit(photo.width, photo.height, vw, vh, fitTmp)
        out.setTranslate(-fitTmp[1], -fitTmp[2])
        out.postScale(fitTmp[0], fitTmp[0])
        val ws = HomeBackdrop.wallpaperScale()
        out.postScale(ws, ws, vw / 2f, vh / 2f)
        out.postTranslate(-offX, -offY)
        if (bgZoom != 1f) out.postScale(bgZoom, bgZoom, bgPx, bgPy)
    }

    /** 0..1: a warm glow peaking just before sunset (worked out once a minute). */
    private fun sunsetGlow(): Float {
        val nowMs = System.currentTimeMillis()
        if (nowMs - glowAt < 60_000L) return glowAmt
        glowAt = nowMs
        val p = host.prefs
        val cal = java.util.Calendar.getInstance()
        val set = Night.sunTimes(p.lastLat, p.lastLon, cal).second
        val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60f + cal.get(java.util.Calendar.MINUTE)
        glowAmt = (1f - abs(m - (set - 12f)) / 42f).coerceIn(0f, 1f)
        return glowAmt
    }

    // ---------------------------------------------------------------- clock behind the subject

    private var subjLayer: Bitmap? = null
    private var subjKey = ""
    private var subjTop = 0f
    private val subjPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstIn = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
    private val srcAtop = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_ATOP)

    /**
     * The photo's subject, cut out and drawn over the clock so the clock sits behind it. It's an
     * exact copy of the wallpaper there (same crop, dim, vignette and grain), so it's invisible
     * except where it covers the digits. It steps aside while we zoom the photo ourselves.
     */
    private fun drawSubjectOverClock(c: Canvas, a: Float, arr: Float, shade: Float, bandTop: Float, bandBottom: Float) {
        val layer = subjectLayer(bandTop, bandBottom) ?: return
        val za = (1f - abs(bgZoom - 1f) / 0.004f).coerceIn(0f, 1f)
        if (za < 0.01f) return
        // The text block slides a little as it arrives; the subject belongs to the photo and doesn't.
        val shift = -14f * d * (1f - a) + 8f * d * (1f - arr)
        val y0 = subjTop - shift
        subjPaint.alpha = (255 * za).toInt()
        val filmOn = sFilm && (filmMorning > 0.01f || filmWarm > 0.01f || filmNight > 0.01f)
        if (shade > 0.01f || filmOn) {
            // The shade behind the text (and the day's tint) cover the subject the same as everything around it.
            val sc = c.saveLayer(0f, y0, width.toFloat(), y0 + layer.height, null)
            c.drawBitmap(layer, 0f, y0, subjPaint)
            if (filmOn) drawFilm(c, srcAtop)
            if (shade > 0.01f) {
                shadePaint.xfermode = srcAtop
                drawTextShade(c, shade)
                shadePaint.xfermode = null
            }
            c.restoreToCount(sc)
        } else {
            c.drawBitmap(layer, 0f, y0, subjPaint)
        }
    }

    private fun subjectLayer(bandTop: Float, bandBottom: Float): Bitmap? {
        if (!sClockBehind || sBackdrop != 2 || scrW == 0 || width == 0) return null
        val photo = host.backdropBitmap() ?: return null
        val mask = SubjectMask.forPhoto(photo) ?: return null
        val lk = HomeBackdrop.look
        val ws = HomeBackdrop.wallpaperScale()
        val key = "${System.identityHashCode(photo)}|${System.identityHashCode(mask)}|$scrW|$scrH|$offX|$offY|$width|$ws|" +
            "${lk.dim}|${lk.grain}|${lk.vignette}|${lk.focus}|${bandTop.toInt()}|${bandBottom.toInt()}"
        if (key == subjKey) return subjLayer
        if (liveAdjusting && subjLayer != null) return subjLayer // rebuilt when the slider's let go
        subjKey = key
        subjTop = bandTop
        subjLayer = try { buildSubject(photo, mask, bandTop, bandBottom, ws) } catch (e: Throwable) { null }
        return subjLayer
    }

    /** The wallpaper over the clock's band, as on screen, keeping only the subject. Null if it doesn't reach up there. */
    private fun buildSubject(photo: Bitmap, mask: Bitmap, top: Float, bottom: Float, ws: Float): Bitmap? {
        val lh = (bottom - top).toInt()
        if (lh <= 0) return null
        val out = Bitmap.createBitmap(width, lh, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        // Screen → this band, then the same enlargement Android gives the wallpaper.
        c.translate(-offX, -(top + offY))
        c.scale(ws, ws, scrW / 2f, scrH / 2f)
        HomeBackdrop.drawOn(c, photo, 2, scrW, scrH)
        val src = Rect()
        HomeBackdrop.crop(photo, scrW, scrH, src)
        val f = mask.width / photo.width.toFloat()
        val msrc = Rect((src.left * f).toInt(), (src.top * f).toInt(), (src.right * f).toInt(), (src.bottom * f).toInt())
        c.drawBitmap(mask, msrc, android.graphics.RectF(0f, 0f, scrW.toFloat(), scrH.toFloat()),
            Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = dstIn })
        // Skip it entirely if the subject doesn't reach the clock.
        val step = max(1, (6f * d).toInt())
        for (y in 0 until lh step step) for (x in 0 until width step step) {
            if ((out.getPixel(x, y) ushr 24) > 40) return out
        }
        out.recycle()
        return null
    }

    // ---------------------------------------------------------------- shade behind the text

    /** Bottom of the clock/info/verse block (from the last frame), for sizing the shade. */
    private var textBottom = 0f
    private var shadeKey = ""
    private var shadeAuto = 0f
    private val shadeSrc = Rect()
    private val shadeM = android.graphics.Matrix()
    private val shadePaint = Paint().apply {
        shader = android.graphics.RadialGradient(
            0f, 0f, 1f,
            intArrayOf(Retro.BG, Retro.withAlpha(Retro.BG, 0.92f), Retro.withAlpha(Retro.BG, 0.5f), Retro.withAlpha(Retro.BG, 0f)),
            floatArrayOf(0f, 0.5f, 0.78f, 1f), Shader.TileMode.CLAMP,
        )
    }

    /** How strong the shade is (0–0.5): fixed for Soft/Strong; for Auto, just enough for the photo under the text. */
    private fun textShade(): Float {
        if (sBackdrop != 2) return 0f
        return when (sTextShade) {
            1 -> sShadeOpacity
            2 -> 0.48f
            3 -> 0f
            else -> autoShade()
        }
    }

    private fun autoShade(): Float {
        val bmp = host.backdropBitmap() ?: return 0f
        if (scrW == 0 || width == 0) return 0f
        val lk = HomeBackdrop.look
        val bottom = if (textBottom > 0f) textBottom else topY + 240f * d
        val key = "${System.identityHashCode(bmp)}|${lk.dim}|${lk.focus}|$scrW|$scrH|$offX|$offY|$width|${(bottom / (24f * d)).toInt()}"
        if (key == shadeKey) return shadeAuto
        shadeKey = key
        shadeAuto = try { measureShade(bmp, bottom, lk) } catch (e: Exception) { 0f }
        return shadeAuto
    }

    /**
     * Looks at the photo right under the text (its brighter parts, after the dim) and works out how
     * much shade brings it down to an easy-to-read level. Dark photos get none.
     */
    private fun measureShade(bmp: Bitmap, bottom: Float, lk: HomeBackdrop.Look): Float {
        HomeBackdrop.crop(bmp, scrW, scrH, shadeSrc)
        val ws = HomeBackdrop.wallpaperScale()
        fun px(vx: Float): Int {
            val sx = scrW / 2f + (vx + offX - scrW / 2f) / ws
            return (shadeSrc.left + sx / scrW * shadeSrc.width()).toInt().coerceIn(0, bmp.width - 1)
        }
        fun py(vy: Float): Int {
            val sy = scrH / 2f + (vy + offY - scrH / 2f) / ws
            return (shadeSrc.top + sy / scrH * shadeSrc.height()).toInt().coerceIn(0, bmp.height - 1)
        }
        val l = px(padX)
        val r = px(padX + (width - 2 * padX) * 0.84f)
        val t = py(topY - 10f * d)
        val b = py(bottom)
        if (r - l < 4 || b - t < 4) return 0f
        val region = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
        val small = Bitmap.createScaledBitmap(region, 32, 24, true)
        val pix = IntArray(32 * 24)
        small.getPixels(pix, 0, 32, 0, 0, 32, 24)
        val lum = FloatArray(pix.size) { i ->
            val p = pix[i]
            (0.2126f * ((p shr 16) and 255) + 0.7152f * ((p shr 8) and 255) + 0.0722f * (p and 255)) / 255f
        }
        lum.sort()
        val bright = lum[(lum.size * 0.7f).toInt()]
        val behind = bright * (1f - lk.dim) + 0.05f * lk.dim
        val need = 1f - 0.2f / max(behind, 0.01f)
        return if (need < 0.06f) 0f else need.coerceAtMost(0.5f)
    }

    private val shadeKeys = arrayOf("", "")
    private val shadeVals = floatArrayOf(0f, 0f)

    /** Shade strength for any block of text ([slot] keeps each block's measurement apart). */
    private fun textShadeRect(slot: Int, l: Float, t: Float, r: Float, b: Float): Float {
        if (sBackdrop != 2) return 0f
        return when (sTextShade) {
            1 -> sShadeOpacity
            2 -> 0.48f
            3 -> 0f
            else -> {
                val bmp = host.backdropBitmap() ?: return 0f
                if (scrW == 0 || width == 0) return 0f
                val lk = HomeBackdrop.look
                val key = "${System.identityHashCode(bmp)}|${lk.dim}|${lk.focus}|$scrW|$scrH|$offX|$offY|${(l / (12f * d)).toInt()}|${(t / (12f * d)).toInt()}|${(r / (12f * d)).toInt()}|${(b / (12f * d)).toInt()}"
                if (shadeKeys[slot] != key) {
                    shadeKeys[slot] = key
                    shadeVals[slot] = try { measureShadeRect(bmp, l, t, r, b, lk) } catch (e: Exception) { 0f }
                }
                shadeVals[slot]
            }
        }
    }

    private fun measureShadeRect(bmp: Bitmap, l0: Float, t0: Float, r0: Float, b0: Float, lk: HomeBackdrop.Look): Float {
        HomeBackdrop.crop(bmp, scrW, scrH, shadeSrc)
        val ws = HomeBackdrop.wallpaperScale()
        fun px(vx: Float): Int {
            val sx = scrW / 2f + (vx + offX - scrW / 2f) / ws
            return (shadeSrc.left + sx / scrW * shadeSrc.width()).toInt().coerceIn(0, bmp.width - 1)
        }
        fun py(vy: Float): Int {
            val sy = scrH / 2f + (vy + offY - scrH / 2f) / ws
            return (shadeSrc.top + sy / scrH * shadeSrc.height()).toInt().coerceIn(0, bmp.height - 1)
        }
        val l = px(l0); val r = px(r0); val t = py(t0); val b = py(b0)
        if (r - l < 4 || b - t < 4) return 0f
        val small = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, l, t, r - l, b - t), 32, 24, true)
        val pix = IntArray(32 * 24)
        small.getPixels(pix, 0, 32, 0, 0, 32, 24)
        val lum = FloatArray(pix.size) { i ->
            val p = pix[i]
            (0.2126f * ((p shr 16) and 255) + 0.7152f * ((p shr 8) and 255) + 0.0722f * (p and 255)) / 255f
        }
        lum.sort()
        val bright = lum[(lum.size * 0.7f).toInt()]
        val behind = bright * (1f - lk.dim) + 0.05f * lk.dim
        val need = 1f - 0.2f / max(behind, 0.01f)
        return if (need < 0.06f) 0f else need.coerceAtMost(0.5f)
    }

    /** A soft oval of shade behind any block of text. */
    private fun drawTextShadeRect(c: Canvas, s: Float, left: Float, top: Float, right: Float, bottom: Float) {
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rx = (right - left) / 2f * 1.35f
        val ry = (bottom - top) / 2f * 1.45f
        shadeM.setScale(rx, ry)
        shadeM.postTranslate(cx, cy)
        shadePaint.shader.setLocalMatrix(shadeM)
        shadePaint.alpha = (255 * s).toInt().coerceIn(0, 255)
        c.drawRect(cx - rx, cy - ry, cx + rx, cy + ry, shadePaint)
    }

    /** A soft oval of shade behind the text block, fading out well before any edge. */
    private fun drawTextShade(c: Canvas, s: Float) {
        val left = padX
        val right = padX + (width - 2 * padX) * 0.84f
        val top = topY - 6f * d
        val bottom = max(if (textBottom > 0f) textBottom else topY + 240f * d, top + 120f * d)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rx = (right - left) / 2f * 1.35f
        val ry = (bottom - top) / 2f * 1.45f
        shadeM.setScale(rx, ry)
        shadeM.postTranslate(cx, cy)
        shadePaint.shader.setLocalMatrix(shadeM)
        shadePaint.alpha = (255 * s).toInt().coerceIn(0, 255)
        c.drawRect(cx - rx, cy - ry, cx + rx, cy + ry, shadePaint)
    }

    /** The halo strength now in use (so a fading line can fade its halo with it). */
    private var shadowS = 0f

    private fun haloFade(fade: Float) {
        if (shadowS <= 0.01f) return
        datePaint.setShadowLayer(7f * d, 0f, 1f * d, Retro.withAlpha(Retro.BG, min(0.8f, shadowS * 1.5f) * fade.coerceIn(0f, 1f)))
    }

    private fun setTextShadows(s: Float) {
        if (HomeBackdrop.soft) return // blurred halos stop the emulator the screenshots run on
        shadowS = s
        val col = Retro.withAlpha(Retro.BG, min(0.8f, s * 1.5f))
        // Not the clock: its digits roll one by one inside a clip, which cut the halo off mid-roll
        // (it popped back when the minute finished). The big digits read fine on the shade alone.
        datePaint.setShadowLayer(7f * d, 0f, 1f * d, col)
        hintPaint.setShadowLayer(6f * d, 0f, 1f * d, col)
        versePaint.setShadowLayer(7f * d, 0f, 1f * d, col)
    }

    private fun clearTextShadows() {
        shadowS = 0f
        datePaint.clearShadowLayer()
        hintPaint.clearShadowLayer()
        versePaint.clearShadowLayer()
    }

    private var gTextKey = ""
    private var gText = ""
    /** "142 →" (plus its age once stale), rebuilt only when something in it changes. */
    private fun glucoseText(gl: Glucose, stale: Boolean, ageMin: Int): String {
        val key = "${gl.value}|${gl.trend}|$stale|${if (stale) ageMin else 0}"
        if (key != gTextKey) { gTextKey = key; gText = gl.label(stale, ageMin) }
        return gText
    }

    /** Low and high use fixed warning colors, whatever the ring colors are. */
    private fun glucoseColor(v: Int?): Int {
        val gl = host.glucose
        return when {
            v == null -> Retro.INK
            v < sLow -> Retro.RETRO_RING[3]
            v > sHigh -> Retro.RETRO_RING[1]
            else -> Retro.INK
        }
    }

    private fun drawDragTop(c: Canvas) {
        val a = topFade.value.coerceIn(0f, 1f)
        if (a <= 0.01f) return
        c.save()
        c.translate(0f, 14f * d * (1f - a))
        val slotApp = if (cat >= 0 && slot >= 0) slotAppAt(cat, slot) else null
        val canceling = cat < 0 && !armSearch && movedOut && fingerDist < cancelR
        val inFolder = if (folderInDrag) folder else null
        val folderPick = inFolder?.apps?.getOrNull(folderSel)
        val crumb = when {
            inFolder != null -> "${sNames[folderRing]} · ${inFolder.name}"
            cat >= 0 -> sNames[cat]
            armCamera -> "camera"
            armSearch -> "search"
            else -> "choose a ring"
        }
        val slotFold = if (cat >= 0 && slot >= 0) folderAt(cat, slot) else null
        val label = when {
            inFolder != null -> folderPick?.label ?: inFolder.name
            slotFold != null -> slotFold.name
            cat >= 0 && slot >= 0 -> slotApp?.label ?: "Empty"
            cat >= 0 -> sNames[cat]
            armCamera -> "Camera"
            armSearch -> "Search"
            canceling -> "Cancel"
            else -> "· · ·"
        }
        val sub = when {
            inFolder != null && folderPick != null -> "let go to open"
            inFolder != null -> "slide to an app · back to leave the folder"
            slotFold != null -> "hold to open it here · or let go"
            cat >= 0 && slot >= 0 && slotApp != null && editArmed -> "let go to swap or clear"
            cat >= 0 && slot >= 0 && slotApp != null && sLock -> "let go to open"
            cat >= 0 && slot >= 0 && slotApp != null -> "let go to open · hold to change"
            cat >= 0 && slot >= 0 -> "let go to pick an app for this slot"
            cat >= 0 -> slotAppAt(cat, 0)?.let { "let go: ${it.label} · slide out · back to switch" } ?: "slide out to fill a slot · back to switch"
            armCamera -> "let go to open the camera"
            armSearch -> "let go to search"
            canceling -> "let go to close"
            else -> "slide to a ring · ↑ search · ↓ camera"
        }
        val color = if (inFolder != null) Retro.RING[folderRing] else if (cat >= 0) Retro.RING[cat] else Retro.INK
        // Crossfade: when the words change, the old ones drift up and fade while the new ones settle in.
        if (crumb != curCrumb || label != curLabel || sub != curSub) {
            if (curLabel.isNotEmpty() && a > 0.5f) {
                oldCrumb = curCrumb; oldLabel = curLabel; oldSub = curSub; oldColor = curColor
                textSwap.snap(0f)
                textSwap.to(1f)
            } else {
                textSwap.snap(1f)
            }
            curCrumb = crumb; curLabel = label; curSub = sub
            curTop = "${timeText()} · $crumb"
            oldTop = if (oldCrumb.isEmpty()) "" else "${timeText()} · $oldCrumb"
        }
        curColor = color
        val t = textSwap.value.coerceIn(0f, 1f)
        if (t < 0.99f) drawTopWords(c, oldTop, oldLabel, oldSub, oldColor, a * (1f - t), -7f * d * t)
        drawTopWords(c, curTop, curLabel, curSub, curColor, a * t, 7f * d * (1f - t))
        c.restore()
    }

    private var curCrumb = ""
    private var curLabel = ""
    private var curSub = ""
    private var curTop = ""
    private var curColor = Retro.INK
    private var oldCrumb = ""
    private var oldLabel = ""
    private var oldSub = ""
    private var oldTop = ""
    private var oldColor = Retro.INK
    private val textSwap = Spring(1f, 260f, 1f)

    private fun drawTopWords(c: Canvas, top: String, label: String, sub: String, color: Int, a: Float, dy: Float) {
        if (a <= 0.01f) return
        datePaint.color = Retro.withAlpha(Retro.DIM, a)
        datePaint.textSize = 13f * d
        c.drawText(top, padX, topY + 14f * d, datePaint)
        labelPaint.color = Retro.withAlpha(color, a)
        val shown = ell(label, labelPaint, width - 2 * padX)
        c.drawText(shown, padX - 2f * d, topY + 82f * d + dy, labelPaint)
        datePaint.color = Retro.withAlpha(Retro.DIM, a)
        datePaint.textSize = 15f * d
        c.drawText(sub, padX, topY + 116f * d + dy * 0.6f, datePaint)
        datePaint.textSize = 16f * d
    }

    private fun computePhotoGlass(): Boolean {
        if (sBackdrop != 2) return false
        val photo = host.backdropBitmap() ?: return false
        if (host.backdropBlurred() == null) return false
        prepareGlass(photo)
        return glassShader != null
    }

    private fun drawRings(c: Canvas, now: Long) {
        val b = bloom.value
        if (b <= 0.005f) return
        val a = b.coerceIn(0f, 1f)
        val r = slotRadius * (0.5f + 0.5f * b)
        val style = sRingStyle
        val glass = glassOn
        when {
            style == 5 -> {
                // Discs only: no band, just a faint arc the frosted discs sit on.
                stroke.color = Retro.withAlpha(Retro.INK, 0.12f * a)
                stroke.strokeWidth = 1f * d
                c.drawCircle(ax, ay, r, stroke)
            }
            style == 2 -> {
                stroke.color = Retro.withAlpha(Retro.INK, 0.18f * a)
                stroke.strokeWidth = 1f * d
                c.drawCircle(ax, ay, r - 30f * d, stroke)
                c.drawCircle(ax, ay, r + 30f * d, stroke)
            }
            glass && style == 0 -> {
                // Crisp frosted band that acts like a lens: the photo behind it is magnified a little,
                // more while it's still blooming, then it settles.
                val k = 1.05f + 0.1f * (1f - a)
                lensM.set(glassBase)
                lensM.postScale(k, k, ax, ay)
                bandShader?.setLocalMatrix(lensM)
                glassPaint.alpha = (255 * a).toInt()
                glassPaint.strokeWidth = 60f * d
                glassPaint.colorFilter = glassDiscFilter
                c.drawCircle(ax, ay, r, glassPaint)
                frost({ p ->
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = 60f * d
                    c.drawCircle(ax, ay, r, p)
                    p.style = Paint.Style.FILL
                }, a)
                // Light bent through the thick inner edge: a faint bright line just inside it.
                stroke.color = Retro.withAlpha(Color.WHITE, 0.07f * a)
                stroke.strokeWidth = 3f * d
                c.drawCircle(ax, ay, r - 26f * d, stroke)
                stroke.color = Retro.withAlpha(Retro.INK, 0.12f * a)
                stroke.strokeWidth = 1f * d
                c.drawCircle(ax, ay, r - 30f * d, stroke)
                stroke.color = Retro.withAlpha(Retro.INK, 0.07f * a)
                c.drawCircle(ax, ay, r + 30f * d, stroke)
                glintCircle(c, ax, ay, r - 30f * d, a, 1.4f)
                glintCircle(c, ax, ay, r + 30f * d, a * 0.8f, 1.2f)
            }
            glass && style == 4 -> {
                // One frosted pane behind everything, with a crisp edge.
                val pr = r + 40f * d
                glassFill.alpha = (255 * a).toInt()
                c.drawCircle(ax, ay, pr, glassFill)
                fill.color = Retro.withAlpha(Retro.BG, 0.25f * a)
                c.drawCircle(ax, ay, pr, fill)
                stroke.color = Retro.withAlpha(Retro.INK, 0.2f * a)
                stroke.strokeWidth = 1f * d
                c.drawCircle(ax, ay, pr, stroke)
            }
            glass -> {
                // Soft glass: the band melts into the photo, longer fade outside.
                val inner = max(1f, r - 48f * d)
                val outer = r + 70f * d
                val mask = android.graphics.RadialGradient(
                    ax, ay, outer,
                    intArrayOf(0x00000000, 0xFF000000.toInt(), 0xFF000000.toInt(), 0x00000000),
                    floatArrayOf(inner / outer, (r - 24f * d) / outer, (r + 14f * d) / outer, 1f),
                    Shader.TileMode.CLAMP,
                )
                bandPaint.shader = android.graphics.ComposeShader(glassShader!!, mask, android.graphics.PorterDuff.Mode.DST_IN)
                bandPaint.colorFilter = glassFilter
                bandPaint.alpha = (255 * a).toInt()
                c.drawCircle(ax, ay, outer, bandPaint)
            }
            else -> {
                stroke.color = Retro.withAlpha(Retro.BAND, a * (if (style == 0) 0.8f else 0.95f))
                stroke.strokeWidth = 60f * d
                c.drawCircle(ax, ay, r, stroke)
            }
        }
        drawSweep(c, r, a, now)
        if (!glass) {
            stroke.color = Retro.withAlpha(Retro.GUIDE, a)
            stroke.strokeWidth = 1f * d
            c.drawCircle(ax, ay, catRadius * (0.4f + 0.6f * b), stroke)
            if (dragging) {
                stroke.color = Retro.withAlpha(Retro.GUIDE, a * 0.8f)
                c.drawCircle(ax, ay, cancelR, stroke)
            }
        }
    }

    /** One soft sweep of light along the band as it blooms, top to bottom. */
    private fun drawSweep(c: Canvas, r: Float, a: Float, now: Long) {
        if (!dragging || sRingStyle == 2 || sRingStyle == 5) return
        val t = (now - sweepStart) / (SWEEP_MS / speed)
        if (t <= 0f || t >= 1f) return
        val sh = sweepShader ?: android.graphics.SweepGradient(
            ax, ay,
            intArrayOf(
                Retro.withAlpha(Color.WHITE, 0.6f), Retro.withAlpha(Color.WHITE, 0.22f), Color.TRANSPARENT,
                Color.TRANSPARENT, Retro.withAlpha(Color.WHITE, 0.22f), Retro.withAlpha(Color.WHITE, 0.6f),
            ),
            floatArrayOf(0f, 0.022f, 0.06f, 0.94f, 0.978f, 1f),
        ).also { sweepShader = it }
        val e = t * t * (3f - 2f * t)
        val fan = lerp(slotSpan() + 24f, -slotSpan() - 24f, e)
        val ang = fan + tilt
        sweepM.setRotate(if (side > 0) 180f + ang else -ang, ax, ay)
        sh.setLocalMatrix(sweepM)
        sweepPaint.shader = sh
        sweepPaint.strokeWidth = 60f * d
        sweepPaint.alpha = (255 * a * sin(Math.PI * t).toFloat() * (if (glassOn) 0.5f else 0.28f)).toInt().coerceIn(0, 255)
        c.drawCircle(ax, ay, r, sweepPaint)
    }

    private fun prepareGlass(photo: Bitmap) {
        val g = host.backdropBlurred() ?: return
        if (glassSrc === g && glassShader != null && glassSmall === photo && glassW == width && glassH == height) return
        if (scrW == 0) return
        glassSrc = g
        glassSmall = photo
        glassW = width
        glassH = height
        val vw = scrW.toFloat()
        val vh = scrH.toFloat()
        HomeBackdrop.fit(photo.width, photo.height, vw, vh, fitTmp)
        val s = fitTmp[0]
        val sx = fitTmp[1]
        val sy = fitTmp[2]
        val f = g.width.toFloat() / photo.width
        glassBase0.setTranslate(-sx * f, -sy * f)
        glassBase0.postScale(s / f, s / f)
        val ws = HomeBackdrop.wallpaperScale()
        glassBase0.postScale(ws, ws, vw / 2f, vh / 2f)
        glassBase0.postTranslate(-offX, -offY)
        glassBase.set(glassBase0)
        glassZoomApplied = -1f
        val shader = BitmapShader(g, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(glassBase)
        glassShader = shader
        glassFill.shader = shader
        glassFill.colorFilter = glassDiscFilter
        val band = BitmapShader(g, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        band.setLocalMatrix(glassBase)
        bandShader = band
        glassPaint.shader = band
    }

    /** Keeps the frosted glass lined up with the photo while it zooms. */
    private fun zoomGlass() {
        if (abs(bgZoom - glassZoomApplied) < 0.0005f) return
        glassZoomApplied = bgZoom
        glassBase.set(glassBase0)
        if (bgZoom != 1f) glassBase.postScale(bgZoom, bgZoom, bgPx, bgPy)
        glassShader?.setLocalMatrix(glassBase)
        bandShader?.setLocalMatrix(glassBase)
    }

    /**
     * Runs [block] with the frosted photo lined up with the screen even when the canvas is moved,
     * scaled or squashed (bubbles rising, the menu popping): it undoes the canvas transform for the shader only.
     */
    @Suppress("DEPRECATION")
    private inline fun aligned(c: Canvas, block: () -> Unit) {
        val sh = glassShader
        c.getMatrix(canvasM)
        if (sh == null || canvasM.isIdentity) {
            block()
        } else {
            canvasM.invert(invM)
            alignM.set(glassBase)
            alignM.postConcat(invM)
            sh.setLocalMatrix(alignM)
            block()
            sh.setLocalMatrix(glassBase)
        }
    }

    /** A round backing for an app: frosted glass over a photo, or a dark chip otherwise. */
    private fun drawDisc(c: Canvas, x: Float, y: Float, r: Float, a: Float, sel: Float, accent: Int, glass: Boolean, faint: Boolean = false) {
        val s = sel.coerceIn(0f, 1f)
        if (glass) {
            glassFill.alpha = (255 * a * (if (faint) 0.6f else 1f)).toInt()
            aligned(c) { c.drawCircle(x, y, r, glassFill) }
            frost({ p -> c.drawCircle(x, y, r, p) }, a * (if (faint) 0.5f else 1f))
            if (s > 0.01f) {
                fill.color = Retro.withAlpha(accent, a * 0.38f * s)
                c.drawCircle(x, y, r, fill)
            }
            stroke.color = Retro.withAlpha(Retro.blend(Retro.INK, accent, s), a * (0.14f + 0.6f * s))
            stroke.strokeWidth = (1f + 1.5f * s) * d
            c.drawCircle(x, y, r, stroke)
            glintCircle(c, x, y, r, a * (1f + 0.6f * s), 1.3f + 0.9f * s)
            // A specular highlight like light on a glass bead.
            if (s > 0.02f) unitShade(c, specShader, x - r * 0.38f, y - r * 0.42f, r * 0.55f, s * a)
        } else {
            fill.color = Retro.withAlpha(Retro.blend(Retro.CHIP, accent, 0.4f * s), a * (if (faint) 0.5f else 1f))
            c.drawCircle(x, y, r, fill)
            stroke.color = Retro.withAlpha(accent, a * (0.3f + 0.7f * s))
            stroke.strokeWidth = (1.5f + 1.5f * s) * d
            c.drawCircle(x, y, r, stroke)
        }
    }

    /**
     * A frosted panel in the same glass as the app list and Settings: the blurred photo, a dark
     * veil, fine grain, a hairline edge and a glint. Without a photo it's the plain dark sheet.
     */
    private fun drawGlassPanel(c: Canvas, r: RectF, rad: Float, a: Float) {
        val sh = glassShader
        if (photoGlass && sh != null) {
            panelPaint.shader = sh
            panelPaint.alpha = (255 * a).toInt().coerceIn(0, 255)
            aligned(c) { c.drawRoundRect(r, rad, rad, panelPaint) }
            fill.color = Retro.withAlpha(Retro.BG, GlassDrawable.VEIL * a)
            c.drawRoundRect(r, rad, rad, fill)
            ensureGrain()
            frostGrain.shader = grainPaint.shader
            frostGrain.alpha = (Glass.GRAIN * a).toInt().coerceIn(0, 255)
            c.drawRoundRect(r, rad, rad, frostGrain)
            fill.color = Retro.withAlpha(Retro.INK, 0.05f * a)
            c.drawRoundRect(r, rad, rad, fill)
        } else {
            fill.color = Retro.withAlpha(Retro.SHEET, a)
            c.drawRoundRect(r, rad, rad, fill)
        }
        stroke.color = Retro.withAlpha(Retro.INK, 0.16f * a)
        stroke.strokeWidth = 1f * d
        c.drawRoundRect(r, rad, rad, stroke)
        // Glint: the 1×1 gradient stretched so it runs from the top-left corner into the panel.
        glintPaint.strokeWidth = 1.3f * d
        unitM.setScale(r.width() * 0.47f, r.height() * 0.33f)
        unitM.postTranslate(r.left + r.width() * 0.47f, r.top + r.height() * 0.33f)
        glintShader.setLocalMatrix(unitM)
        glintPaint.shader = glintShader
        glintPaint.alpha = (255 * a * 0.85f).toInt().coerceIn(0, 255)
        c.drawRoundRect(r, rad, rad, glintPaint)
        glintPaint.shader = null
        glintPaint.alpha = 255
    }

    /** The same frosted glass as [drawGlassPanel], in any shape (two pills flowing into one). */
    private fun drawGlassPath(c: Canvas, path: android.graphics.Path, r: RectF, a: Float) {
        val sh = glassShader
        if (photoGlass && sh != null) {
            panelPaint.shader = sh
            panelPaint.alpha = (255 * a).toInt().coerceIn(0, 255)
            aligned(c) { c.drawPath(path, panelPaint) }
            fill.color = Retro.withAlpha(Retro.BG, GlassDrawable.VEIL * a)
            c.drawPath(path, fill)
            ensureGrain()
            frostGrain.shader = grainPaint.shader
            frostGrain.alpha = (Glass.GRAIN * a).toInt().coerceIn(0, 255)
            c.drawPath(path, frostGrain)
            fill.color = Retro.withAlpha(Retro.INK, 0.05f * a)
            c.drawPath(path, fill)
        } else {
            fill.color = Retro.withAlpha(Retro.SHEET, a)
            c.drawPath(path, fill)
        }
        stroke.color = Retro.withAlpha(Retro.INK, 0.16f * a)
        stroke.strokeWidth = 1f * d
        c.drawPath(path, stroke)
        glintPaint.strokeWidth = 1.3f * d
        unitM.setScale(r.width() * 0.47f, r.height() * 0.33f)
        unitM.postTranslate(r.left + r.width() * 0.47f, r.top + r.height() * 0.33f)
        glintShader.setLocalMatrix(unitM)
        glintPaint.shader = glintShader
        glintPaint.alpha = (255 * a * 0.85f).toInt().coerceIn(0, 255)
        c.drawPath(path, glintPaint)
        glintPaint.shader = null
        glintPaint.alpha = 255
    }

    private var folderShown: FolderInfo? = null

    private fun drawFolder(c: Canvas) {
        val f = folderShown ?: return
        val p = folderP.value
        val color = Retro.RING[folderRing]
        // Title, hint and an Edit button, only once you've let go (mid-drag the top shows what you're on).
        val a = p.coerceIn(0f, 1f) * (1f - topFade.value.coerceIn(0f, 1f))
        if (a > 0.01f) {
            labelPaint.color = Retro.withAlpha(color, a)
            c.drawText(ell(f.name, labelPaint, width - 2 * padX), padX - 2f * d, topY + 82f * d, labelPaint)
            datePaint.color = Retro.withAlpha(Retro.DIM, a)
            datePaint.textSize = 15f * d
            c.drawText("tap an app · tap anywhere else to close", padX, topY + 116f * d, datePaint)
            datePaint.textSize = 16f * d
            val pw = 84f * d
            val ph = 38f * d
            folderEditRect.set(padX, topY + 136f * d, padX + pw, topY + 136f * d + ph)
            if (folderEditDown) {
                fill.color = Retro.withAlpha(Retro.INK, 0.16f * a)
                c.drawRoundRect(folderEditRect, ph / 2f, ph / 2f, fill)
            }
            stroke.color = Retro.withAlpha(Retro.INK, 0.35f * a)
            stroke.strokeWidth = 1.2f * d
            c.drawRoundRect(folderEditRect, ph / 2f, ph / 2f, stroke)
            hintPaint.color = Retro.withAlpha(Retro.INK, a)
            hintPaint.textAlign = Paint.Align.CENTER
            hintPaint.getFontMetrics(fmCache)
            c.drawText("EDIT", folderEditRect.centerX(), folderEditRect.centerY() - (fmCache.ascent + fmCache.descent) / 2f, hintPaint)
            hintPaint.textAlign = Paint.Align.LEFT
        } else {
            folderEditRect.setEmpty()
        }
        val n = f.apps.size
        for (k in 0 until min(n, maxSlots)) {
            val rise = folderRise[k].value
            if (rise <= 0.01f) continue
            val at = folderPt(k, n, tmpPt)
            val pressed = if (folder != null && folderDown == k) 1f else 0f
            val sel = max(pressed, folderSelS[k].value)
            // Same as ring slots: the one under your thumb lifts outward and grows.
            val lift = 14f * d * sel.coerceIn(0f, 1.15f)
            val x = at.x + (at.x - ax) / slotRadius * lift
            val y = at.y + (at.y - ay) / slotRadius * lift
            val radius = slotR0 * (1f + 0.22f * sel)
            val ba = (rise * 1.8f).coerceIn(0f, 1f)
            bubbleUnder(c, x, y, radius, rise, ba)
            if (sel > 0.02f) unitShade(c, haloFor(color), x, y, radius * 1.9f, sel.coerceIn(0f, 1f) * ba)
            val scale = 0.35f + 0.65f * rise.coerceAtLeast(0f)
            c.save()
            c.scale(scale, scale, x, y)
            val t = (frameNow - folderSelSince[k]) / 1000f
            if (folderSelS[k].value > 0.02f && t in 0f..0.7f) {
                val w = (kotlin.math.exp(-t * 6.5f) * sin(t * 30.0).toFloat()) * 0.13f * folderSelS[k].value.coerceIn(0f, 1f)
                val ang = Math.toDegrees(atan2((y - ay).toDouble(), (x - ax).toDouble())).toFloat()
                c.rotate(ang, x, y)
                c.scale(1f + w, 1f - w, x, y)
                c.rotate(-ang, x, y)
            }
            drawAppCircle(c, f.apps[k], x, y, radius, ba, sel, color)
            c.restore()
        }
        if (folder == null && folderRise.all { it.value <= 0.01f } && p <= 0.01f) folderShown = null
    }

    private fun drawCategories(c: Canvas) {
        catPaint.getFontMetrics(fmCache)
        for (i in 0 until rings) {
            val p = catP[i].value
            if (p <= 0.01f) continue
            val target = catPt(i)
            val x = lerp(ax, target.x, p)
            val y = lerp(ay, target.y, p)
            val hi = catHi[i].value
            val scale = (0.3f + 0.7f * p) * (1f + 0.14f * hi)
            val base = if (cat >= 0 && cat != i) Retro.FAINT else Retro.INK
            catPaint.color = Retro.withAlpha(Retro.blend(base, Retro.RING[i], hi), p.coerceIn(0f, 1f))
            c.save()
            c.scale(scale, scale, x, y)
            c.drawText(sNames[i], x, y - (fmCache.ascent + fmCache.descent) / 2f, catPaint)
            if (ringBadge(i)) drawBadge(c, x + catPaint.measureText(sNames[i]) / 2f + 8f * d, y + fmCache.ascent * 0.42f, 3.6f * d, p.coerceIn(0f, 1f))
            c.restore()
        }
    }

    private fun drawAppCircle(c: Canvas, app: AppEntry?, x: Float, y: Float, radius: Float, a: Float, sel: Float, ringColor: Int) {
        val glass = glassOn
        if (app != null) {
            if (sIconFit == 1) {
                Glyph.drawStyled(c, app, x, y, radius, a, ringColor, sel)
                stroke.color = Retro.withAlpha(ringColor, a * (0.3f + 0.7f * sel))
                stroke.strokeWidth = (1.5f + 1.5f * sel) * d
                c.drawCircle(x, y, radius + 1.5f * d * sel, stroke)
            } else {
                drawDisc(c, x, y, radius, a, sel, ringColor, glass)
                Glyph.drawInside(c, app, x, y, radius, a, ringColor, sel)
            }
        } else {
            if (glass) {
                drawDisc(c, x, y, radius, a, sel, ringColor, true, faint = true)
            } else {
                if (sel > 0.01f) {
                    fill.color = Retro.withAlpha(ringColor, a * sel.coerceIn(0f, 1f))
                    c.drawCircle(x, y, radius, fill)
                }
                dashed.color = Retro.withAlpha(Retro.DASH, a * (1f - sel.coerceIn(0f, 1f)))
                c.drawCircle(x, y, radius, dashed)
            }
            stroke.color = Retro.withAlpha(if (glass) Retro.INK else Retro.blend(Retro.FAINT, Retro.BG, sel), a * (if (glass) 0.6f else 1f))
            stroke.strokeWidth = 1.6f * d
            val k = radius * 0.32f
            c.drawLine(x - k, y, x + k, y, stroke)
            c.drawLine(x, y - k, x, y + k, stroke)
        }
        if (app != null && app.badge) drawBadge(c, x + radius * 0.72f, y - radius * 0.72f, (radius * 0.2f).coerceIn(3.5f * d, 6f * d), a)
    }

    /** Something's waiting: a small bright dot, with a dark rim so it reads on any icon. */
    private fun drawBadge(c: Canvas, x: Float, y: Float, r: Float, a: Float) {
        if (a <= 0.02f) return
        fill.color = Retro.withAlpha(Retro.BG, 0.75f * a)
        c.drawCircle(x, y, r + 1.6f * d, fill)
        fill.color = Retro.withAlpha(Retro.RETRO_RING[0], a)
        c.drawCircle(x, y, r, fill)
    }

    /** An app (or one in a folder) on ring [r] has something waiting. */
    private fun ringBadge(r: Int): Boolean {
        for (j in 0 until slots) {
            if (sSlot[r][j]?.badge == true) return true
            val f = sFolder[r][j] ?: continue
            for (app in f.apps) if (app.badge) return true
        }
        return false
    }

    /** A folder looks like a slot with up to four tiny apps inside. */
    private fun drawFolderCircle(c: Canvas, f: FolderInfo, x: Float, y: Float, radius: Float, a: Float, sel: Float, ringColor: Int) {
        drawDisc(c, x, y, radius, a, sel * 0.6f, ringColor, glassOn)
        val q = radius * 0.42f
        for (k in 0 until min(4, f.apps.size)) {
            val cx = x + FOLDER_DX[k] * q * 0.95f
            val cy = y + FOLDER_DY[k] * q * 0.95f
            Glyph.drawInside(c, f.apps[k], cx, cy, q, a, ringColor, 0f)
        }
        for (app in f.apps) if (app.badge) { drawBadge(c, x + radius * 0.72f, y - radius * 0.72f, (radius * 0.2f).coerceIn(3.5f * d, 6f * d), a); break }
    }

    /** Under a rising bubble: its shadow dropping away, and a ripple in the glass where it surfaces. */
    private fun bubbleUnder(c: Canvas, x: Float, y: Float, radius: Float, rise: Float, a: Float) {
        val r01 = rise.coerceIn(0f, 1f)
        if (r01 > 0.05f) unitShade(c, shadowShader, x + 2f * d * r01, y + 5f * d * r01, radius * 1.25f, r01)
        if (rise < 1f) {
            stroke.color = Retro.withAlpha(Retro.INK, 0.22f * (1f - r01) * a)
            stroke.strokeWidth = 1.2f * d
            c.drawCircle(x, y, radius * (0.55f + 0.75f * r01), stroke)
        }
    }

    private fun drawSlots(c: Canvas) {
        for (r in 0 until rings) for (j in 0 until slots) {
            val p = slotP[r][j].value
            if (p <= 0.01f) continue
            // Bubble: each app pushes forward out of the glass where it sits, like a blown-glass bubble
            // rising toward you, and sinks back into the surface when you switch rings.
            val base = slotPt(j)
            val sel = slotSel[r][j].value
            // The one under your thumb lifts outward a little, so your thumb doesn't hide it.
            val lift = 14f * d * sel.coerceIn(0f, 1.15f)
            val x = base.x + (base.x - ax) / slotRadius * lift
            val y = base.y + (base.y - ay) / slotRadius * lift
            val radius = slotR0 * (1f + 0.22f * sel)
            val rise = p.coerceAtLeast(0f)
            val a = (rise * 1.8f).coerceIn(0f, 1f)
            bubbleUnder(c, x, y, radius, rise, a)
            val scale = 0.35f + 0.65f * rise
            // Hovered: a soft glow in the ring's color behind the bead.
            if (sel > 0.02f) unitShade(c, haloFor(Retro.RING[r]), x, y, radius * 1.9f, sel.coerceIn(0f, 1f) * a)
            c.save()
            c.scale(scale, scale, x, y)
            // Jelly: landing on a bubble makes it wobble (squash one way, then the other) and settle.
            if (sel > 0.02f) {
                val t = (frameNow - selSince[r][j]) / 1000f
                if (t in 0f..0.7f) {
                    val w = (kotlin.math.exp(-t * 6.5f) * sin(t * 30.0).toFloat()) * 0.13f * sel.coerceIn(0f, 1f)
                    val ang = Math.toDegrees(atan2((y - ay).toDouble(), (x - ax).toDouble())).toFloat()
                    c.rotate(ang, x, y)
                    c.scale(1f + w, 1f - w, x, y)
                    c.rotate(-ang, x, y)
                }
            }
            val fold = folderAt(r, j)
            val app = slotAppAt(r, j)
            if (fold != null) drawFolderCircle(c, fold, x, y, radius, a, sel, Retro.RING[r])
            else drawAppCircle(c, app, x, y, radius, a, sel, Retro.RING[r])
            c.restore()
            if (dragging && r == cat && j == slot && (fold != null || (!sLock && app != null))) {
                drawHoldRing(c, x, y, radius * scale + 7f * d, r, a, fold != null)
            }
        }
    }

    /** Holding on a filled slot: a ring fills around it, and when it closes the slot is ready to change. */
    private fun drawHoldRing(c: Canvas, x: Float, y: Float, rad: Float, ring: Int, a: Float, isFolder: Boolean = false) {
        val col = Retro.RING[ring]
        if (isFolder) {
            // Folders open after a short hold, so their ring fills faster.
            val t = ((frameNow - selSince[cat][slot] - 120L) / (FOLDER_HOLD - 120L).toFloat()).coerceIn(0f, 1f)
            if (t <= 0f) return
            holdOval.set(x - rad, y - rad, x + rad, y + rad)
            holdPaint.color = Retro.withAlpha(col, a)
            holdPaint.strokeWidth = 2.5f * d
            c.drawArc(holdOval, -90f, 360f * t, false, holdPaint)
            return
        }
        if (editArmed) {
            stroke.color = Retro.withAlpha(col, a)
            stroke.strokeWidth = 3f * d
            c.drawCircle(x, y, rad, stroke)
            return
        }
        val t = ((frameNow - selSince[cat][slot] - HOLD_GRACE) / (HOLD_MS - HOLD_GRACE).toFloat()).coerceIn(0f, 1f)
        if (t <= 0f) return
        stroke.color = Retro.withAlpha(Retro.INK, 0.14f * a * min(1f, t * 4f))
        stroke.strokeWidth = 2.5f * d
        c.drawCircle(x, y, rad, stroke)
        holdOval.set(x - rad, y - rad, x + rad, y + rad)
        holdPaint.color = Retro.withAlpha(col, a)
        holdPaint.strokeWidth = 2.5f * d
        c.drawArc(holdOval, -90f, 360f * t, false, holdPaint)
    }

    private fun drawQuick(c: Canvas) {
        val v = quickVis.value
        if (quickN <= 0 || v <= 0.01f || placing) return
        val sets = sQuickSets
        val rot = quickRot.value
        val page = quickPage()
        for (p in 0 until sets) {
            // The copy of set p closest to the current spin: it sits at a multiple of half a turn.
            var m = Math.round(rot)
            if (Math.floorMod(m, 2) != p) m += if (rot > m) 1 else -1
            val off = if (sets == 1) 0f else (m - rot) * 180f
            if (abs(off) > 175f) continue
            val fade = (1f - ((abs(off) - 50f) / 110f)).coerceIn(0f, 1f)
            for (i in 0 until quickN) {
                ptTo(tmpPt, quickRadius, quickAngle(i) + off)
                // Arrival: each bubble pops out of the dot in turn (and overshoots a touch).
                val arr = if (p == page) arriveS[i].value else 1f
                val out = v * arr.coerceAtLeast(0f)
                val x = lerp(ax, tmpPt.x, out)
                val y = lerp(ay, tmpPt.y, out)
                val pr = if (p == page) quickPressS[i].value else 0f
                val radius = quickR0 * (0.5f + 0.5f * v) * (1f - 0.12f * pr) * (0.3f + 0.7f * arr.coerceAtLeast(0f))
                val alpha = v.coerceIn(0f, 1f) * fade * (arr * 2f).coerceIn(0f, 1f)
                drawAppCircle(c, quickAppAt(p * 5 + i), x, y, radius, alpha, pr * 0.5f, Retro.QUICK)
            }
        }
    }

    /** Light catching the top-left rim of a glass circle. */
    private fun glintCircle(c: Canvas, x: Float, y: Float, r: Float, a: Float, width: Float = 1.3f) {
        if (a <= 0.01f) return
        glintPaint.strokeWidth = width * d
        unitM.setScale(r, r)
        unitM.postTranslate(x, y)
        glintShader.setLocalMatrix(unitM)
        glintPaint.shader = glintShader
        glintPaint.alpha = (255 * min(1f, a)).toInt()
        c.drawCircle(x, y, r - width * d / 2f, glintPaint)
        glintPaint.shader = null
        glintPaint.alpha = 255
    }

    /**
     * The stretch between the dot and your thumb: one smooth glass shape that pinches in the middle
     * and bends the photo behind it (magnified and pulled along the drag), with a glinting rim.
     */
    private fun drawFinger(c: Canvas) {
        val a = bloom.value.coerceIn(0f, 1f)
        if (!dragging || a <= 0.01f) return
        val glass = glassOn
        val gx = dragX.value
        val gy = dragY.value
        val r0 = 30f * d * (1f - 0.18f * press.value) * 0.92f
        val r1 = 24f * d
        val dist = hypot(gx - ax, gy - ay)
        tether.reset()
        if (dist < 6f * d) {
            tether.addCircle(gx, gy, max(r0, r1), android.graphics.Path.Direction.CW)
        } else {
            val ux = (gx - ax) / dist
            val uy = (gy - ay) / dist
            val nx = -uy
            val ny = ux
            val pinch = 0.62f * min(1f, dist / (120f * d))
            val rm = min(r0, r1) * (1f - pinch)
            val k = dist * 0.38f
            val angU = Math.toDegrees(atan2(uy, ux).toDouble()).toFloat()
            tether.moveTo(ax + nx * r0, ay + ny * r0)
            tether.cubicTo(ax + ux * k + nx * rm, ay + uy * k + ny * rm, gx - ux * k + nx * rm, gy - uy * k + ny * rm, gx + nx * r1, gy + ny * r1)
            arcRect.set(gx - r1, gy - r1, gx + r1, gy + r1)
            tether.arcTo(arcRect, angU + 90f, -180f)
            tether.cubicTo(gx - ux * k - nx * rm, gy - uy * k - ny * rm, ax + ux * k - nx * rm, ay + uy * k - ny * rm, ax - nx * r0, ay - ny * r0)
            arcRect.set(ax - r0, ay - r0, ax + r0, ay + r0)
            tether.arcTo(arcRect, angU - 90f, -180f)
            tether.close()
        }
        val photo = if (glass) host.backdropBitmap() else null
        if (photo != null) {
            // Refraction: the sharp photo, magnified and stretched along the pull, seen through the glass.
            val vw = scrW.toFloat()
            val vh = scrH.toFloat()
            HomeBackdrop.fit(photo.width, photo.height, vw, vh, fitTmp)
            val s0 = fitTmp[0]
            lensM.setTranslate(-fitTmp[1], -fitTmp[2])
            lensM.postScale(s0, s0)
            val ws = HomeBackdrop.wallpaperScale()
            lensM.postScale(ws, ws, vw / 2f, vh / 2f)
            lensM.postTranslate(-offX, -offY)
            if (bgZoom != 1f) lensM.postScale(bgZoom, bgZoom, bgPx, bgPy)
            val cx = (ax + gx) / 2f
            val cy = (ay + gy) / 2f
            val ang = Math.toDegrees(atan2((gy - ay).toDouble(), (gx - ax).toDouble())).toFloat()
            val stretch = 1.12f + 0.18f * min(1f, dist / (200f * d))
            lensM.postRotate(-ang, cx, cy)
            lensM.postScale(stretch, 1.1f, cx, cy)
            lensM.postRotate(ang, cx, cy)
            if (lensPhoto !== photo || lensShader == null) {
                lensShader = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                lensPhoto = photo
            }
            val sh = lensShader!!
            sh.setLocalMatrix(lensM)
            lensPaint.shader = sh
            lensPaint.colorFilter = lensFilter
            lensPaint.alpha = (255 * a).toInt()
            c.drawPath(tether, lensPaint)
            fill.color = Retro.withAlpha(Retro.INK, 0.05f * a)
            c.drawPath(tether, fill)
        } else if (glass) {
            glassFill.alpha = (235 * a).toInt()
            c.drawPath(tether, glassFill)
            frost({ p -> c.drawPath(tether, p) }, a)
        } else {
            fill.color = Retro.withAlpha(Retro.INK, 0.14f * a)
            c.drawPath(tether, fill)
        }
        if (cat >= 0) {
            fill.color = Retro.withAlpha(Retro.RING[cat], 0.25f * a * catHi[cat].value.coerceIn(0f, 1f))
            c.drawCircle(gx, gy, r1, fill)
        }
        // Rim: a faint outline plus a glint along the top-left.
        stroke.color = Retro.withAlpha(Retro.INK, 0.2f * a)
        stroke.strokeWidth = 1f * d
        c.drawPath(tether, stroke)
        tether.computeBounds(boundsRect, true)
        glintPaint.strokeWidth = 1.4f * d
        unitM.setScale(boundsRect.width() * 0.4f, boundsRect.height() * 0.4f)
        unitM.postTranslate(boundsRect.left + boundsRect.width() * 0.4f, boundsRect.top + boundsRect.height() * 0.4f)
        glintShader.setLocalMatrix(unitM)
        glintPaint.shader = glintShader
        glintPaint.alpha = (255 * a * 0.93f).toInt()
        c.drawPath(tether, glintPaint)
        glintPaint.shader = null
        glintPaint.alpha = 255
        // The print only shows while you're holding, right under your thumb.
        drawFingerprint(c, gx, gy, 1f, Retro.withAlpha(Retro.INK, 0.85f * a))
    }

    // ---------------------------------------------------------------- weather card

    private fun openWeatherCard() {
        wCardTop = (if (weatherRect.isEmpty) topY + 130f * d else weatherRect.bottom) + 16f * d
        wAnchorTop = if (weatherRect.isEmpty) wCardTop - 16f * d else weatherRect.top
        wCardPivot = if (weatherRect.isEmpty) width / 2f else weatherRect.centerX()
        wCardOpen = true
        wCardP.snap(0f)
        wCardP.to(1f)
        host.refreshWeatherIfOld()
        invalidate()
    }

    private fun closeWeatherCard() {
        wCardOpen = false
        wCardP.to(0f)
        invalidate()
    }

    /** Hold the weather: now, the next 12 hours (skies, a temperature line, rain chances), and the 5 days after today. */
    private fun drawWeatherCard(c: Canvas) {
        val p = wCardP.value
        if (p <= 0.01f) return
        val a = p.coerceIn(0f, 1f)
        val g = host.glance
        fill.color = Retro.withAlpha(Retro.BG, 0.4f * a)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val left = padX - 14f * d
        val right = width - padX + 14f * d
        val days = g.days
        val rowH = 33f * d
        val hoursH = 252f * d
        val h = if (days.isEmpty()) hoursH else hoursH + rowH * days.size + 18f * d
        val top = fitTop(wCardTop, h, wAnchorTop)
        wCardRect.set(left, top, right, top + h)
        c.save()
        val sc = 0.9f + 0.1f * p
        c.scale(sc, sc, wCardPivot, wCardRect.top)
        drawGlassPanel(c, wCardRect, 26f * d, a)
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText("NEXT 12 HOURS", left + 20f * d, top + 30f * d, hintPaint)
        val hi = g.high
        val lo = g.low
        if (hi != null && lo != null) {
            hintPaint.textAlign = Paint.Align.RIGHT
            c.drawText("H $hi° · L $lo°", right - 20f * d, top + 30f * d, hintPaint)
            hintPaint.textAlign = Paint.Align.LEFT
        }
        WeatherArt.draw(c, g.nowCode, g.isDay, left + 36f * d, top + 58f * d, 32f * d, a)
        catPaint.textAlign = Paint.Align.LEFT
        catPaint.color = Retro.withAlpha(Retro.INK, a)
        c.drawText(g.weather ?: "–", left + (if (g.nowCode >= 0) 62f else 20f) * d, top + 66f * d, catPaint)
        catPaint.textAlign = Paint.Align.CENTER
        val hours = g.hours
        if (hours.size < 2) {
            datePaint.textAlign = Paint.Align.CENTER
            datePaint.textSize = 14f * d
            datePaint.color = Retro.withAlpha(Retro.DIM, a)
            c.drawText("Getting the forecast…", wCardRect.centerX(), top + 140f * d, datePaint)
            datePaint.textAlign = Paint.Align.LEFT
            datePaint.textSize = 16f * d
            c.restore()
            return
        }
        val n = min(13, hours.size)
        val gx0 = left + 30f * d
        val gx1 = right - 30f * d
        val gy0 = top + 132f * d
        val gy1 = top + 176f * d
        var tMin = Int.MAX_VALUE
        var tMax = Int.MIN_VALUE
        for (i in 0 until n) { tMin = min(tMin, hours[i].temp); tMax = max(tMax, hours[i].temp) }
        val span = max(4, tMax - tMin).toFloat()
        fun xAt(i: Int) = gx0 + (gx1 - gx0) * i / (n - 1).toFloat()
        fun yAt(t: Int) = gy1 - (t - tMin) / span * (gy1 - gy0)
        // The line draws itself left to right as the card opens.
        val reveal = gx0 + (gx1 - gx0) * a
        graphPath.reset()
        for (i in 0 until n) {
            val x = xAt(i)
            if (x > reveal + 1f) break
            val y = yAt(hours[i].temp)
            if (i == 0) graphPath.moveTo(x, y) else graphPath.lineTo(x, y)
        }
        stroke.color = Retro.withAlpha(Retro.RING[1], 0.9f * a)
        stroke.strokeWidth = 2f * d
        c.drawPath(graphPath, stroke)
        hintPaint.textAlign = Paint.Align.CENTER
        val rainY = gy1 + 34f * d
        for (i in 0 until n) {
            val hh = hours[i]
            val x = xAt(i)
            if (x > reveal + 1f) break
            val y = yAt(hh.temp)
            fill.color = Retro.withAlpha(Retro.INK, a)
            c.drawCircle(x, y, (if (i == 0) 3.5f else 2.5f) * d, fill)
            if (i % 3 == 0) {
                WeatherArt.draw(c, hh.code, hh.day, x, top + 98f * d, 22f * d, a)
                hintPaint.color = Retro.withAlpha(Retro.INK, a)
                c.drawText("${hh.temp}°", x, y - 10f * d, hintPaint)
                hintPaint.color = Retro.withAlpha(Retro.FAINT, a)
                c.drawText(hh.label, x, top + 236f * d, hintPaint)
            }
            // Rain chance: a small bar under the line.
            if (hh.rain >= 10) {
                val bh = 20f * d * hh.rain / 100f
                fill.color = Retro.withAlpha(Retro.RETRO_RING[2], 0.75f * a)
                c.drawRoundRect(x - 3f * d, rainY - bh, x + 3f * d, rainY, 2f * d, 2f * d, fill)
                if (i % 3 == 0) {
                    hintPaint.color = Retro.withAlpha(Retro.RETRO_RING[2], a)
                    c.drawText("${hh.rain}%", x, rainY - bh - 4f * d, hintPaint)
                }
            }
        }
        hintPaint.textAlign = Paint.Align.LEFT
        if (days.isNotEmpty()) drawWeatherDays(c, days, left, right, top + hoursH, rowH, a)
        c.restore()
    }

    /** The days ahead, a line each: its name, sky and rain chance, then low to high as a bar on the week's scale. */
    private fun drawWeatherDays(c: Canvas, days: List<Glance.Day>, left: Float, right: Float, top: Float, rowH: Float, a: Float) {
        fill.color = Retro.withAlpha(Retro.INK, 0.09f * a)
        c.drawRect(left + 20f * d, top, right - 20f * d, top + 1f * d, fill)
        var wMin = Int.MAX_VALUE
        var wMax = Int.MIN_VALUE
        for (day in days) { wMin = min(wMin, day.low); wMax = max(wMax, day.high) }
        val span = max(1, wMax - wMin).toFloat()
        val bx0 = left + 178f * d
        val bx1 = right - 54f * d
        datePaint.textSize = 14.5f * d
        for ((k, day) in days.withIndex()) {
            // One after another, just behind the line above.
            val ra = ((a - 0.12f * k) / (1f - 0.12f * days.size)).coerceIn(0f, 1f)
            val cy = top + 10f * d + rowH * (k + 0.5f)
            val base = cy + 5f * d
            datePaint.textAlign = Paint.Align.LEFT
            datePaint.color = Retro.withAlpha(Retro.INK, ra)
            c.drawText(day.label, left + 20f * d, base, datePaint)
            WeatherArt.draw(c, day.code, true, left + 80f * d, cy, 22f * d, ra)
            if (day.rain >= 20) {
                hintPaint.color = Retro.withAlpha(Retro.RETRO_RING[2], ra)
                c.drawText("${day.rain}%", left + 98f * d, base - 1f * d, hintPaint)
            }
            datePaint.textAlign = Paint.Align.RIGHT
            datePaint.color = Retro.withAlpha(Retro.DIM, ra)
            c.drawText("${day.low}°", bx0 - 9f * d, base, datePaint)
            datePaint.color = Retro.withAlpha(Retro.INK, ra)
            c.drawText("${day.high}°", right - 20f * d, base, datePaint)
            fill.color = Retro.withAlpha(Retro.INK, 0.10f * ra)
            c.drawRoundRect(bx0, cy - 2.5f * d, bx1, cy + 2.5f * d, 2.5f * d, 2.5f * d, fill)
            val x0 = bx0 + (bx1 - bx0) * (day.low - wMin) / span
            val x1 = (bx0 + (bx1 - bx0) * (day.high - wMin) / span).coerceAtLeast(x0 + 5f * d)
            fill.color = Retro.withAlpha(Retro.RING[1], 0.85f * ra)
            c.drawRoundRect(x0, cy - 2.5f * d, x0 + (x1 - x0) * ra, cy + 2.5f * d, 2.5f * d, 2.5f * d, fill)
        }
        datePaint.textAlign = Paint.Align.LEFT
        datePaint.textSize = 16f * d
    }

    // ---------------------------------------------------------------- music card

    private var mCardTop = 0f
    private var mAnchorTop = 0f
    private var wAnchorTop = 0f
    private var bAnchorTop = 0f

    /**
     * Where a card goes: under what you held, or, when that would run off the bottom of the screen, above it
     * (and never off the top).
     */
    private fun fitTop(below: Float, h: Float, anchorTop: Float): Float {
        val insets = rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars())
        val bottomLimit = height - (insets?.bottom ?: 0) - 16f * d
        val topLimit = (insets?.top ?: 0) + 12f * d
        if (below + h <= bottomLimit) return below
        val above = anchorTop - 16f * d - h
        return if (above >= topLimit) above else max(topLimit, min(below, bottomLimit - h))
    }
    private var mCardPivot = 0f

    private fun openMusicCard() {
        // Pinned where it opened: pausing hides the music line, and the card shouldn't jump.
        mCardTop = (if (musicRect.isEmpty) topY + 190f * d else musicRect.bottom) + 16f * d
        mAnchorTop = if (musicRect.isEmpty) mCardTop - 16f * d else musicRect.top
        mCardPivot = if (musicRect.isEmpty) width / 2f else musicRect.centerX()
        mCardOpen = true
        mDown = -1
        mCardP.snap(0f)
        mCardP.to(1f)
        invalidate()
    }

    private fun closeMusicCard() {
        mCardOpen = false
        mDown = -1
        mCardP.to(0f)
        invalidate()
    }

    private fun onMusicTouch(e: MotionEvent) {
        fun hit(x: Float, y: Float): Int {
            for (k in mButtons.indices) {
                val r = mButtons[k]
                if (hypot(x - r.centerX(), y - r.centerY()) < r.width() / 2f + 10f * d) return k
            }
            return -1
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val k = hit(e.x, e.y)
                if (k < 0 && !mCardRect.contains(e.x, e.y)) {
                    closeMusicCard()
                    swallow = true
                    return
                }
                // On the line: scrub.
                if (k < 0 && !mBarRect.isEmpty && e.y > mBarRect.top - 18f * d && e.y < mBarRect.bottom + 18f * d) {
                    mScrub = true
                    mScrubFrac = ((e.x - mBarRect.left) / mBarRect.width()).coerceIn(0f, 1f)
                    buzz(TICK)
                    invalidate()
                    return
                }
                mDown = k
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (mScrub) {
                mScrubFrac = ((e.x - mBarRect.left) / mBarRect.width()).coerceIn(0f, 1f)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (mScrub) {
                    mScrub = false
                    val dur = host.glance.duration()
                    if (dur > 0) host.glance.seekTo((dur * mScrubFrac).toLong())
                    buzz(TICK)
                    invalidate()
                    return
                }
                val k = hit(e.x, e.y)
                if (k >= 0 && k == mDown) {
                    buzz(TICK)
                    val g = host.glance
                    when (k) { 0 -> g.previous(); 1 -> g.playPause(); else -> g.next() }
                }
                mDown = -1
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { mDown = -1; mScrub = false; invalidate() }
        }
    }

    private fun mmss(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)
    }

    /** Hold what's playing: the track on a glass card with previous, play/pause and next. */
    private fun drawMusicCard(c: Canvas) {
        val p = mCardP.value
        if (p <= 0.01f) return
        val a = p.coerceIn(0f, 1f)
        val g = host.glance
        fill.color = Retro.withAlpha(Retro.BG, 0.4f * a)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val left = padX - 14f * d
        val right = width - padX + 14f * d
        val seek = g.canSeek
        val pic = g.art
        val h = ((if (seek) 236f else 196f) + (if (pic != null) 22f else 0f)) * d
        val top = fitTop(mCardTop, h, mAnchorTop)
        mCardRect.set(left, top, right, top + h)
        c.save()
        val sc = 0.9f + 0.1f * p
        c.scale(sc, sc, mCardPivot, mCardRect.top)
        drawGlassPanel(c, mCardRect, 26f * d, a)
        // The album's color washes through the glass from its picture, and the picture sits at the left.
        val tint = if (pic != null && g.artColor != 0) g.artColor else Retro.RING[1]
        val tx = if (pic != null) left + 104f * d else left + 20f * d
        if (pic != null) {
            if (g.artColor != 0) {
                washPaint.shader = artWash(tint)
                washM.setScale(mCardRect.width() * 1.05f, mCardRect.width() * 1.05f)
                washM.postTranslate(left + 56f * d, top + 56f * d)
                washPaint.shader.setLocalMatrix(washM)
                washPaint.alpha = (255 * a).toInt()
                c.drawRoundRect(mCardRect, 26f * d, 26f * d, washPaint)
            }
            val side = 68f * d
            val sh = artShader?.takeIf { artOf === pic } ?: BitmapShader(pic, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also { artShader = it; artOf = pic }
            washM.setScale(side / pic.width, side / pic.height)
            washM.postTranslate(left + 20f * d, top + 22f * d)
            sh.setLocalMatrix(washM)
            artPaint.shader = sh
            artPaint.alpha = (255 * a).toInt()
            c.drawRoundRect(left + 20f * d, top + 22f * d, left + 20f * d + side, top + 22f * d + side, 14f * d, 14f * d, artPaint)
        }
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText(if (g.playing) "NOW PLAYING" else "PAUSED", tx, top + (if (pic != null) 36f else 30f) * d, hintPaint)
        datePaint.textSize = 19f * d
        datePaint.color = Retro.withAlpha(Retro.INK, a)
        val title = ell(g.trackTitle ?: "Nothing playing", datePaint, right - 20f * d - tx)
        c.drawText(title, tx, top + (if (pic != null) 62f else 60f) * d, datePaint)
        datePaint.textSize = 14f * d
        datePaint.color = Retro.withAlpha(Retro.DIM, a)
        val artist = ell(g.trackArtist ?: "", datePaint, right - 20f * d - tx)
        c.drawText(artist, tx, top + (if (pic != null) 83f else 82f) * d, datePaint)
        datePaint.textSize = 16f * d
        // Where the track is: drag along the line to move through it.
        if (seek) {
            val dur = g.duration()
            val pos = if (mScrub) (dur * mScrubFrac).toLong() else g.position()
            val f = if (dur > 0 && pos >= 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
            val by = top + (if (pic != null) 126f else 112f) * d
            mBarRect.set(left + 20f * d, by - 2f * d, right - 20f * d, by + 2f * d)
            fill.color = Retro.withAlpha(Retro.INK, 0.16f * a)
            c.drawRoundRect(mBarRect, 2f * d, 2f * d, fill)
            fill.color = Retro.withAlpha(tint, 0.95f * a)
            c.drawRoundRect(mBarRect.left, mBarRect.top, mBarRect.left + mBarRect.width() * f, mBarRect.bottom, 2f * d, 2f * d, fill)
            fill.color = Retro.withAlpha(Retro.INK, a)
            c.drawCircle(mBarRect.left + mBarRect.width() * f, by, (if (mScrub) 8f else 5.5f) * d, fill)
            hintPaint.color = Retro.withAlpha(Retro.FAINT, a)
            c.drawText(mmss(pos), mBarRect.left, by + 22f * d, hintPaint)
            hintPaint.textAlign = Paint.Align.RIGHT
            c.drawText("−" + mmss(dur - pos), mBarRect.right, by + 22f * d, hintPaint)
            hintPaint.textAlign = Paint.Align.LEFT
        } else mBarRect.setEmpty()
        // Buttons: previous · play/pause · next, as glass beads
        val cy = top + h - 56f * d
        val cx = mCardRect.centerX()
        val gap = 82f * d
        for (k in 0..2) {
            val bx = cx + (k - 1) * gap
            val br = (if (k == 1) 30f else 24f) * d
            mButtons[k].set(bx - br, cy - br, bx + br, cy + br)
            val pressed = if (mDown == k) 1f else 0f
            val rr = br * (1f - 0.08f * pressed)
            drawDisc(c, bx, cy, rr, a, 0.25f * pressed + (if (k == 1) 0.2f else 0f), tint, photoGlass)
            fill.color = Retro.withAlpha(Retro.INK, a)
            drawMediaGlyph(c, k, bx, cy, rr * 0.42f, g.playing)
        }
        c.restore()
    }

    private val glyphPath = android.graphics.Path()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var artShader: BitmapShader? = null
    private var artOf: Bitmap? = null
    private val washPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val washM = android.graphics.Matrix()
    private var washColor = 0
    private var washShader: android.graphics.RadialGradient? = null
    /** A soft light in the album's color, made once per album and placed with a matrix. */
    private fun artWash(color: Int): android.graphics.RadialGradient = washShader?.takeIf { washColor == color }
        ?: android.graphics.RadialGradient(0f, 0f, 1f, intArrayOf(Retro.withAlpha(color, 0.42f), Retro.withAlpha(color, 0.16f), Retro.withAlpha(color, 0.05f)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP).also { washShader = it; washColor = color }

    /** Little transport symbols: 0 previous, 1 play or pause, 2 next. */
    private fun drawMediaGlyph(c: Canvas, kind: Int, x: Float, y: Float, s: Float, playing: Boolean) {
        glyphPath.reset()
        when (kind) {
            1 -> if (playing) {
                c.drawRoundRect(x - s * 0.75f, y - s, x - s * 0.2f, y + s, 2f * d, 2f * d, fill)
                c.drawRoundRect(x + s * 0.2f, y - s, x + s * 0.75f, y + s, 2f * d, 2f * d, fill)
                return
            } else {
                glyphPath.moveTo(x - s * 0.6f, y - s)
                glyphPath.lineTo(x + s, y)
                glyphPath.lineTo(x - s * 0.6f, y + s)
                glyphPath.close()
            }
            else -> {
                val dir = if (kind == 2) 1f else -1f
                // Two small triangles pointing the way, then a bar.
                glyphPath.moveTo(x - dir * s, y - s * 0.8f)
                glyphPath.lineTo(x, y)
                glyphPath.lineTo(x - dir * s, y + s * 0.8f)
                glyphPath.close()
                glyphPath.moveTo(x, y - s * 0.8f)
                glyphPath.lineTo(x + dir * s, y)
                glyphPath.lineTo(x, y + s * 0.8f)
                glyphPath.close()
                c.drawRect(
                    if (dir > 0) x + s else x - s - 2.2f * d, y - s * 0.8f,
                    if (dir > 0) x + s + 2.2f * d else x - s, y + s * 0.8f, fill,
                )
            }
        }
        c.drawPath(glyphPath, fill)
    }

    // ---------------------------------------------------------------- battery card

    private fun openBatteryCard() {
        bCardTop = (if (batteryRect.isEmpty) topY + 150f * d else batteryRect.bottom) + 16f * d
        bAnchorTop = if (batteryRect.isEmpty) bCardTop - 16f * d else batteryRect.top
        bCardPivot = if (batteryRect.isEmpty) width / 2f else batteryRect.centerX()
        bCardOpen = true
        bCardP.snap(0f)
        bCardP.to(1f)
        invalidate()
    }

    private fun closeBatteryCard() {
        bCardOpen = false
        bCardP.to(0f)
        invalidate()
    }

    private fun span(ms: Long): String {
        val m = (ms / 60_000L).coerceAtLeast(0)
        return when {
            m < 1 -> "under a minute"
            m < 60 -> "$m min"
            m % 60 == 0L || m >= 600 -> "${m / 60} h"
            else -> "${m / 60} h ${m % 60} min"
        }
    }

    /** Hold the battery: its level as a glass bar, and the story: until full, or since unplugged and what's left. */
    private fun drawBatteryCard(c: Canvas) {
        val p = bCardP.value
        if (p <= 0.01f) return
        val a = p.coerceIn(0f, 1f)
        val g = host.glance
        fill.color = Retro.withAlpha(Retro.BG, 0.4f * a)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val left = padX - 14f * d
        val right = width - padX + 14f * d
        val h = 196f * d
        val top = fitTop(bCardTop, h, bAnchorTop)
        bCardRect.set(left, top, right, top + h)
        c.save()
        val sc = 0.9f + 0.1f * p
        c.scale(sc, sc, bCardPivot, bCardRect.top)
        drawGlassPanel(c, bCardRect, 26f * d, a)
        val pct = g.batteryPct
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText(if (g.charging) "CHARGING" else "BATTERY", left + 20f * d, top + 30f * d, hintPaint)
        if (g.batteryTemp != Int.MIN_VALUE) {
            val cTemp = g.batteryTemp / 10f
            val fTemp = cTemp * 9f / 5f + 32f
            hintPaint.textAlign = Paint.Align.RIGHT
            c.drawText(String.format(java.util.Locale.US, "%.0f°F · %.0f°C", fTemp, cTemp), right - 20f * d, top + 30f * d, hintPaint)
            hintPaint.textAlign = Paint.Align.LEFT
        }
        catPaint.textAlign = Paint.Align.LEFT
        catPaint.color = Retro.withAlpha(Retro.INK, a)
        c.drawText(if (pct >= 0) "$pct%" else "–", left + 20f * d, top + 72f * d, catPaint)
        // The level as a glass bar that fills as the card opens.
        val bx0 = left + 20f * d
        val bx1 = right - 20f * d
        val by = top + 96f * d
        fill.color = Retro.withAlpha(Retro.INK, 0.12f * a)
        c.drawRoundRect(bx0, by, bx1, by + 12f * d, 6f * d, 6f * d, fill)
        val f = (pct.coerceAtLeast(0) / 100f) * a
        val col = when { g.charging -> Retro.RING[2]; pct in 0..15 -> Retro.RETRO_RING[0]; else -> Retro.RING[1] }
        fill.color = Retro.withAlpha(col, 0.9f * a)
        c.drawRoundRect(bx0, by, bx0 + (bx1 - bx0) * f, by + 12f * d, 6f * d, 6f * d, fill)
        // The story in words.
        val now = System.currentTimeMillis()
        val lines = ArrayList<String>()
        if (g.charging) {
            val ms = g.chargeTimeLeft()
            lines.add(when { pct >= 100 -> "Full"; ms > 0 -> "Full in about ${span(ms)}"; else -> "Charging" })
        } else {
            val at = host.prefs.batUnplugAt
            val was = host.prefs.batUnplugPct
            if (at > 0 && was >= 0 && now > at) {
                lines.add("Unplugged ${span(now - at)} ago, at $was%")
                val used = was - pct
                val hours = (now - at) / 3_600_000f
                if (used >= 3 && hours >= 0.33f) {
                    val perHour = used / hours
                    lines.add("About ${span((pct / perHour * 3_600_000f).toLong())} left at this pace (${String.format(java.util.Locale.US, "%.0f", perHour)}% an hour)")
                } else lines.add("Keep using it a while for an estimate")
            } else lines.add("Unplug it once to see how long it lasts")
        }
        datePaint.textSize = 15f * d
        for ((k, line) in lines.withIndex()) {
            datePaint.color = Retro.withAlpha(if (k == 0) Retro.INK else Retro.DIM, a)
            c.drawText(ell(line, datePaint, bCardRect.width() - 40f * d), left + 20f * d, top + 140f * d + k * 24f * d, datePaint)
        }
        datePaint.textSize = 16f * d
        c.restore()
    }

    // ---------------------------------------------------------------- film stock

    /**
     * The backdrop follows the day like film stock: crisper and a little lighter for the morning, a warm amber
     * glow around sunset, deep and soft (low contrast, more grain) at night. Worked out once a minute.
     */
    private var filmAt = 0L
    private var filmDim = 0f
    private var filmMorning = 0f
    private var filmWarm = 0f
    private var filmNight = 0f
    private var filmGrain = 1f

    private fun film() {
        val nowMs = System.currentTimeMillis()
        if (nowMs - filmAt < 60_000L) return
        filmAt = nowMs
        if (!sFilm) { filmDim = 0f; filmMorning = 0f; filmWarm = 0f; filmNight = 0f; filmGrain = 1f; return }
        val p = host.prefs
        val cal = java.util.Calendar.getInstance()
        val (rise, set) = Night.sunTimes(p.lastLat, p.lastLon, cal)
        val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60f + cal.get(java.util.Calendar.MINUTE)
        fun ramp(a: Float, b: Float, x: Float) = ((x - a) / (b - a)).coerceIn(0f, 1f)
        val morning = ramp(rise - 30f, rise + 30f, m) * (1f - ramp(rise + 120f, rise + 240f, m))
        val golden = ramp(set - 120f, set - 30f, m) * (1f - ramp(set + 10f, set + 50f, m))
        val night = max(ramp(set + 20f, set + 90f, m), 1f - ramp(rise - 90f, rise - 20f, m))
        filmMorning = morning
        filmDim = 0.1f * night
        filmWarm = golden
        filmNight = night
        filmGrain = 1f - 0.25f * morning + 0.5f * night
    }

    /**
     * The day's tint over the photo (after its own dim). All of it is laid on top, so the subject drawn over the
     * clock gets exactly the same ([mode] SRC_ATOP there) and never stands out.
     */
    private fun drawFilm(c: Canvas, mode: android.graphics.PorterDuffXfermode?) {
        if (!sFilm) return
        val w = width.toFloat()
        val h = height.toFloat()
        fill.xfermode = mode
        if (filmMorning > 0.01f) {
            // Morning: a little lighter and crisper, a cool clean light.
            fill.color = android.graphics.Color.argb((20 * filmMorning).toInt(), 240, 244, 248)
            c.drawRect(0f, 0f, w, h, fill)
        }
        if (filmWarm > 0.01f) {
            fill.color = android.graphics.Color.argb((38 * filmWarm).toInt(), 232, 150, 70)
            c.drawRect(0f, 0f, w, h, fill)
        }
        if (filmNight > 0.01f) {
            // Night: deeper, then the blacks lifted a touch toward a cool slate, so it's soft rather than harsh.
            fill.color = Retro.withAlpha(Retro.BG, filmDim)
            c.drawRect(0f, 0f, w, h, fill)
            fill.color = android.graphics.Color.argb((22 * filmNight).toInt(), 110, 122, 145)
            c.drawRect(0f, 0f, w, h, fill)
        }
        fill.xfermode = null
    }

    /** Screenshots only: opens one of the closer looks, as holding it does. */
    internal fun debugCard(which: String) = when (which) {
        "weather" -> openWeatherCard()
        "music" -> openMusicCard()
        "battery" -> openBatteryCard()
        else -> openGlucoseCard()
    }

    // ---------------------------------------------------------------- glucose card

    private fun openGlucoseCard() {
        gCardOpen = true
        gCardP.snap(0f)
        gCardP.to(1f)
        gSpanP.snap(gSpan.toFloat())
        host.glucose.refresh()
        invalidate()
    }

    private fun closeGlucoseCard() {
        gCardOpen = false
        gCardP.to(0f)
        invalidate()
    }

    /** Hold the glucose: the last 3, 6 or 24 hours on a glass card, with your low and high lines. */
    private fun drawGlucoseCard(c: Canvas) {
        val p = gCardP.value
        if (p <= 0.01f) return
        val a = p.coerceIn(0f, 1f)
        val gl = host.glucose
        fill.color = Retro.withAlpha(Retro.BG, 0.4f * a)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val left = padX - 14f * d
        val right = width - padX + 14f * d
        val h = 282f * d
        val top = fitTop((if (glucoseRect.isEmpty) topY + 150f * d else glucoseRect.bottom) + 16f * d, h,
            if (glucoseRect.isEmpty) topY + 134f * d else glucoseRect.top)
        gCardRect.set(left, top, right, top + h)
        c.save()
        val sc = 0.9f + 0.1f * p
        c.scale(sc, sc, if (glucoseRect.isEmpty) gCardRect.centerX() else glucoseRect.centerX(), gCardRect.top)
        drawGlassPanel(c, gCardRect, 26f * d, a)

        // Header: what this is, and the number now
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText(G_TITLES[G_SPANS.indexOf(gSpan).coerceAtLeast(0)], left + 20f * d, top + 30f * d, hintPaint)
        val v = gl.value
        val age = if (v == null) "" else {
            val m = ((System.currentTimeMillis() - gl.takenAt) / 60000L).toInt()
            if (m <= 0) "just now" else "$m min ago"
        }
        hintPaint.color = Retro.withAlpha(Retro.FAINT, a)
        // How old the number is, and how much of the time shown was between your lines.
        var within = 0
        var seen = 0
        val back = System.currentTimeMillis() - gSpan * 3600_000L
        for (pt in gl.history) if (pt.first >= back) { seen++; if (pt.second in sLow..sHigh) within++ }
        c.drawText(age.uppercase() + (if (seen >= 6) "  ·  ${within * 100 / seen}% IN RANGE" else ""), left + 20f * d, top + 48f * d, hintPaint)
        catPaint.textAlign = Paint.Align.RIGHT
        catPaint.color = Retro.withAlpha(glucoseColor(v), a)
        c.drawText(if (v == null) "– –" else "$v ${Glucose.arrow(gl.trend)}".trim(), right - 20f * d, top + 44f * d, catPaint)
        catPaint.textAlign = Paint.Align.CENTER

        // The graph
        val gx0 = left + 20f * d
        val gx1 = right - 40f * d
        val gy0 = top + 70f * d
        val gy1 = top + h - 90f * d
        val hist = gl.history
        val nowMs = System.currentTimeMillis()
        // Switching between them the line draws in or stretches out, rather than jumping.
        val span = (gSpanP.value.coerceIn(2f, 26f) * 3600_000f).toLong()
        val tMin = nowMs - span
        var hiV = sHigh + 40
        var loV = 40
        for (pt in hist) if (pt.first >= tMin) { hiV = max(hiV, pt.second + 15); loV = min(loV, pt.second - 10) }
        val vmax = hiV.coerceAtMost(420).toFloat()
        val vmin = loV.coerceAtLeast(30).toFloat()
        fun yOf(g: Float) = gy1 - (g - vmin) / (vmax - vmin) * (gy1 - gy0)
        fun xOf(t: Long) = gx0 + (t - tMin).toFloat() / span * (gx1 - gx0)
        val yHigh = yOf(sHigh.toFloat())
        val yLow = yOf(sLow.toFloat())
        fill.color = Retro.withAlpha(Retro.INK, 0.05f * a)
        c.drawRect(gx0, yHigh, gx1, yLow, fill)
        dashed.color = Retro.withAlpha(Retro.RETRO_RING[1], 0.75f * a)
        c.drawLine(gx0, yHigh, gx1, yHigh, dashed)
        dashed.color = Retro.withAlpha(Retro.RETRO_RING[3], 0.75f * a)
        c.drawLine(gx0, yLow, gx1, yLow, dashed)
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText("$sHigh", gx1 + 7f * d, yHigh + 4f * d, hintPaint)
        c.drawText("$sLow", gx1 + 7f * d, yLow + 4f * d, hintPaint)
        hintPaint.textAlign = Paint.Align.CENTER
        for (k in 0..3) {
            val x = gx0 + (gx1 - gx0) * k / 3f
            fill.color = Retro.withAlpha(Retro.INK, 0.07f * a)
            c.drawRect(x - 0.5f * d, gy0, x + 0.5f * d, gy1, fill)
            hintPaint.color = Retro.withAlpha(Retro.FAINT, a)
            c.drawText(if (k == 3) "NOW" else "${gSpan * (3 - k) / 3}H", x, gy1 + 24f * d, hintPaint)
        }
        if (hist.isEmpty()) {
            datePaint.textAlign = Paint.Align.CENTER
            datePaint.textSize = 14f * d
            datePaint.color = Retro.withAlpha(Retro.DIM, a)
            c.drawText(if (gl.value == null) "Waiting for a reading…" else "No readings in the last $gSpan hours", (gx0 + gx1) / 2f, (gy0 + gy1) / 2f, datePaint)
            datePaint.textAlign = Paint.Align.LEFT
            datePaint.textSize = 16f * d
        } else {
            // The line draws itself left to right as the card opens.
            val reveal = gx0 + (gx1 - gx0) * p.coerceIn(0f, 1f)
            graphPath.reset()
            var started = false
            for (pt in hist) {
                val x = xOf(pt.first)
                if (x < gx0 - 2f * d || x > reveal) continue
                val y = yOf(pt.second.toFloat())
                if (!started) { graphPath.moveTo(x, y); started = true } else graphPath.lineTo(x, y)
            }
            stroke.color = Retro.withAlpha(Retro.INK, 0.35f * a)
            stroke.strokeWidth = 1.5f * d
            c.drawPath(graphPath, stroke)
            // Over a whole day the dots are closer together, so they're smaller.
            val dotR = (3.6f - 0.09f * gSpanP.value).coerceIn(1.4f, 3f) * d
            for (pt in hist) {
                val x = xOf(pt.first)
                if (x < gx0 - 2f * d || x > reveal) continue
                fill.color = Retro.withAlpha(glucoseColor(pt.second), a)
                c.drawCircle(x, yOf(pt.second.toFloat()), dotR, fill)
            }
        }
        // How far back, along the bottom.
        val pw = (right - left - 40f * d - 16f * d) / 3f
        for (i in 0 until 3) {
            val r = gPills[i]
            val l = left + 20f * d + i * (pw + 8f * d)
            r.set(l, top + h - 52f * d, l + pw, top + h - 18f * d)
            val on = G_SPANS[i] == gSpan
            fill.color = Retro.withAlpha(Retro.INK, (if (on) 0.18f else 0.06f) * a)
            c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, fill)
            hintPaint.color = Retro.withAlpha(if (on) Retro.INK else Retro.DIM, a)
            c.drawText(G_NAMES[i], r.centerX(), r.centerY() + hintPaint.textSize * 0.36f, hintPaint)
        }
        hintPaint.textAlign = Paint.Align.LEFT
        c.restore()
    }

    // ---------------------------------------------------------------- hold-an-app menu

    private fun openMenu(m: AppMenu) {
        qSwipe = false
        qDragging = false
        menu = m
        menuOpen = true
        menuDown = -1
        buildMenu()
        menuP.snap(0f)
        menuP.to(1f)
        invalidate()
    }

    private fun closeMenu() {
        menuOpen = false
        menuDown = -1
        menuP.to(0f)
        invalidate()
    }

    private fun buildMenu() {
        val m = menu ?: return
        menuLabels.clear()
        menuActions.clear()
        menuPics.clear()
        fun add(label: String, pic: android.graphics.drawable.Drawable? = null, action: () -> Unit) { menuLabels.add(label); menuActions.add(action); menuPics.add(pic) }
        for (sc in host.appShortcuts(m.app)) add(sc.label, sc.icon ?: m.app.icon) { closeMenu(); sc.open() }
        add("Replace") {
            closeMenu()
            if (m.quick >= 0) host.pickForQuick(m.quick, false) else host.pickForSlot(m.ring, m.slot, false)
        }
        add("Change icon") {
            closeMenu()
            host.iconMenu(m.app)
        }
        if (m.app.isWeb) add("Delete web app") { closeMenu(); host.deleteWebApp(m.app) }
        else add("App info") { closeMenu(); host.openAppInfo(m.app) }
        if (host.removable(m.app)) add("Uninstall") { closeMenu(); host.uninstall(m.app) }
        add("Remove") {
            closeMenu()
            if (m.quick >= 0) host.clearQuick(m.quick) else host.clearSlot(m.ring, m.slot)
        }
    }

    private fun layoutMenu() {
        val m = menu ?: return
        val w = 212f * d
        val h = menuHeadH + menuLabels.size * menuRowH + 8f * d
        var left = m.x - 30f * d - w
        if (left < 14f * d) left = m.x + 34f * d
        left = left.coerceIn(14f * d, width - w - 14f * d)
        val top = (m.y - h / 2f).coerceIn(56f * d, height - h - 40f * d)
        menuRect.set(left, top, left + w, top + h)
    }

    private fun menuRowAt(x: Float, y: Float): Int {
        if (!menuRect.contains(x, y)) return -2
        val row = ((y - menuRect.top - menuHeadH) / menuRowH).toInt()
        return if (y < menuRect.top + menuHeadH || row !in menuLabels.indices) -1 else row
    }

    private fun onMenuTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = menuRowAt(e.x, e.y)
                if (r == -2) { closeMenu(); swallow = true; return }
                menuDown = r
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val r = menuRowAt(e.x, e.y)
                val down = menuDown
                menuDown = -1
                if (r >= 0 && r == down) { buzz(TICK); menuActions[r]() }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { menuDown = -1; invalidate() }
        }
    }

    private fun drawMenu(c: Canvas) {
        val p = menuP.value
        val m = menu ?: return
        if (p <= 0.01f) { if (!menuOpen) menu = null; return }
        layoutMenu()
        val a = p.coerceIn(0f, 1f)
        fill.color = Retro.withAlpha(Retro.BG, 0.3f * a)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        c.save()
        val pivotX = if (menuRect.right < m.x) menuRect.right else menuRect.left
        c.scale(0.6f + 0.4f * p, 0.6f + 0.4f * p, pivotX, m.y.coerceIn(menuRect.top, menuRect.bottom))
        drawGlassPanel(c, menuRect, 22f * d, a)
        // Header: the app's name
        hintPaint.color = Retro.withAlpha(Retro.DIM, a)
        val head = ell(m.app.label.uppercase(), hintPaint, menuRect.width() - 36f * d)
        c.drawText(head, menuRect.left + 18f * d, menuRect.top + 24f * d, hintPaint)
        datePaint.textSize = 16f * d
        for (k in menuLabels.indices) {
            val top = menuRect.top + menuHeadH + k * menuRowH
            if (k == menuDown) {
                fill.color = Retro.withAlpha(Retro.INK, 0.1f * a)
                c.drawRect(menuRect.left + 6f * d, top + 2f * d, menuRect.right - 6f * d, top + menuRowH - 2f * d, fill)
            }
            // A clearer line where the app's own shortcuts end and Pane's rows begin.
            val turn = k > 0 && menuPics[k] == null && menuPics[k - 1] != null
            fill.color = Retro.withAlpha(Retro.INK, (if (turn) 0.3f else 0.1f) * a)
            c.drawRect(menuRect.left + 16f * d, top, menuRect.right - 16f * d, top + 1f * d, fill)
            datePaint.color = Retro.withAlpha(if (menuLabels[k] == "Remove") Retro.RETRO_RING[3] else Retro.INK, a)
            val pic = menuPics[k]
            var tx = menuRect.left + 18f * d
            if (pic != null) {
                val half = 12f * d
                val px = tx + half
                val py = top + menuRowH / 2f
                pic.setBounds((px - half).toInt(), (py - half).toInt(), (px + half).toInt(), (py + half).toInt())
                pic.alpha = (255 * a).toInt()
                pic.draw(c)
                pic.alpha = 255
                tx += 34f * d
            }
            c.drawText(ell(menuLabels[k], datePaint, menuRect.right - 16f * d - tx), tx, top + menuRowH / 2f + 6f * d, datePaint)
        }
        c.restore()
    }

    private fun drawFingerprint(c: Canvas, cx: Float, cy: Float, scale: Float, color: Int) {
        printPaint.color = color
        printPaint.strokeWidth = 1.6f * d * scale
        // A whorl: tight core, then ridges that open up and break, like a real print.
        for (k in PRINT_STARTS.indices) {
            val r = (2.2f + k * 2.7f) * d * scale
            printOval.set(cx - r * 0.9f, cy - r * 1.1f, cx + r * 0.9f, cy + r * 1.1f)
            c.drawArc(printOval, PRINT_STARTS[k], PRINT_SWEEPS[k], false, printPaint)
        }
    }

    private fun drawPuck(c: Canvas) {
        val b = bloom.value.coerceIn(0f, 1f)
        if (quickN <= 0) {
            stroke.color = Retro.withAlpha(Retro.DASH, 1f - b)
            stroke.strokeWidth = 1.5f * d
            c.drawCircle(ax, ay, 44f * d, stroke)
        }
        val scale = (1f - 0.18f * press.value) * puckArrive.value
        val r = 30f * d * scale
        val hi = if (cat >= 0) catHi[cat].value.coerceIn(0f, 1f) else 0f
        if (glassOn) {
            glassFill.alpha = 255
            c.drawCircle(ax, ay, r, glassFill)
            frost({ p -> c.drawCircle(ax, ay, r, p) }, 1.4f)
            if (cat >= 0) {
                fill.color = Retro.withAlpha(Retro.RING[cat], 0.4f * hi)
                c.drawCircle(ax, ay, r, fill)
            }
            stroke.color = Retro.withAlpha(Retro.INK, 0.22f)
            stroke.strokeWidth = 1f * d
            c.drawCircle(ax, ay, r, stroke)
            glintCircle(c, ax, ay, r, 1f)
        } else {
            fill.color = if (cat >= 0) Retro.blend(Retro.INK, Retro.RING[cat], hi) else Retro.INK
            c.drawCircle(ax, ay, r, fill)
        }
        drawTimerRing(c, r, b)
    }

    /**
     * A Chime timer as a ring round the dot, draining as it runs (paused: still and dimmer; done: full and
     * pulsing), its time inside the dot in the clock's own font. When the dot sits partly off the screen, the
     * ring runs from one edge of the screen round to the other and empties along that. It steps aside while
     * you hold the dot.
     */
    private fun drawTimerRing(c: Canvas, r: Float, bloomed: Float) {
        val t = host.chime.shown()
        timerShown = t != null
        timerRinging = t?.ringing == true
        if (t == null) return
        val a = (1f - bloomed) * puckArrive.value.coerceIn(0f, 1f)
        if (a <= 0.01f) return
        val left = t.remaining()
        val frac = if (t.ringing || t.total <= 0) 1f else (left.toFloat() / t.total).coerceIn(0f, 1f)
        val rr = r + 7f * d
        val col = if (t.ringing || (t.running && left < 10_000L)) Retro.RETRO_RING[0] else Retro.RING[1]
        // Done: it breathes, slow and even.
        val pulse = if (t.ringing) 0.72f + 0.28f * kotlin.math.cos((SystemClock.uptimeMillis() % 1600L) / 1600.0 * 2.0 * Math.PI).toFloat() else 1f
        // The part of the ring that's on screen: its first and last angle, going clockwise.
        var start = -90f
        var sweep = 360f
        val edge = 6f * d
        var off = -1
        for (k in 0 until 360) {
            val rad = Math.toRadians(k.toDouble())
            val x = ax + rr * kotlin.math.cos(rad).toFloat()
            val y = ay + rr * kotlin.math.sin(rad).toFloat()
            if (x < edge || x > width - edge || y < edge || y > height - edge) { off = k; break }
        }
        if (off >= 0) {
            // Walk round from just past the hidden part to find where the screen begins and ends.
            var first = -1
            var last = -1
            for (step in 1..360) {
                val k = (off + step) % 360
                val rad = Math.toRadians(k.toDouble())
                val x = ax + rr * kotlin.math.cos(rad).toFloat()
                val y = ay + rr * kotlin.math.sin(rad).toFloat()
                val on = x >= edge && x <= width - edge && y >= edge && y <= height - edge
                if (on && first < 0) first = k
                if (on) last = k
                if (!on && first >= 0) break
            }
            if (first < 0) return
            start = first.toFloat()
            sweep = ((last - first + 360) % 360).toFloat().coerceAtLeast(1f)
        }
        stroke.strokeWidth = 3f * d
        stroke.strokeCap = Paint.Cap.ROUND
        timerArc.set(ax - rr, ay - rr, ax + rr, ay + rr)
        stroke.color = Retro.withAlpha(Retro.INK, 0.14f * a)
        c.drawArc(timerArc, start, sweep, false, stroke)
        stroke.color = Retro.withAlpha(col, (if (t.running || t.ringing) 0.95f else 0.5f) * a * pulse)
        // It empties from the start's end: what's left runs from the far edge back.
        val run = sweep * frac
        c.drawArc(timerArc, start + sweep - run, run, false, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
        if (frac in 0.01f..0.99f) {
            val ang = Math.toRadians((start + sweep - run).toDouble())
            fill.color = Retro.withAlpha(col, a)
            c.drawCircle(ax + rr * kotlin.math.cos(ang).toFloat(), ay + rr * kotlin.math.sin(ang).toFloat(), 3.2f * d, fill)
        }
        // The time, inside the dot, in the clock's font, made to fit; only while the whole dot is on screen
        // (half a dot would cut it off, so then the ring alone says how long is left).
        val inside = minOf(ax - r, width - ax - r, ay - r, height - ay - r)
        val textA = ((inside + 2f * d) / (8f * d)).coerceIn(0f, 1f)
        if (textA <= 0.01f) return
        val label = if (t.ringing) "Done" else ChimeLink.clock(left)
        timerPaint.typeface = Fonts.clock(host.prefs.clockFont)
        timerPaint.textSize = 17f * d
        val fit = r * 1.55f
        val tw = timerPaint.measureText(label)
        if (tw > fit) timerPaint.textSize *= fit / tw
        timerPaint.color = Retro.withAlpha(if (glassOn) Retro.INK else Retro.BG, (if (t.running || t.ringing) 0.95f else 0.55f) * a * pulse * textA)
        c.drawText(label, ax, ay + timerPaint.textSize * 0.35f, timerPaint)
    }

    private val timerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum" }
    private val timerArc = RectF()

    /** A tap on the dot while a timer shows: pause or go on (a done one stops). The pill offers Cancel. */
    private fun tapTimer() {
        val t = host.chime.shown() ?: return
        buzz(TICK)
        if (t.ringing) { host.chime.cancel(t.id); return }
        if (host.chime.toggle(t.id)) host.timerToggled(t)
    }

    /** The screen's own corner radius, so a full-screen pane matches the display's rounded corners. */
    private fun screenCorner(): Float {
        val r = rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        return if (r > 0) r.toFloat() else 40f * d
    }

    /** Returns true while the reveal is animating. */
    private fun drawReveal(c: Canvas, now: Long): Boolean {
        val app = revealApp ?: return false
        val alpha = if (revealing) 1f else revealFade.value.coerceIn(0f, 1f)
        if (alpha <= 0.01f) return false
        val zoom = sOpenAnim == 5
        val dip = sOpenAnim == 2 || sOpenAnim == 4
        val ms = (if (zoom) 440f else if (dip) 230f else 340f) / speed
        val t = if (revealing) ((now - revealStart) / ms).coerceIn(0f, 1f) else 1f
        val eased = 1f - (1f - t).pow(3)
        // The last stretch of every style blends into the color the app starts on, so the switch
        // to the app lands on (nearly) the same color instead of popping.
        val appBg = host.appBackground(app)
        val endT = ((t - (if (zoom) 0.5f else 0.62f)) / (if (zoom) 0.5f else 0.38f)).coerceIn(0f, 1f)
        val blend = endT * endT * (3f - 2f * endT)
        if (dip) {
            // Fade: the home screen fades into the app's own background, then the app appears.
            fill.color = Retro.withAlpha(appBg, alpha * (t * t * (3f - 2f * t)))
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        } else if (zoom) {
            // Glass zoom: the bubble swells into a frosted pane that fills the screen, the app's
            // icon riding in the middle, then the app fades in over it.
            val r0 = 28f * d
            zoomRect.set(
                lerp(revealX - r0, 0f, eased), lerp(revealY - r0, 0f, eased),
                lerp(revealX + r0, width.toFloat(), eased), lerp(revealY + r0, height.toFloat(), eased),
            )
            val rad = lerp(r0, screenCorner(), eased)
            drawGlassPanel(c, zoomRect, rad, alpha)
            fill.color = Retro.withAlpha(revealColor, 0.12f * alpha * eased)
            c.drawRoundRect(zoomRect, rad, rad, fill)
            // The frosted pane turns into the app's own background...
            fill.color = Retro.withAlpha(appBg, alpha * blend)
            c.drawRoundRect(zoomRect, rad, rad, fill)
            // ...while the icon rides to the middle, swells a little and fades away.
            val ia = alpha * (1f - blend)
            val cx = lerp(revealX, width / 2f, eased)
            val cy = lerp(revealY, height / 2f - 20f * d, eased)
            val ir = lerp(24f * d, 46f * d, eased) * (1f + 0.18f * blend)
            if (ia > 0.01f) {
                drawDisc(c, cx, cy, ir, ia, 0.3f, revealColor, photoGlass)
                Glyph.drawInside(c, app, cx, cy, ir, ia, revealColor, 0.3f)
            }
            val ta = ((t - 0.3f) / 0.3f).coerceIn(0f, 1f) * ia
            if (ta > 0f) {
                datePaint.textAlign = Paint.Align.CENTER
                datePaint.textSize = 17f * d
                datePaint.color = Retro.withAlpha(Retro.INK, ta * 0.9f)
                val shown = ell(app.label, datePaint, width - 64f * d)
                c.drawText(shown, cx, cy + ir + 34f * d + 6f * d * (1f - ta), datePaint)
                datePaint.textAlign = Paint.Align.LEFT
                datePaint.textSize = 16f * d
            }
        } else {
            val maxR = hypot(max(revealX, width - revealX), max(revealY, height - revealY))
            fill.color = Retro.withAlpha(Retro.blend(revealColor, appBg, blend), alpha)
            c.drawCircle(revealX, revealY, lerp(28f * d, maxR, eased), fill)
            val ta = ((t - 0.35f) / 0.3f).coerceIn(0f, 1f) * alpha * (1f - blend)
            if (ta > 0f && sOpenAnim == 0) {
                revealPaint.color = Retro.withAlpha(Retro.BG, ta)
                val shown = ell(app.label, revealPaint, width - 64f * d)
                c.drawText(shown, width / 2f, height / 2f + 8f * d * (1f - ta), revealPaint)
            }
        }
        if (revealing && t >= 1f && !revealLaunched) {
            revealLaunched = true
            val size = (56f * d).toInt()
            val bounds = Rect((revealX - size / 2).toInt(), (revealY - size / 2).toInt(), (revealX + size / 2).toInt(), (revealY + size / 2).toInt())
            post { host.openApp(app, bounds) }
            removeCallbacks(revealSafety)
            postDelayed(revealSafety, 1600L)
        }
        return revealing || alpha > 0.01f
    }

    companion object {
        private val G_SPANS = intArrayOf(3, 6, 24)
        private val G_NAMES = arrayOf("3 HOURS", "6 HOURS", "24 HOURS")
        private val G_TITLES = arrayOf("GLUCOSE · LAST 3 HOURS", "GLUCOSE · LAST 6 HOURS", "GLUCOSE · LAST 24 HOURS")
        private const val TICK = 0
        private const val LONG = 1
        private const val CONFIRM = 2
        private const val SOFT = 3
        /** How long to hold on a filled slot before it switches to "change this". */
        private const val HOLD_MS = 1000L
        /** The progress ring only starts filling after this, so sweeping past never shows it. */
        private const val HOLD_GRACE = 260L
        private const val CLOCK_ROLL_MS = 900L
        /** How long this morning's develop takes. */
        private const val DEVELOP_MS = 2600L
        /** Hold this long on a folder mid-drag and it opens right there. */
        private const val FOLDER_HOLD = 500L
        private const val SWEEP_MS = 700f
        /** How far the photo zooms in while you hold the dot. */
        private const val BG_ZOOM = 0.045f
        /** How far the photo blurs while you hold the dot (dp): soft, strong. */
        private val HOLD_BLUR_DP = floatArrayOf(0f, 9f, 18f)
        private val FOLDER_DX = floatArrayOf(-1f, 1f, -1f, 1f)
        private val FOLDER_DY = floatArrayOf(-1f, -1f, 1f, 1f)
        private val PRINT_STARTS = floatArrayOf(250f, 190f, 215f, 160f, 200f, 145f, 185f)
        private val PRINT_SWEEPS = floatArrayOf(160f, 240f, 250f, 285f, 255f, 300f, 240f)
    }
}

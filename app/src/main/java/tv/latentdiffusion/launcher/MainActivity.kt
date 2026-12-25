package tv.latentdiffusion.launcher

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.File
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity(), ArcView.Host, SetupView.Actions {

    internal lateinit var store: Store
    internal lateinit var repo: AppRepo
    internal lateinit var arc: ArcView
    internal lateinit var sheet: PickerSheet
    internal lateinit var setup: SetupView
    internal lateinit var glanceImpl: Glance
    private lateinit var chimeImpl: ChimeLink
    internal lateinit var scratch: ScratchPad
    internal lateinit var placer: PhotoPlacer
    /** Whether today's Daily Portrait pic is in (for its piece and the note on coming home). */
    private lateinit var portrait: DailyPortrait
    private var portraitNudgePending = false
    private var lastPortraitNudge = 0L
    private var tickDay = java.time.LocalDate.now()
    internal lateinit var glucoseImpl: Glucose
    private var backdrop: Bitmap? = null
    /** What the photo in [backdrop] was made from (the file, its color tone and blur). */
    private var backdropSig = ""
    private var backdropGen = 0
    private val lookFile by lazy { File(filesDir, HomeBackdrop.LOOK_FILE) }
    internal lateinit var undoPill: UndoPill
    /** Adding to the calendar, from its pane and from search. */
    internal val plans by lazy {
        Plans(this, store, ask, { words, undo -> if (undo == null) toast(words) else undoPill.show(words, Retro.RING[1], undo = undo) },
            { requestPermissions(arrayOf(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR), REQ_PLAN) }) { day ->
            calendar.planned(day)
            PieceData.ensureCalendar(this, store, force = true) { arc.invalidate() }
        }
    }
    /** Home as it was, melting into home as it is (the next photo, another set or profile). */
    private lateinit var veil: Veil
    /** Pane's own card for asking and telling (never the phone's dialogs). */
    internal lateinit var ask: Ask
    private lateinit var iconMenu: IconMenu
    internal lateinit var tour: Tour
    internal lateinit var calendar: CalendarPage
    private lateinit var lookEditor: LookEditor
    internal lateinit var widgetBar: WidgetBar
    private lateinit var widgetLayer: WidgetLayer
    private val widgetHost by lazy { android.appwidget.AppWidgetHost(applicationContext, WIDGET_HOST_ID) }
    private val widgetMgr by lazy { android.appwidget.AppWidgetManager.getInstance(this) }
    private var pendingWidget: Pair<Int, android.appwidget.AppWidgetProviderInfo>? = null
    private var torchId: String? = null
    private val torchCallback = object : android.hardware.camera2.CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torchId || torchId == null) {
                PieceData.torchOn = enabled
                if (::arc.isInitialized) arc.invalidate()
            }
        }
    }
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> PieceData.dndChanged()
                android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED -> PieceData.alarmChanged()
            }
            if (::arc.isInitialized) arc.invalidate()
        }
    }
    /** The app whose new icon picture is being picked. */
    private var iconTarget: String? = null
    @Volatile private var backdropBlur: Bitmap? = null
    private val backdropFile by lazy { File(filesDir, "backdrop.jpg") }
    /** Photos that take turns as the backdrop. */
    /** The set in use's photos: the first set in "album", the others each in "sets/<id>". */
    private val albumDir: File
        get() = (if (store.albumSet.isEmpty()) File(filesDir, "album") else File(filesDir, "sets/${store.albumSet}")).apply { mkdirs() }
    /** This morning's develop is waiting for home to show. */
    private var developPending = false

    /** Screen off: a quiet moment to change the photo (nobody sees it swap). Unlock: maybe develop. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> { profileTurn(); albumTurn(screenOff = true) }
                Intent.ACTION_USER_PRESENT -> unlocked()
            }
        }
    }

    override val prefs: Store get() = store
    override val glance: Glance get() = glanceImpl
    override val chime: ChimeLink get() = chimeImpl

    override fun scratchDrag(dx: Float, start: Boolean, fromX: Float) {
        if (!::scratch.isInitialized) return
        if (start) scratch.beginDrag(fromX)
        scratch.dragTo(dx)
    }

    override fun scratchRelease(vx: Float) {
        if (::scratch.isInitialized) scratch.release(vx)
    }

    /** Paused from the dot: the pill offers Cancel; started again: a quiet word. */
    override fun timerToggled(t: ChimeLink.T) {
        if (!::undoPill.isInitialized) return
        val name = t.label.ifBlank { "Timer" }
        if (t.running) {
            undoPill.show("$name paused", Retro.RING[1], "Cancel", 5000L) {
                val now = chimeImpl.timers.firstOrNull { it.id == t.id } ?: t
                if (chimeImpl.cancel(t.id)) timerCancelled(now)
            }
        } else undoPill.show("$name going again", Retro.RING[1], "OK", 2000L) {}
    }

    /** Cancelled from the dot: the pill offers it back (a new timer for what was left, same name). */
    override fun timerCancelled(t: ChimeLink.T) {
        if (!::undoPill.isInitialized) return
        val left = (t.remaining() / 1000L).toInt()
        val name = t.label.ifBlank { "Timer" }
        if (t.ringing || left <= 0) { undoPill.show("$name stopped", Retro.RING[1], "OK", 2500L) {}; return }
        undoPill.show("$name cancelled", Retro.RING[1]) { chimeImpl.startTimer(left, t.label) }
    }
    override val glucose: Glucose get() = glucoseImpl

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIME_TICK) {
                arc.invalidate()
                // A new day: ask Daily Portrait again.
                val today = java.time.LocalDate.now()
                if (today != tickDay) { tickDay = today; if (::portrait.isInitialized) portrait.refresh() }
                // Keeps the weather (and the rain on the glass) fresh while the home screen stays up; it's at most every half hour.
                if (::glanceImpl.isInitialized) glanceImpl.refreshWeather(false)
                profileTurn()
            } else arc.timeChanged()
            night.update()
        }
    }

    private val appsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String?, user: UserHandle?) = refreshApps(packageName)
        override fun onPackageAdded(packageName: String?, user: UserHandle?) = refreshApps(packageName)
        override fun onPackageChanged(packageName: String?, user: UserHandle?) = refreshApps(packageName)
        override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = refreshApps(*(packageNames ?: emptyArray()))
        override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = refreshApps(*(packageNames ?: emptyArray()))
        // A web app (or other shortcut) was pinned, changed or removed.
        override fun onShortcutsChanged(packageName: String, shortcuts: MutableList<android.content.pm.ShortcutInfo>, user: UserHandle) {
            // Apps update their other shortcuts constantly (messaging, etc.); only pinned ones live here.
            val pinned = shortcuts.filter { it.isPinned && it.isEnabled }.map { it.id }.toSet()
            val have = repo.apps.filter { it.shortcutPkg == packageName }.mapNotNull { it.shortcutId }.toSet()
            if (pinned != have) refreshApps(packageName)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingPackages = HashSet<String>()
    /** Installs and updates often arrive as a burst of callbacks: reload once, a moment after the last. */
    private val reloadRunnable = Runnable {
        val changed = HashSet(pendingPackages)
        pendingPackages.clear()
        repo.reloadAsync(changed) {
            sheet.refresh()
            arc.dataChanged()
        }
    }
    private lateinit var night: NightOverlay
    private var wasStopped = false
    private var photoColors: IntArray? = null
    private var urgentBuzzedFor = 0L
    private var pendingReport: ((String) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        Fonts.init(this, store.appFont)
        window.setDecorFitsSystemWindows(false)

        Glyph.style = store.iconStyle; Glyph.tintRing = store.iconTint; Glyph.overrides = store.iconOverrides()
        repo = AppRepo(this, store)
        repo.reload()
        repo.prewarm(store.placedKeys())
        applyRingColors()
        if (store.lookBase == null) store.lookBase = store.lookNow
        loadBackdrop()
        // Know right away whether the wallpaper already matches, so a fresh start never paints its
        // own copy of the photo first and then swaps to the wallpaper.
        checkWallpaper()
        glanceImpl = Glance(this, store) { if (::arc.isInitialized) arc.invalidate() }
        chimeImpl = ChimeLink(this) { if (::arc.isInitialized) arc.invalidate() }
        glucoseImpl = Glucose(applicationContext, store) { onGlucose() }
        portrait = DailyPortrait(this) {
            if (::arc.isInitialized) arc.invalidate()
            // Just came home: maybe the little note, once things have settled.
            if (portraitNudgePending) {
                portraitNudgePending = false
                mainHandler.postDelayed({ maybePortraitNudge() }, 900L)
            }
        }

        val root = FrameLayout(this)
        arc = ArcView(this, this)
        sheet = PickerSheet(this, repo, store)
        sheet.onAddWebApp = { url -> addWebApp(url) }
        sheet.say = { toast(it) }
        sheet.onPlan = { plans.add(it) }
        sheet.planWords = { plans.whenWords(it) }
        sheet.glassSource = {
            val p = backdrop
            val b = backdropBlur
            if (store.backdrop == 2 && p != null && b != null) p to b else null
        }
        setup = SetupView(this, store, this)
        setup.glassSource = sheet.glassSource
        setup.say = { undoPill.say(it) }
        night = NightOverlay(this, store)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        root.addView(arc, FrameLayout.LayoutParams(match, match))
        veil = Veil(this) { c -> drawHomeForGlass(c) }
        root.addView(veil, FrameLayout.LayoutParams(match, match))
        // Real Android widgets sit right over their pieces.
        widgetLayer = WidgetLayer(this, widgetHost, widgetMgr)
        // Holding a real widget opens the home menu, the same as holding anywhere else.
        widgetLayer.onHold = { x, y -> arc.openHomeMenuAt(x, y) }
        widgetLayer.onHoldTouch = { ev -> arc.onTouchEvent(ev) }
        root.addView(widgetLayer, FrameLayout.LayoutParams(match, match))
        calendar = CalendarPage(this, store, { c -> drawHomeForGlass(c) }) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_CALENDAR), REQ_CALENDAR)
        }
        calendar.onPinsChanged = { arc.invalidate() }
        calendar.onAdd = { plans.card(it) }
        root.addView(calendar, FrameLayout.LayoutParams(match, match))
        root.addView(setup, FrameLayout.LayoutParams(match, match))
        root.addView(sheet, FrameLayout.LayoutParams(match, match))
        undoPill = UndoPill(this, { store.haptics != 0 }) { sheet.glassSource?.invoke() }
        root.addView(undoPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL))
        sheet.undoable = { message, change -> withUndo(message, change) }
        lookEditor = LookEditor(this, store, { sheet.glassSource?.invoke() }, object : LookEditor.Listener {
            override fun lookChanged(regrade: Boolean) = this@MainActivity.lookChanged(regrade)
            override fun homeChanged() = arc.invalidate()
            override fun clockBehindChanged() = updateSubject(false)
            override fun previewWeather(mode: Int) { arc.previewWeather = mode }
            override fun adjusting(on: Boolean) { arc.liveAdjusting = on }
            override fun photoIsTall(): Boolean? = this@MainActivity.photoIsTall()
            override fun photoInSet() = store.backdrop == 2 && store.albumCurrent.isNotEmpty() && albumFiles().size > 1
            override fun closed() {
                arc.previewLook = false
                arc.previewWeather = -1
                arc.liveAdjusting = false
                settingsChanged() // the system wallpaper catches up once, now
            }
        })
        root.addView(lookEditor, FrameLayout.LayoutParams(match, match))
        widgetBar = WidgetBar(this, store, { sheet.glassSource?.invoke() }, object : WidgetBar.Listener {
            override fun pieces(): List<HomeWidgets.Piece>? = arc.widgetPieces()
            override fun select(uid: Int) = arc.selectPiece(uid)
            override fun changed() { noteEdit(); arc.piecesStyled(); offerEditUndo("Changed") }
            override fun redraw() = arc.invalidate()
            override fun naturalSize(p: HomeWidgets.Piece): Pair<Float, Float> = arc.pieceNaturalSize(p)
            override fun add(type: Int) {
                when (type) {
                    HomeWidgets.APPWIDGET -> pickAppWidget()
                    HomeWidgets.DOODLE -> {
                        closeWidgetEditor()
                        scratch.open()
                        toast("Draw it, then Pin to home in the pen's options.")
                    }
                    HomeWidgets.TEXT -> arc.addPiece(type)?.let { editPieceText(it) }
                    HomeWidgets.STEPS -> { arc.addPiece(type); if (!PieceData.hasSteps(this@MainActivity)) askForSteps() }
                    HomeWidgets.NEXT_EVENT, HomeWidgets.WEEK -> {
                        arc.addPiece(type)
                        if (!PieceData.hasCalendar(this@MainActivity))
                            requestPermissions(arrayOf(android.Manifest.permission.READ_CALENDAR), REQ_CALENDAR)
                    }
                    else -> arc.addPiece(type)
                }
            }
            override fun remove() = arc.removePiece()
            override fun nudge(dx: Int, dy: Int) { noteEdit(); arc.nudgePiece(dx, dy) }
            override fun nudgeDone() { arc.nudgeDone(); offerEditUndo("Moved") }
            override fun align(v: Int) { noteEdit(); arc.alignPiece(v); offerEditUndo("Changed") }
            override fun vAlign(v: Int) { noteEdit(); arc.vAlignPiece(v); offerEditUndo("Changed") }
            override fun moveTo(where: Int) { noteEdit(); arc.movePiece(where); offerEditUndo("Moved") }
            override fun reset() {
                // Back to the built-in layout (with a way back to yours).
                val before = store.homeWidgetsJson
                closeWidgetEditor()
                HomeWidgets.clear(store)
                arc.invalidate()
                undoPill.show("Back to the built-in layout", Retro.RING[1]) { restoreWidgets(before) }
            }
            override fun done() = closeWidgetEditor()
            override fun editText(p: HomeWidgets.Piece) = editPieceText(p)
            override fun connectSteps() = askForSteps()
            override fun partners(p: HomeWidgets.Piece): List<HomeWidgets.Piece> = arc.piecePartners(p)
            override fun join(p: HomeWidgets.Piece, o: HomeWidgets.Piece) = arc.joinPiece(p, o)
            override fun separate(p: HomeWidgets.Piece) = arc.separatePiece(p)
            override fun setScale(p: HomeWidgets.Piece, s: Float) { noteEdit(); arc.setPieceScale(p, s) }
            override fun setStretch(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?) { noteEdit(); arc.setPieceStretch(p, wDp, hDp) }
            override fun setPill(p: HomeWidgets.Piece, wDp: Float?, hDp: Float?) { noteEdit(); arc.setPiecePill(p, wDp, hDp) }
            override fun pillSize(p: HomeWidgets.Piece): Pair<Float, Float> = arc.piecePillSize(p)
            override fun matchPill(p: HomeWidgets.Piece, o: HomeWidgets.Piece) { noteEdit(); arc.matchPiecePill(p, o) }
            override fun matchText(p: HomeWidgets.Piece, o: HomeWidgets.Piece) { noteEdit(); arc.matchPieceText(p, o) }
            override fun sizeDone() { arc.pieceSizeDone(); offerEditUndo("Resized") }
            override fun gridChanged() = arc.invalidate()
            override fun setPadding(p: HomeWidgets.Piece, xDp: Float?, yDp: Float?) { noteEdit(); arc.setPiecePadding(p, xDp, yDp) }
            override fun padding(p: HomeWidgets.Piece): Pair<Float, Float> = arc.piecePadding(p)
            override fun setTurn(p: HomeWidgets.Piece, v: Int) { noteEdit(); arc.setPieceTurn(p, v); offerEditUndo("Turned") }
        })
        root.addView(widgetBar, FrameLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM))
        undoPill.above = {
            when {
                ::ask.isInitialized && ask.isOpen -> ask.coverBottom()
                ::scratch.isInitialized && scratch.isOpen -> scratch.coverBottom()
                widgetBar.isOpen -> widgetBar.coverBottom()
                else -> setup.coverBottom()
            }
        }
        // The bar hops and changes height; the undo pill keeps just above it.
        widgetBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (undoPill.visibility == android.view.View.VISIBLE) undoPill.reposition() }
        iconMenu = IconMenu(this, store) { sheet.glassSource?.invoke() }
        root.addView(iconMenu, FrameLayout.LayoutParams(match, match))
        tour = Tour(this, store, { sheet.glassSource?.invoke() }) {
            when {
                !isResumedNow || setup.isShowing || widgetBar.isOpen || lookEditor.isOpen || placer.isOpen || ask.isOpen || iconMenu.isOpen -> "other"
                sheet.isOpen -> if (sheet.isSearch) "search" else "other"
                calendar.isOpen -> "calendar"
                scratch.isOpen -> "pad"
                else -> arc.busyWith
            }
        }
        root.addView(tour, FrameLayout.LayoutParams(match, match))
        scratch = ScratchPad(this, store, { c -> drawHomeForGlass(c) }) { msg, action, act ->
            if (::undoPill.isInitialized) undoPill.show(msg, Retro.RING[1], action, if (act == null) 2500L else 5000L) { act?.invoke() }
        }
        scratch.onPin = { lines, text -> pinDrawing(lines, text) }
        root.addView(scratch, FrameLayout.LayoutParams(match, match))
        placer = PhotoPlacer(this, store, { albumFiles() }) { changed ->
            // The one showing now was moved: show it as it was left.
            if (store.backdrop == 2 && store.albumCurrent in changed) useAlbumPhoto(store.albumCurrent)
            if (changed.isNotEmpty()) status(if (changed.size == 1) "Placed 1 photo." else "Placed ${changed.size} photos.")
        }
        root.addView(placer, FrameLayout.LayoutParams(match, match))
        ask = Ask(this, { store.haptics != 0 }) { sheet.glassSource?.invoke() }
        root.addView(ask, FrameLayout.LayoutParams(match, match))
        widgetBar.ask = ask
        mendPhotoSets()
        Profiles.sweep(this, store)
        Doodles.sweep(this, store)
        Dots.onChange = { dotsChanged() }
        repo.markBadges()
        sheet.onAppMenu = { app, fromList -> openIconMenu(app, fromList) }
        root.addView(night, FrameLayout.LayoutParams(match, match))
        setContentView(root)

        if (!store.setupDone) setup.show(first = true)
        else if (reopenSettings) { reopenSettings = false; setup.show(first = false) }

        getSystemService(LauncherApps::class.java)?.registerCallback(appsCallback, Handler(Looper.getMainLooper()))

        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        // Screen off (the next photo, out of sight) and unlock (this morning's develop) even while away.
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }, Context.RECEIVER_NOT_EXPORTED)
        // A Settings page slides aside with the back gesture; anything open over Settings still closes first.
        setup.covered = { widgetBar.isOpen || iconMenu.isOpen || lookEditor.isOpen || sheet.isOpen || placer.isOpen || ask.isOpen }
        setup.otherBack = { handleBack() }
        DebugHooks.handle(this, intent)
    }

    /** The backdrop setting changed from outside Settings (screenshots): read it again. */
    internal fun reloadBackdrop() { loadBackdrop(); settingsChanged() }

    private fun handleBack() {
        when {
            ask.isOpen -> ask.hide()
            widgetBar.isOpen -> if (!widgetBar.back()) closeWidgetEditor()
            iconMenu.isOpen -> iconMenu.hide()
            scratch.isOpen -> scratch.hide()
            placer.isOpen -> placer.close()
            lookEditor.isOpen -> lookEditor.hide()
            calendar.isOpen && !sheet.isOpen && !setup.isShowing -> { if (!calendar.back()) calendar.close() }
            sheet.isOpen -> sheet.hide()
            setup.isShowing && store.setupDone -> { if (!setup.back()) setup.hide() }
            tour.isOpen && arc.resting -> tour.hide()
            else -> arc.reset()
        }
    }

    override fun onStart() {
        super.onStart()
        if (arc.isOpening && arc.openHandedOver) arc.clearReveal()
        registerReceiver(timeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, Context.RECEIVER_NOT_EXPORTED)
        profileTurn()
        glanceImpl.start()
        chimeImpl.start()
        if (glucoseImpl.enabled) glucoseImpl.start()
        try { widgetHost.startListening() } catch (e: Exception) { }
        registerReceiver(stateReceiver, IntentFilter().apply {
            addAction(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        }, Context.RECEIVER_EXPORTED)
        try {
            val cm = getSystemService(android.hardware.camera2.CameraManager::class.java)
            if (cm != null) {
                if (torchId == null) torchId = cm.cameraIdList.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                cm.registerTorchCallback(torchCallback, mainHandler)
            }
        } catch (e: Exception) { }
        PieceData.dndChanged()
        PieceData.alarmChanged()
        arc.invalidate()
    }

    override fun onStop() {
        super.onStop()
        Updater.installPending(this)
        wasStopped = true
        coveredSinceLaunch = true
        // Away from home: if it's time for the next photo, it's swapped in out of sight.
        albumTurn(screenOff = false)
        if (::undoPill.isInitialized) undoPill.dismiss()
        arc.closeHomeMenu()
        arc.clearReveal()
        glanceImpl.stop()
        chimeImpl.stop()
        if (::scratch.isInitialized && scratch.isOpen) scratch.close()
        glucoseImpl.stop()
        try { unregisterReceiver(timeReceiver) } catch (e: Exception) { }
        try { unregisterReceiver(stateReceiver) } catch (e: Exception) { }
        try { widgetHost.stopListening() } catch (e: Exception) { }
        try { getSystemService(android.hardware.camera2.CameraManager::class.java)?.unregisterTorchCallback(torchCallback) } catch (e: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        arc.onReturned()
        isResumedNow = true
        if (wasStopped) {
            wasStopped = false
            settled = false
            returnedAt = android.os.SystemClock.uptimeMillis()
            // If home came back *with* its intent (delivered just before this), there's no late one to wait for.
            homeIntentSinceReturn = homeIntentWhileAway
            homeIntentWhileAway = false
            if (!sheet.isOpen && !setup.isShowing) arc.arrive()
        }
        night.update()
        if (developPending && store.developDay == java.time.LocalDate.now().toString() && !setup.isShowing) {
            mainHandler.postDelayed({ if (isResumedNow) playDevelop() }, 120L)
        }
        checkWallpaper()
        updateSubject(false)
        DailyVerse.refresh(store) { arc.invalidate() }
        PieceData.ensureCalendar(this, store) { arc.invalidate() }
        if (::portrait.isInitialized) {
            if (returnedAt != 0L && android.os.SystemClock.uptimeMillis() - returnedAt < 1500L) portraitNudgePending = true
            portrait.refresh()
        }
        applyStatusBar()
        glanceImpl.startMedia()
        glanceImpl.refreshWeather(false)
        if (setup.isShowing) setup.refreshAll()
        if (store.setupDone) {
            matchWallpaperOnce()
            Updater.check(this, force = false, auto = store.autoUpdate) { f -> offerUpdate(f) }
            // Vault has no internet of its own: Pane fetches its updates, and installs them while home is showing.
            VaultUpdates.installWaiting(this, store)
            VaultUpdates.check(this, store)
            sayUpdated()
        }
    }

    /** Once, right after an update: a quiet "Updated to build N", so a silent update is still noticed. */
    private fun sayUpdated() {
        val now = Updater.build(this)
        val before = store.seenBuild
        if (before == now) return
        store.seenBuild = now
        if (before == 0L || before > now || !::undoPill.isInitialized) return
        // Once the notes are in: "Updated to build N · WHAT'S NEW".
        Updater.loadNotes(store, now) { notes ->
            mainHandler.postDelayed({
                if (notes.isEmpty()) undoPill.show("Updated to build $now", Retro.RING[1], "OK", 4000L) {}
                else undoPill.show("Updated to build $now", Retro.RING[1], "What's new", 7000L) { showNotes(now, notes) }
            }, 700L)
        }
    }

    /** "What's new in build N": the changes, one per line. */
    override fun showNotes(build: Long, notes: List<String>) {
        ask.show("What's new in build $build", if (notes.isEmpty()) "No notes for this build." else "",
            listOf(Ask.Button("Nice", main = true))) { box -> for (n in notes) ask.add(box, bullet(n), 10) }
    }

    /** One change in what's new: a small mustard dot and its words. */
    private fun bullet(words: String): android.view.View {
        val t = android.text.SpannableString(words)
        val dd = resources.displayMetrics.density
        t.setSpan(android.text.style.BulletSpan((10 * dd).toInt(), Retro.RING[1], (2.5f * dd).toInt()), 0, t.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ask.words(t)
    }

    override fun whatsNew(report: (String) -> Unit) {
        val now = Updater.build(this)
        report("Loading what's new…")
        Updater.loadNotes(store, now) { notes ->
            report("")
            if (notes.isEmpty()) report("Couldn't load the notes for build $now. Check your connection and try again.")
            else showNotes(now, notes)
        }
    }

    /** Found in the background (not updating by itself): a one-tap pill on the home screen. */
    private fun offerUpdate(f: Updater.Found) {
        if (!::undoPill.isInitialized || setup.isShowing) return
        undoPill.show("Build ${f.build} is ready", Retro.RING[1], "Update", 9000L) {
            Updater.update(this, f) { m -> toast(m) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyStatusBar()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (DebugHooks.handle(this, intent)) return
        val now = android.os.SystemClock.uptimeMillis()
        if (!isResumedNow) homeIntentWhileAway = true
        // After you swipe home, Android sends its own "go home" a moment later, once its animation
        // finishes. That one isn't you pressing home, so it mustn't cancel or bury an app you just opened.
        val late = !homeIntentSinceReturn && now - returnedAt < SETTLE_MS
        homeIntentSinceReturn = true
        // An app is waiting for Android to finish settling: this "go home" is part of that settling.
        if (pendingOpen != null) return
        // Mid-opening, before the app has been handed over: this "go home" is Android settling
        // (it can flash the previous app first), not you. Let the opening finish.
        if (arc.isOpening && !arc.openHandedOver) return
        // Handed over, but the app never actually covered the home screen: Android buried it.
        // (If it did cover us, you went home on purpose, even if fast, so leave it.)
        val just = lastLaunched
        lastLaunched = null
        if (just != null && !coveredSinceLaunch && now - lastLaunchedAt < 800L) {
            repo.launch(just, null, null, noSystemAnimation = true)
            return
        }
        if (late && arc.isOpening) return
        // Home pressed (or swiped) while already home: close whatever is open.
        if (calendar.isOpen) calendar.close()
        if (widgetBar.isOpen) closeWidgetEditor()
        if (iconMenu.isOpen) iconMenu.hide()
        if (lookEditor.isOpen) lookEditor.hide()
        if (sheet.isOpen) sheet.hide()
        if (setup.isShowing && store.setupDone) setup.hide()
        arc.reset()
    }

    private var returnedAt = 0L
    /** Android has finished animating the home screen in (safe to hand it an app to open). */
    private var settled = true
    private var homeIntentSinceReturn = true

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        settled = true
        pendingOpen?.let {
            pendingOpen = null
            mainHandler.removeCallbacks(it)
            it.run()
        }
    }
    private var homeIntentWhileAway = false
    private var isResumedNow = false

    override fun onPause() {
        super.onPause()
        isResumedNow = false
        // An app was just handed over: once it's covering us, put the home screen back to its resting
        // look (no zoomed photo, no pane). Otherwise a quick swipe home could show that last opening
        // frame behind the shrinking app and then snap to the real home screen.
        if (arc.isOpening && arc.openHandedOver) {
            mainHandler.postDelayed({ if (!isResumedNow && arc.isOpening) arc.clearReveal() }, 300L)
        }
    }
    private var pendingOpen: Runnable? = null
    private var lastLaunched: AppEntry? = null
    private var lastLaunchedAt = 0L
    private var coveredSinceLaunch = false

    override fun onDestroy() {
        try { unregisterReceiver(screenReceiver) } catch (e: Exception) { }
        mainHandler.removeCallbacksAndMessages(null)
        getSystemService(LauncherApps::class.java)?.unregisterCallback(appsCallback)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_LOCATION -> {
                if (granted) glanceImpl.refreshWeather(true)
                setup.setStatus(if (granted) "Weather is on." else "Weather needs location to know where you are.")
            }
            REQ_CALENDAR -> { calendar.reload(); PieceData.ensureCalendar(this, store, force = true) { arc.invalidate() } }
            REQ_PLAN -> {
                calendar.reload()
                PieceData.ensureCalendar(this, store, force = true) { arc.invalidate() }
                plans.permissionAnswered()
            }
            REQ_STEPS -> {
                if (granted) PieceData.ensureSteps(this, force = true) { arc.invalidate() }
                else toast("Steps need Health Connect permission.")
                widgetBar.piecesChanged(force = true)
                arc.invalidate()
            }
            PickerSheet.REQ_CONTACTS -> {
                if (!granted) store.contactsDeclined = true
                sheet.refresh()
            }
        }
    }

    private fun applyStatusBar() {
        val c = window.insetsController ?: return
        if (store.hideStatusBar) {
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsets.Type.statusBars())
        } else {
            c.show(WindowInsets.Type.statusBars())
        }
    }

    private fun refreshApps(vararg packages: String?) {
        packages.forEach { if (it != null) pendingPackages.add(it) }
        mainHandler.removeCallbacks(reloadRunnable)
        mainHandler.postDelayed(reloadRunnable, 400L)
    }

    /** Ring colors: your picks first, then colors from the photo (if chosen), then the retro set. */
    private fun applyRingColors() {
        val photo = if (store.ringPalette == 1) photoColors else null
        val colors = IntArray(Store.MAX_RINGS) { i ->
            store.ringColor(i).takeIf { it != 0 } ?: photo?.getOrNull(i) ?: Retro.RETRO_RING[i]
        }
        Retro.applyRingColors(colors)
        if (::arc.isInitialized) arc.invalidate()
    }

    private fun onGlucose() {
        if (!::arc.isInitialized) return
        arc.invalidate()
        // Urgently low while you're on the home screen: one gentle double buzz per new reading.
        val g = glucoseImpl
        if (g.urgent && g.takenAt != urgentBuzzedFor && hasWindowFocus() && store.haptics != 0) {
            urgentBuzzedFor = g.takenAt
            try {
                getSystemService(android.os.Vibrator::class.java)?.vibrate(
                    android.os.VibrationEffect.createWaveform(longArrayOf(0, 70, 140, 70), intArrayOf(0, 120, 0, 120), -1),
                )
            } catch (e: Exception) { }
        }
    }

    private fun startSafely(i: Intent): Boolean = try {
        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        false
    }

    /** A few words on the pill (or, away from home, the phone's own note). */
    private fun toast(msg: String) {
        if (isResumedNow && ::undoPill.isInitialized) undoPill.say(msg) else Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /** A note for you: in Settings when it's open, otherwise the pill. */
    private fun status(msg: String) { if (setup.isShowing) setup.setStatus(msg) else toast(msg) }

    /** Going home briefly shows the system wallpaper; make it the launcher's own color (home screen only). */
    private fun matchWallpaperOnce() = syncWallpaper(force = false)

    private var wallpaperOk = false
    override val wallpaperIsBackdrop: Boolean get() = wallpaperOk

    private fun currentWallpaperSig(): String {
        val mode = store.backdrop
        val dm = resources.displayMetrics
        val lk = HomeBackdrop.look
        return "v3|$mode|${if (mode == 2 && backdrop != null) backdropSig else 0}|${dm.widthPixels}x${dm.heightPixels}|" +
            "${lk.dim}|${if (mode == 0) 0 else lk.grain}|${lk.vignette}|${lk.focus}"
    }

    private fun liveWallpaperActive(): Boolean = try {
        android.app.WallpaperManager.getInstance(this).wallpaperInfo?.component ==
            android.content.ComponentName(this, HomeWallpaperService::class.java)
    } catch (e: Exception) {
        false
    }

    /** Is the system wallpaper still the one we made from the current backdrop? */
    private fun checkWallpaper() {
        val live = liveWallpaperActive()
        if (live != HomeBackdrop.liveWallpaper) {
            HomeBackdrop.liveWallpaper = live
            if (::arc.isInitialized) arc.backdropGeometryChanged()
        }
        if (live) {
            // Our own live wallpaper draws the backdrop itself, always matching.
            if (!wallpaperOk) { wallpaperOk = true; if (::arc.isInitialized) arc.invalidate() }
            return
        }
        if (wallpaperBusy) return
        val id = try {
            android.app.WallpaperManager.getInstance(this).getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)
        } catch (e: Exception) {
            -1
        }
        val ok = store.wallpaperId > 0 && id == store.wallpaperId && store.wallpaperSig == currentWallpaperSig() &&
            (store.backdrop != 2 || backdrop != null)
        if (ok != wallpaperOk) {
            wallpaperOk = ok
            if (::arc.isInitialized) arc.invalidate()
        }
        // Changed somewhere else (or never made): make it match again.
        if (!ok && store.setupDone && (store.backdrop != 2 || backdrop != null) && store.wallpaperSig == currentWallpaperSig()) {
            store.wallpaperSig = ""
            syncWallpaper(force = false)
        }
    }

    /**
     * Keeps the system wallpaper identical to the home background (photo, veil, grain), redoing it
     * only when the backdrop actually changes.
     */
    private fun syncWallpaper(force: Boolean, report: ((Boolean) -> Unit)? = null) {
        if (!store.setupDone && !force) return
        // Screenshots on an emulator: its wallpaper is left alone (changing it restarts half the system and stops it);
        // Pane paints the backdrop itself, as it does while a wallpaper is on its way.
        if (HomeBackdrop.soft) { wallpaperOk = false; report?.invoke(false); return }
        val mode = store.backdrop
        val photo = if (mode == 2) backdrop else null
        if (mode == 2 && photo == null) return // photo still loading; this runs again once it's in
        if (liveWallpaperActive()) {
            // Never replace the live wallpaper with a picture; just have it redraw the new backdrop.
            HomeWallpaperService.redrawAll()
            report?.invoke(true)
            return
        }
        val sig = currentWallpaperSig()
        if (!force && store.wallpaperSig == sig) return
        // Saved first: a new wallpaper can restart the app (new system colors), and it mustn't loop.
        store.wallpaperSig = sig
        // Until the new wallpaper is in, paint the background ourselves.
        wallpaperOk = false
        if (::arc.isInitialized) arc.invalidate()
        wallpaperBusy = true
        Updater.matchWallpaper(this, photo, mode) { ok, id ->
            wallpaperBusy = false
            if (ok) {
                store.wallpaperId = id
                wallpaperOk = store.wallpaperSig == sig
            } else {
                store.wallpaperSig = ""
            }
            if (::arc.isInitialized) arc.invalidate()
            report?.invoke(ok)
        }
    }

    // ---------------------------------------------------------------- backdrop photo

    /**
     * Loads the backdrop photo with its color tone and blur applied. The graded copy is saved, so
     * it's only worked out again when the photo or those two settings change.
     */
    private fun loadBackdrop() {
        HomeBackdrop.look = HomeBackdrop.lookFrom(store)
        val gen = ++backdropGen
        val tone = store.bdTone
        val blur = store.bdBlur
        val sig = HomeBackdrop.processSig(store, backdropFile)
        val graded = tone != 0 || blur != 0
        val cached = graded && lookFile.exists() && store.lookSig == sig
        val from = if (cached) lookFile else backdropFile
        fun read(): Bitmap? = try { BitmapFactory.decodeFile(from.absolutePath) } catch (e: Throwable) { null }
        // Starting up, home waits for its photo; after that the next one is read in the background, and the one
        // showing stays until it's ready (so tapping through photos never holds a frame up).
        val now = if (backdrop == null && backdropFile.exists()) read() else null
        if (backdrop == null && now == null || !backdropFile.exists()) {
            backdrop = null
            backdropSig = ""
            HomeBackdrop.photo = null
            backdropBlur = null
            photoColors = null
            applyRingColors()
            if (::arc.isInitialized) arc.backdropGeometryChanged()
            return
        }
        val needGrade = graded && !cached
        if (now != null) {
            backdrop = now
            backdropSig = if (needGrade) "" else sig
            HomeBackdrop.photo = now
            backdropBlur = null
        }
        Thread {
            val first = now ?: read() ?: return@Thread
            val photo = if (needGrade) {
                val p = HomeBackdrop.process(first, tone, blur)
                synchronized(lookFile) {
                    if (HomeBackdrop.processSig(store, backdropFile) == sig) {
                        try {
                            lookFile.outputStream().use { p.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                            store.lookSig = sig
                        } catch (e: Exception) { }
                    }
                }
                p
            } else {
                first
            }
            val b = Blur.make(photo)
            val colors = try { PhotoPalette.extract(photo) } catch (e: Exception) { null }
            runOnUiThread {
                if (gen == backdropGen) {
                    backdrop = photo
                    backdropSig = sig
                    HomeBackdrop.photo = photo
                    backdropBlur = b
                    photoColors = colors
                    applyRingColors()
                    matchWallpaperOnce()
                    checkWallpaper()
                    if (::setup.isInitialized && setup.isShowing) { setup.refreshAll(); setup.backdropChanged() }
                    if (::lookEditor.isInitialized) lookEditor.backdropChanged()
                    if (::arc.isInitialized) { arc.backdropGeometryChanged(); updateSubject(false) }
                    if (::veil.isInitialized) veil.lift()
                }
            }
        }.start()
    }

    /** Dim, blur or color changed: it's this photo's own, or (All photos, or a photo that isn't in a set) everyone's. */
    private fun keepLook() {
        val now = store.lookNow
        val name = store.albumCurrent
        if (store.backdrop != 2 || !store.lookPerPhoto || name.isEmpty()) { if (store.backdrop == 2) store.lookBase = now; return }
        if (!now.contentEquals(store.photoLook(name) ?: store.lookBase)) store.setPhotoLook(name, now)
    }

    /** A wallpaper look setting changed (dim, grain, blur, color, vignette, position). */
    override fun lookChanged(regrade: Boolean) {
        keepLook()
        HomeBackdrop.look = HomeBackdrop.lookFrom(store)
        if (regrade) loadBackdrop()
        arc.backdropGeometryChanged()
        if (setup.isShowing) setup.backdropChanged()
        // The wallpaper follows through settingsChanged (it compares the look too).
    }

    /** Is the photo taller than the screen's shape (cropped top/bottom) rather than wider? Null without one. */
    override fun photoIsTall(): Boolean? {
        val p = backdrop ?: return null
        val (w, h) = HomeBackdrop.screenSize(this)
        if (w <= 0 || h <= 0) return null
        return p.height.toFloat() / p.width > h.toFloat() / w
    }

    // ---------------------------------------------------------------- calendar page, clock behind the subject

    override fun calendarDrag(dx: Float, start: Boolean, fromX: Float) {
        if (start) calendar.beginDrag(fromX)
        calendar.dragTo(dx)
    }

    override fun calendarRelease(vx: Float) = calendar.release(vx)

    override fun countdown(): Countdowns.Line? = Countdowns.homeLine(store, android.text.format.DateFormat.is24HourFormat(this))

    override fun openCountdown(day: java.time.LocalDate) = calendar.openTo(day)

    override fun clockBehindChanged() = updateSubject(true)

    override fun layoutShapes(i: Int): List<HomePieces.Shape> = arc.presetShapes(i)

    // A run of changes from the panel (a slider drag, a few taps of +) undoes as one.
    private var editBefore: String? = null
    private var editAt = 0L
    private var editShown: String? = null

    /** About to change the layout from the panel: remember how it was (once per run of changes). */
    private fun noteEdit() {
        val now = SystemClock.uptimeMillis()
        if (editBefore == null || now - editAt > 2500L) { editBefore = store.homeWidgetsJson; editShown = null }
        editAt = now
    }

    /** A change from the panel finished: offer to undo the whole run. */
    private fun offerEditUndo(label: String) {
        val b = editBefore ?: return
        editAt = SystemClock.uptimeMillis()
        if (store.homeWidgetsJson == b || editShown == b) return
        editShown = b
        undoPill.show(label, Retro.RING[1]) {
            editBefore = null
            editShown = null
            restoreWidgets(b)
        }
    }

    /** Your own layout from before you tried ready-made ones, so Undo goes back to it (not the one tried before). */
    private var presetUndoBase: String? = null
    private var presetAt = 0L

    override fun useLayout(i: Int) {
        val now = SystemClock.uptimeMillis()
        if (!setup.isShowing || now - presetAt < 600L) return
        presetAt = now
        val before = presetUndoBase ?: store.homeWidgetsJson
        if (!arc.applyPreset(i)) return
        presetUndoBase = before
        setup.hide()
        widgetBar.piecesChanged(force = true)
        undoPill.show("${HomePieces.PRESETS[i].first} layout", Retro.RING[1]) {
            presetUndoBase = null
            restoreWidgets(before)
        }
    }

    /** Puts a saved home layout back (undo): fresh piece state, and the panel told if it's open. */
    private fun restoreWidgets(json: String) {
        store.homeWidgetsJson = json
        arc.forgetPieces()
        if (widgetBar.isOpen) {
            arc.selectPiece(-1)
            widgetBar.piecesChanged(force = true)
        }
        arc.invalidate()
    }

    override fun openWidgetEditor() {
        setup.hide()
        arc.editingWidgets = true
        widgetLayer.passThrough = true
        widgetBar.show()
    }

    /** The pad's page on home, picked up and ready to be put where you want it. */
    private fun pinDrawing(lines: List<Triple<Int, Float, FloatArray>>, text: String): Boolean {
        val saved = if (lines.isEmpty()) null else Doodles.save(this, lines)
        if (saved == null && text.isEmpty()) return false
        openWidgetEditor()
        if (text.isNotEmpty()) arc.addPiece(HomeWidgets.TEXT)?.let { it.opt.put("text", text); arc.piecesStyled() }
        if (saved != null) arc.addDoodle(saved.first, saved.second, saved.third)
        return true
    }

    private fun closeWidgetEditor() {
        arc.editingWidgets = false
        widgetLayer.passThrough = false
        widgetBar.hide()
        undoPill.postDelayed({ undoPill.reposition() }, 260L)
        // Widgets you removed (and didn't undo) give their spot back to Android a little later.
        mainHandler.postDelayed({ cleanUpWidgets() }, 9000L)
    }

    /** Screenshots only. */
    internal fun debugCloseWidgets() = closeWidgetEditor()

    private fun cleanUpWidgets() {
        if (widgetBar.isOpen) return
        // An undo might still bring a widget back: try again once it's gone.
        if (undoPill.showing) { mainHandler.postDelayed({ cleanUpWidgets() }, 6000L); return }
        val used = arc.widgetIdsInUse() + Profiles.widgetIds(store)
        try {
            for (id in widgetHost.appWidgetIds) if (id !in used) widgetHost.deleteAppWidgetId(id)
        } catch (e: Exception) { }
    }

    override fun appWidgets(spots: List<WidgetLayer.Spot>) = widgetLayer.sync(spots)

    override fun homeAction(key: String) {
        when (key) {
            "next" -> nextPhoto()
            "sets" -> pickSet()
            "profiles" -> pickProfile()
            "look" -> openLookEditor()
            "widgets" -> openWidgetEditor()
            "photo" -> pickPhoto()
            "settings" -> openSettings()
            "toggled:night" -> night.update()
            "toggled:weather" -> {
                // Rain only falls when it's raining, so turning it on shows a little now to prove it's working.
                if (store.weatherGlass) {
                    when {
                        store.backdrop != 2 -> toast("Rain on the glass shows over a photo. Pick one in Settings › Wallpaper & look.")
                        !store.showWeather || !glanceImpl.hasLocation() -> {
                            arc.showRainBriefly()
                            toast("Rain follows your weather. Turn on Weather in Settings › Info.")
                        }
                        else -> arc.showRainBriefly()
                    }
                }
                arc.invalidate()
            }
            "toggled:lock" -> arc.invalidate()
        }
    }

    // ---------------------------------------------------------------- home pieces: buttons, steps, widgets, words

    override fun pieceAction(action: String) {
        when (action) {
            "torch" -> {
                val id = torchId ?: return toast("No flashlight on this phone.")
                try {
                    getSystemService(android.hardware.camera2.CameraManager::class.java)?.setTorchMode(id, !PieceData.torchOn)
                } catch (e: Exception) { toast("The flashlight is busy right now.") }
            }
            "dnd" -> {
                val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
                if (!nm.isNotificationPolicyAccessGranted) {
                    toast("Allow Pane here to switch Do Not Disturb from the home screen.")
                    try { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) } catch (e: Exception) { }
                    return
                }
                val on = PieceData.dndOn(this)
                nm.setInterruptionFilter(if (on) android.app.NotificationManager.INTERRUPTION_FILTER_ALL else android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                PieceData.dndChanged()
                arc.invalidate()
            }
            "wifi" -> try { startActivity(Intent(Settings.Panel.ACTION_WIFI)) } catch (e: Exception) { }
            "volume" -> try { startActivity(Intent(Settings.Panel.ACTION_VOLUME)) } catch (e: Exception) { }
            "steps" -> askForSteps()
        }
    }

    private fun askForSteps() {
        if (!PieceData.stepsSupported()) return toast("Steps need Android 14 or newer.")
        if (PieceData.hasSteps(this)) { PieceData.ensureSteps(this, force = true) { arc.invalidate() }; return }
        try {
            requestPermissions(arrayOf(PieceData.STEPS_PERMISSION), REQ_STEPS)
        } catch (e: Exception) {
            toast("Couldn't open Health Connect.")
        }
    }

    private fun editPieceText(p: HomeWidgets.Piece) {
        val field = ask.field("Anything you like", p.opt.optString("text", ""), android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, lines = 6)
        ask.show("Your words", buttons = listOf(Ask.Button("Cancel"), Ask.Button("Done", main = true) {
            p.opt.put("text", field.text.toString().trim())
            arc.piecesStyled()
            true
        })) { ask.add(it, field) }
        ask.type(field)
    }

    /** Every app's widgets, by app, to pick one for the home screen. */
    private fun pickAppWidget() {
        val pm = packageManager
        val all = try { widgetMgr.installedProviders } catch (e: Exception) { emptyList() }
        if (all.isEmpty()) return toast("No widgets found.")
        val rows = all.map { info ->
            val app = try { pm.getApplicationLabel(pm.getApplicationInfo(info.provider.packageName, 0)).toString() } catch (e: Exception) { info.provider.packageName }
            val name = try { info.loadLabel(pm) } catch (e: Exception) { "Widget" }
            Triple(app, name, info)
        }.sortedWith(compareBy({ it.first.lowercase() }, { it.second.lowercase() }))
        ask.pick("Add a widget", "", rows.map { if (it.second.equals(it.first, true)) it.first else it.second },
            rows.map { if (it.second.equals(it.first, true)) null else it.first }) { i ->
            val info = rows[i].third
            val id = widgetHost.allocateAppWidgetId()
            val ok = try { widgetMgr.bindAppWidgetIdIfAllowed(id, info.provider) } catch (e: Exception) { false }
            if (ok) {
                configureOrAddWidget(id, info)
            } else {
                pendingWidget = id to info
                try {
                    startActivityForResult(Intent(android.appwidget.AppWidgetManager.ACTION_APPWIDGET_BIND)
                        .putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                        .putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider), REQ_BIND_WIDGET)
                } catch (e: Exception) {
                    pendingWidget = null
                    widgetHost.deleteAppWidgetId(id)
                    toast("Couldn't add that widget.")
                }
            }
        }
    }

    private fun configureOrAddWidget(id: Int, info: android.appwidget.AppWidgetProviderInfo) {
        if (info.configure != null) {
            pendingWidget = id to info
            try {
                widgetHost.startAppWidgetConfigureActivityForResult(this, id, 0, REQ_CONFIG_WIDGET, null)
                return
            } catch (e: Exception) {
                pendingWidget = null
            }
        }
        addWidgetPiece(id, info)
    }

    private fun addWidgetPiece(id: Int, info: android.appwidget.AppWidgetProviderInfo) {
        val dd = resources.displayMetrics.density
        val screenDp = resources.displayMetrics.widthPixels / dd
        val w = (info.minWidth / dd).coerceIn(140f, screenDp - 56f)
        val h = (info.minHeight / dd).coerceIn(60f, 360f)
        val name = try { info.loadLabel(packageManager) } catch (e: Exception) { "Widget" }
        arc.addAppWidgetPiece(id, w, h, name)
    }

    override fun widgetSelected(id: Int) = widgetBar.select(id)

    override fun widgetDragging(on: Boolean) = widgetBar.dragging(on)

    override fun widgetsChanged() = widgetBar.piecesChanged()

    override fun widgetBox(r: android.graphics.RectF?) = widgetBar.boxChanged(r)

    override fun widgetRemoved(p: HomeWidgets.Piece, index: Int) {
        undoPill.show("Removed ${HomeWidgets.kind(p.type).name.lowercase()}", Retro.RING[1]) {
            arc.restorePiece(p, index)
        }
    }

    override fun widgetUndo(message: String, before: String) {
        undoPill.show(message, Retro.RING[1]) { restoreWidgets(before) }
    }

    override fun openBattery() {
        try {
            startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try { startActivity(Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS)) } catch (e2: Exception) { }
        }
    }

    /** Screenshots only. */
    internal fun debugCloseLook() { if (lookEditor.isOpen) lookEditor.hide() }

    override fun openLookEditor() {
        setup.hide()
        arc.previewLook = true
        lookEditor.show()
    }

    /** The home screen as it looks right now, in screen coordinates (the calendar's glass blurs it). */
    private fun drawHomeForGlass(c: android.graphics.Canvas) {
        val (w, h) = HomeBackdrop.screenSize(this)
        val ws = HomeBackdrop.wallpaperScale()
        c.save()
        c.scale(ws, ws, w / 2f, h / 2f)
        HomeBackdrop.drawOn(c, if (store.backdrop == 2) backdrop else null, store.backdrop, w, h)
        c.restore()
        val loc = IntArray(2)
        arc.getLocationOnScreen(loc)
        c.save()
        c.translate(loc[0].toFloat(), loc[1].toFloat())
        arc.drawSnapshot(c)
        c.restore()
    }

    /** Finds (once per photo) the subject the clock tucks behind, then redraws. */
    private fun updateSubject(fromSettings: Boolean) {
        val photo = backdrop
        if (!store.clockBehind || store.backdrop != 2 || photo == null || !backdropFile.exists()) {
            arc.invalidate()
            return
        }
        SubjectMask.ensure(this, store, backdropFile, photo, fromSettings) { r ->
            arc.invalidate()
            if (fromSettings && setup.isShowing) setup.setStatus(when (r) {
                SubjectMask.FOUND -> "Found the subject. The clock tucks behind it wherever they meet."
                SubjectMask.NONE -> "No clear subject in this photo, so the clock stays in front."
                else -> "Couldn't look for the subject yet (Android may still be getting it ready). It'll try again in a minute."
            })
        }
    }

    // ---------------------------------------------------------------- icon menu

    override fun iconMenu(app: AppEntry) = openIconMenu(app, fromList = false)

    /** Hold an app: pick its icon style, use a picture, and (from the app list) hide it or pick several. */
    private fun openIconMenu(app: AppEntry, fromList: Boolean) {
        val acts = ArrayList<Pair<String, () -> Unit>>()
        for (s in repo.shortcuts(app, 3)) acts.add((s.shortLabel ?: s.longLabel).toString() to {
            sheet.hide()
            if (!repo.openShortcut(s)) toast("Couldn't open that.")
        })
        acts.add("Use a picture instead…" to { pickIconPicture(app) })
        if (CustomIcons.has(this, app.key)) acts.add("Back to the app's own icon" to { resetIconPicture(app) })
        if (fromList) {
            acts.add("Hide from the app list" to {
                withUndo("Hid ${app.label}") { store.hidden = store.hidden + app.key }
                sheet.refresh()
            })
            acts.add("Select several…" to { sheet.startSelecting(app) })
        }
        if (app.isWeb) acts.add("Delete web app" to { deleteWebApp(app) })
        else if (!app.isShortcut) acts.add("App info" to { openAppInfo(app) })
        if (repo.removable(app)) acts.add("Uninstall" to { uninstall(app) })
        iconMenu.show(app, acts) { ov ->
            store.setIconOverride(app.key, ov)
            iconsChanged()
        }
    }

    private fun iconsChanged() {
        Glyph.overrides = store.iconOverrides()
        arc.invalidate()
        sheet.refreshIcons()
    }

    private fun pickIconPicture(app: AppEntry) {
        iconTarget = app.key
        try {
            startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), REQ_ICON)
        } catch (e: Exception) {
            iconTarget = null
            toast("Couldn't open the photo picker.")
        }
    }

    private fun useIconPicture(key: String, uri: Uri) {
        Thread {
            val clear = try {
                val src = ImageDecoder.createSource(contentResolver, uri)
                val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    val big = max(info.size.width, info.size.height)
                    if (big > 512) {
                        val s = 512f / big
                        decoder.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                CustomIcons.save(this, key, bmp)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (clear == null) {
                    toast("Couldn't use that picture.")
                    return@runOnUiThread
                }
                // A photo looks best as itself; a see-through logo works with any style.
                if (!clear) store.setIconOverride(key, 2)
                repo.reloadAsync(emptySet()) {
                    sheet.refresh()
                    arc.dataChanged()
                    iconsChanged()
                    iconMenu.refresh(repo.get(key))
                }
            }
        }.start()
    }

    private fun resetIconPicture(app: AppEntry) {
        CustomIcons.remove(this, app.key)
        if (store.iconOverride(app.key) == 2) store.setIconOverride(app.key, -1)
        repo.reloadAsync(emptySet()) {
            sheet.refresh()
            arc.dataChanged()
            iconsChanged()
        }
    }

    // ---------------------------------------------------------------- undo

    /** Makes a layout change and offers to put it back for a few seconds. */
    private fun withUndo(message: String, change: () -> Unit) {
        val snap = store.layoutSnapshot()
        change()
        offerUndo(message, snap)
    }

    private fun offerUndo(message: String, snap: Map<String, Any?>) {
        if (snap == store.layoutSnapshot()) return
        undoPill.show(message, Retro.RING[1]) {
            store.restoreLayout(snap)
            Glyph.overrides = store.iconOverrides()
            arc.invalidate()
            if (sheet.visibility == android.view.View.VISIBLE) sheet.refresh()
        }
    }

    override fun backdropBitmap(): Bitmap? = backdrop

    override fun backdropBlurred(): Bitmap? = backdropBlur

    // ---------------------------------------------------------------- photos that take turns

    /** Place each photo: the album's photos one by one, full screen, to size and move. */
    override fun placeAlbumPhotos() {
        if (albumFiles().isEmpty()) { status("Add some photos first."); return }
        placer.open(store.albumCurrent)
    }

    override fun photoSets(): List<Store.PhotoSet> = store.photoSets()

    /** Switches to another set: this one remembers the photo it was showing, the other shows the one it was. */
    override fun switchPhotoSet(id: String) {
        if (id == store.albumSet) return
        val sets = store.photoSets().map { if (it.id == store.albumSet) it.copy(current = store.albumCurrent) else it }
        val target = sets.firstOrNull { it.id == id } ?: return
        store.savePhotoSets(sets)
        store.albumSet = id
        store.albumCurrent = ""
        val files = albumFiles()
        if (files.isNotEmpty() && !setup.isShowing) veil.drop()
        if (files.isNotEmpty()) useAlbumPhoto(files.firstOrNull { it.name == target.current }?.name ?: files.first().name)
        if (setup.isShowing) setup.refreshAll()
    }

    /** A new, empty set, switched to, with the photo picker open to fill it. */
    override fun newPhotoSet() {
        val sets = store.photoSets()
        if (sets.size >= SETS_MAX) { status("That's $SETS_MAX sets, the most it keeps. Delete one to make another."); return }
        var n = sets.size + 1
        while (sets.any { it.name == "Set $n" }) n++
        val id = "s${System.currentTimeMillis()}"
        store.savePhotoSets(sets + Store.PhotoSet(id, "Set $n", ""))
        switchPhotoSet(id)
        addAlbumPhotos()
    }

    override fun renamePhotoSet(id: String, name: String) {
        store.savePhotoSets(store.photoSets().map { if (it.id == id) it.copy(name = name) else it })
    }

    /** Deletes a set (not the first); the pill's Undo brings it back, photos and all, until Pane next starts. */
    override fun deletePhotoSet(id: String) {
        if (id.isEmpty()) return
        val sets = store.photoSets()
        val at = sets.indexOfFirst { it.id == id }
        if (at < 0) return
        val gone = sets[at]
        if (store.albumSet == id) switchPhotoSet(sets[(at - 1).coerceAtLeast(0)].id)
        store.savePhotoSets(store.photoSets().filter { it.id != id })
        store.setsTrash = store.setsTrash + id
        if (setup.isShowing) setup.refreshAll()
        undoPill.show("Deleted ${gone.name.ifBlank { "the set" }}", Retro.RING[1]) {
            val now = store.photoSets().toMutableList()
            if (now.none { it.id == id }) now.add(at.coerceAtMost(now.size), gone)
            store.savePhotoSets(now)
            store.setsTrash = store.setsTrash - id
            switchPhotoSet(id)
            if (setup.isShowing) setup.refreshAll()
        }
    }

    /**
     * When Pane starts: sets you deleted (and didn't bring back) lose their photos now. Any other folder of
     * photos that isn't on the list (an old backup was restored over it) is put back on it, never thrown away.
     */
    private fun mendPhotoSets() {
        val trash = store.setsTrash
        val sets = store.photoSets()
        val known = sets.map { it.id }.toSet()
        val dirs = File(filesDir, "sets").listFiles().orEmpty().filter { it.isDirectory && !it.name.endsWith(".new") }
        val lost = dirs.filter { it.name !in known && it.name !in trash && !it.list().isNullOrEmpty() }
        if (lost.isNotEmpty()) store.savePhotoSets(sets + lost.sortedBy { it.name }.mapIndexed { i, f ->
            Store.PhotoSet(f.name, if (lost.size == 1) "Found photos" else "Found photos ${i + 1}", "")
        })
        val gone = dirs.filter { it.name in trash && it.name !in known }
        store.setsTrash = emptySet()
        if (gone.isNotEmpty()) Thread {
            for (f in gone) {
                f.list().orEmpty().forEach { store.setAlbumPlace(it, null); store.setPhotoLook(it, null) }
                f.deleteRecursively()
            }
        }.start()
    }

    override fun albumFiles(): List<File> =
        albumDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: emptyList()

    override fun addAlbumPhotos() {
        val room = ALBUM_MAX - albumFiles().size
        if (room <= 0) { status("That's 20, the most it holds. Take one out to add another."); return }
        val i = Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        if (room > 1) i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, min(room, MediaStore.getPickImagesMaxLimit()))
        try { startActivityForResult(i, REQ_ALBUM) } catch (e: Exception) { status("Couldn't open the photo picker.") }
    }

    override fun removeAlbumPhoto(name: String) {
        File(albumDir, name).delete()
        store.setAlbumPlace(name, null)
        store.setPhotoLook(name, null)
        if (store.albumCurrent == name) store.albumCurrent = ""
        if (setup.isShowing) setup.refreshAll()
    }

    /**
     * Shows album photo [name] as the backdrop (copied in, then everything follows as for any new photo). One
     * that was placed (Place each photo) goes in already cut to the screen, sized and moved as it was left.
     */
    override fun useAlbumPhoto(name: String) {
        val src = File(albumDir, name)
        if (!src.exists()) return
        val place = store.albumPlace(name)
        val (sw, sh) = HomeBackdrop.screenSize(this)
        Thread {
            val ok = try {
                if (place != null && sw > 0 && sh > 0) {
                    val raw = BitmapFactory.decodeFile(src.absolutePath) ?: throw IllegalStateException()
                    val cut = Place.render(raw, sw, sh, place)
                    backdropFile.outputStream().use { cut.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                } else Photos.toBackdrop(src, backdropFile, sw, sh)
                true
            } catch (e: Throwable) { false }
            runOnUiThread {
                if (!ok) return@runOnUiThread
                store.albumCurrent = name
                store.albumAt = System.currentTimeMillis()
                if (store.lookPerPhoto) (store.photoLook(name) ?: store.lookBase)?.let { if (!it.contentEquals(store.lookNow)) store.lookNow = it }
                store.backdrop = 2
                loadBackdrop()
                if (setup.isShowing) setup.refreshAll()
                arc.invalidate()
            }
        }.start()
    }

    /** Time for the next photo? (Called when the screen goes off and when Pane goes to the background.) */
    private fun albumTurn(screenOff: Boolean) {
        if (store.backdrop != 2) return
        val every = store.albumEvery
        if (every == 0) return
        val files = albumFiles()
        if (files.size < 2) return
        val now = System.currentTimeMillis()
        val at = store.albumAt
        val due = when (every) {
            1 -> screenOff
            2 -> now - at >= 3600_000L
            3 -> now - at >= 3L * 3600_000L
            4 -> at == 0L || java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate() != java.time.LocalDate.now()
            5 -> now - at >= 7L * 86400_000L
            else -> false
        }
        if (!due) return
        useAlbumPhoto(nextPhotoName(files))
    }

    /** The one after the photo showing (or any other, on Shuffle). */
    private fun nextPhotoName(files: List<File>): String {
        val cur = files.indexOfFirst { it.name == store.albumCurrent }
        val next = if (store.albumShuffle) {
            var k: Int
            do { k = kotlin.random.Random.nextInt(files.size) } while (k == cur)
            k
        } else (cur + 1) % files.size
        return files[next].name
    }

    /** The hold menu's Next photo: this one melts into it. */
    private fun nextPhoto() {
        val files = albumFiles()
        if (files.size < 2) return
        veil.drop()
        useAlbumPhoto(nextPhotoName(files))
    }

    override fun menuExtras(): Set<String> {
        val out = HashSet<String>()
        if (store.backdrop == 2 && albumFiles().size > 1) out.add("next")
        if (store.photoSets().size > 1) out.add("sets")
        if (Profiles.list(store).size > 1) out.add("profiles")
        return out
    }

    private fun pickSet() {
        val sets = store.photoSets()
        ask.pick("Photo sets", "", sets.map { it.name.ifBlank { "Untitled" } }, sets.map { set ->
            val n = File(filesDir, if (set.id.isEmpty()) "album" else "sets/${set.id}").list()?.count { it.endsWith(".jpg") } ?: 0
            if (n == 1) "1 photo" else "$n photos"
        }, sets.indexOfFirst { it.id == store.albumSet }) { switchPhotoSet(sets[it].id) }
    }

    private fun pickProfile() {
        val all = Profiles.list(store)
        ask.pick("Profiles", "", all.map { it.name.ifBlank { "Untitled" } }, all.map { p ->
            Profiles.TIMES.indexOf(p.from).takeIf { it > 0 }?.let { "Comes in at ${Profiles.TIME_NAMES[it]}" }
        }, all.indexOfFirst { it.id == store.profile }) { switchProfile(all[it].id) }
    }

    // ---------------------------------------------------------------- profiles

    override fun profiles(): List<Profiles.Profile> = Profiles.list(store)

    override fun switchProfile(id: String) = switchProfile(id, quiet = setup.isShowing)

    /** Leaves this profile as it is now and brings [id] back as it was left. [quiet]: no word about it (the time of day did it). */
    private fun switchProfile(id: String, quiet: Boolean) {
        val before = store.profile
        val to = Profiles.list(store).firstOrNull { it.id == id } ?: return
        if (id == before) return
        if (!setup.isShowing) veil.drop()
        rememberSetPhoto()
        Profiles.keep(this, store, backdropFile)
        val back = Profiles.put(this, store, id)
        store.profile = id
        store.profileAt = System.currentTimeMillis()
        if (back != null) showProfile(back) else veil.lift()
        if (!quiet) undoPill.show(to.name.ifBlank { "Untitled" }, Retro.RING[1]) { switchProfile(before, quiet = true) }
        if (setup.isShowing) setup.refreshAll()
    }

    /** The set in use writes down which photo it's on. */
    private fun rememberSetPhoto() =
        store.savePhotoSets(store.photoSets().map { if (it.id == store.albumSet) it.copy(current = store.albumCurrent) else it })

    /** A profile's settings are back in place: home catches up with all of it. */
    private fun showProfile(back: Profiles.Back) {
        store.albumSet = back.set ?: ""
        store.albumCurrent = back.current.takeIf { it.isNotEmpty() && File(albumDir, it).exists() } ?: ""
        HomeBackdrop.look = HomeBackdrop.lookFrom(store)
        val files = albumFiles()
        when {
            store.backdrop != 2 -> { loadBackdrop(); arc.post { veil.lift() } }
            store.albumCurrent.isNotEmpty() -> useAlbumPhoto(store.albumCurrent)
            back.photo != null -> Thread {
                try { back.photo.copyTo(backdropFile, overwrite = true) } catch (e: Exception) { }
                runOnUiThread { loadBackdrop() }
            }.start()
            files.isNotEmpty() -> useAlbumPhoto(files.first().name)
            else -> { loadBackdrop(); arc.post { veil.lift() } }
        }
        applyRingColors()
        arc.forgetPieces()
        settingsChanged()
        arc.dataChanged()
        if (sheet.isOpen) sheet.refresh()
        if (back.fontChanged) {
            // The app's own letters are set when it's built, so it's built again.
            Fonts.init(this, store.appFont)
            reopenSettings = setup.isShowing
            recreate()
        }
    }

    /** A profile's time came while you were away from it: it's in place before you see home. */
    private fun profileTurn() {
        val (id, at) = Profiles.due(store) ?: return
        if (id == store.profile || at <= store.profileAt) return
        if (setup.isShowing || widgetBar.isOpen || lookEditor.isOpen || placer.isOpen || ask.isOpen || sheet.isOpen || iconMenu.isOpen ||
            scratch.isOpen || calendar.isOpen || tour.isOpen || !arc.resting) return
        switchProfile(id, quiet = true)
    }

    override fun newProfile() {
        val all = Profiles.list(store)
        if (all.size >= Profiles.MAX) { status("That's ${Profiles.MAX} profiles, the most it keeps. Delete one to make another."); return }
        Profiles.keep(this, store, backdropFile)
        var n = all.size + 1
        while (all.any { it.name == "Profile $n" }) n++
        val id = "p${System.currentTimeMillis()}"
        Profiles.save(store, all + Profiles.Profile(id, "Profile $n", -1))
        store.profile = id
        store.profileAt = System.currentTimeMillis()
        if (setup.isShowing) setup.refreshAll()
        status("A copy of this home. Whatever you change now belongs to it.")
    }

    override fun renameProfile(id: String, name: String) = Profiles.edit(store, id) { Profiles.Profile(it.id, name, it.from) }

    override fun timeProfile(id: String, from: Int) {
        Profiles.edit(store, id) { Profiles.Profile(it.id, it.name, from) }
        // Nothing jumps right away: the next time that comes round counts.
        store.profileAt = System.currentTimeMillis()
    }

    override fun deleteProfile(id: String) {
        if (id.isEmpty()) return
        val all = Profiles.list(store)
        val at = all.indexOfFirst { it.id == id }
        if (at < 0) return
        val gone = all[at]
        val wasOn = store.profile == id
        if (wasOn) switchProfile("", quiet = true)
        Profiles.save(store, Profiles.list(store).filter { it.id != id })
        if (setup.isShowing) setup.refreshAll()
        undoPill.show("Deleted ${gone.name.ifBlank { "the profile" }}", Retro.RING[1]) {
            val now = Profiles.list(store).toMutableList()
            if (now.none { it.id == id }) now.add(at.coerceAtMost(now.size), gone)
            Profiles.save(store, now)
            if (wasOn) switchProfile(id, quiet = true)
            if (setup.isShowing) setup.refreshAll()
        }
    }

    // ---------------------------------------------------------------- dots, app shortcuts

    override fun dotsChanged() {
        repo.markBadges()
        arc.invalidate()
        if (sheet.isOpen) sheet.refreshIcons()
    }

    override fun appShortcuts(app: AppEntry): List<ArcView.AppShortcut> {
        val la = getSystemService(LauncherApps::class.java)
        return repo.shortcuts(app, 4).map { s ->
            val icon = try { la?.getShortcutIconDrawable(s, resources.displayMetrics.densityDpi)?.mutate() } catch (e: Exception) { null }
            ArcView.AppShortcut((s.shortLabel ?: s.longLabel).toString(), icon) { if (!repo.openShortcut(s)) toast("Couldn't open that.") }
        }
    }

    override fun removable(app: AppEntry): Boolean = repo.removable(app)

    /** Android asks the one question itself, then the app list catches up. */
    override fun uninstall(app: AppEntry) {
        val i = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.component.packageName, null)).putExtra(Intent.EXTRA_USER, app.user)
        if (!startSafely(i)) toast("Couldn't uninstall ${app.label}.")
    }

    /** Opens the picked photos into the album (downsized like the backdrop), then shows one if there's no photo yet. */
    private fun addToAlbum(uris: List<Uri>) {
        val dir = albumDir // the set in use now, even if you switch while they're still being read
        val (sw, sh) = HomeBackdrop.screenSize(this)
        if (uris.size > 3) status("Adding ${uris.size} photos…")
        Thread {
            val added = ArrayList<String>()
            val base = System.currentTimeMillis()
            uris.take(ALBUM_MAX - albumFiles().size).forEachIndexed { k, u ->
                val name = "${base + k}.jpg"
                if (Photos.save(contentResolver, u, File(dir, name), sw, sh, Photos.ROOM)) added.add(name)
            }
            runOnUiThread {
                if (added.isEmpty()) { status("Couldn't use those photos."); return@runOnUiThread }
                status(if (added.size == 1) "Added a photo." else "Added ${added.size} photos.")
                if (store.backdrop != 2 || store.albumCurrent.isEmpty()) useAlbumPhoto(added.first())
                if (setup.isShowing) setup.refreshAll()
            }
        }.start()
    }

    // ---------------------------------------------------------------- develop

    /** Unlocked: the first time this morning (from 4 am), home develops like a Polaroid. */
    private fun unlocked() {
        if (!store.developMorning) return
        if (java.time.LocalTime.now().hour < 4) return
        val today = java.time.LocalDate.now().toString()
        if (store.developDay == today) return
        store.developDay = today
        developPending = true
        if (isResumedNow && !setup.isShowing) playDevelop()
    }

    private fun playDevelop() {
        if (!developPending) return
        developPending = false
        arc.develop()
    }

    override fun previewDevelop() {
        setup.hide()
        mainHandler.postDelayed({ arc.develop() }, 420L)
    }

    override fun pickPhoto() {
        try {
            startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), REQ_PHOTO)
        } catch (e: Exception) {
            status("Couldn't open the photo picker.")
        }
    }

    @Deprecated("Activity result API is fine for a single photo pick")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_EXPORT -> { data?.data?.let { writeBackup(it) }; return }
            REQ_IMPORT -> { data?.data?.let { readBackup(it) }; return }
            REQ_ICON -> { val key = iconTarget; iconTarget = null; val u = data?.data; if (key != null && u != null) useIconPicture(key, u); return }
            REQ_BIND_WIDGET -> {
                val pw = pendingWidget
                pendingWidget = null
                if (pw != null) { if (resultCode == RESULT_OK) configureOrAddWidget(pw.first, pw.second) else widgetHost.deleteAppWidgetId(pw.first) }
                return
            }
            REQ_CONFIG_WIDGET -> {
                val pw = pendingWidget
                pendingWidget = null
                if (pw != null) { if (resultCode == RESULT_OK) addWidgetPiece(pw.first, pw.second) else widgetHost.deleteAppWidgetId(pw.first) }
                return
            }
        }
        if (requestCode == REQ_ALBUM) {
            val uris = ArrayList<Uri>()
            val clip = data?.clipData
            if (clip != null) for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { uris.add(it) }
            else data?.data?.let { uris.add(it) }
            if (uris.isNotEmpty()) addToAlbum(uris)
            return
        }
        if (requestCode != REQ_PHOTO) return
        val uri: Uri = data?.data ?: return
        Thread {
            val (sw, sh) = HomeBackdrop.screenSize(this)
            val ok = Photos.save(contentResolver, uri, backdropFile, sw, sh, 1.6f)
            runOnUiThread {
                if (ok) {
                    // A photo on its own, not one of the set's: it takes the shared look.
                    store.albumCurrent = ""
                    store.lookBase?.let { if (store.lookPerPhoto) store.lookNow = it }
                    store.backdrop = 2
                    loadBackdrop()
                    status("Backdrop photo set.")
                } else {
                    status("Couldn't use that photo.")
                }
                arc.invalidate()
            }
        }.start()
    }

    // ---------------------------------------------------------------- ArcView.Host

    override fun slotApp(ring: Int, slot: Int): AppEntry? = repo.get(store.slot(ring, slot))

    override fun quickApp(index: Int): AppEntry? = repo.get(store.quick(index))

    override fun slotFolder(ring: Int, slot: Int): ArcView.FolderInfo? {
        val id = store.folderId(ring, slot) ?: return null
        return ArcView.FolderInfo(id, store.folderName(id), store.folderApps(id).mapNotNull { repo.get(it) })
    }

    override fun editFolder(ring: Int, slot: Int) {
        val id = store.folderId(ring, slot) ?: return
        sheet.showFolder(
            name = store.folderName(id),
            keys = store.folderApps(id).filter { repo.get(it) != null },
            color = Retro.RING[ring],
            onSave = { name, keys ->
                store.setFolderName(id, name)
                store.setFolderApps(id, keys)
                arc.invalidate()
            },
            onRemove = { withUndo("Folder removed") { store.setSlot(ring, slot, null) }; arc.invalidate() },
        )
    }

    override fun openApp(app: AppEntry, bounds: Rect) = open(app, bounds, weather = false)

    /** [weather]: Chime as the weather app opens straight to its weather, which asks again as it opens. */
    private fun open(app: AppEntry, bounds: Rect, weather: Boolean) {
        val now = android.os.SystemClock.uptimeMillis()
        // Just came home and Android is still finishing its home animation: wait until it says it's
        // done (or a short deadline). Opening an app before then can get undone by Android.
        val wait = if (settled) 0L else returnedAt + SETTLE_MS - now
        if (wait > 0L) {
            pendingOpen?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                pendingOpen = null
                settled = true
                open(app, bounds, weather)
            }
            pendingOpen = r
            mainHandler.postDelayed(r, wait)
            return
        }
        lastLaunched = app
        lastLaunchedAt = now
        coveredSinceLaunch = false
        store.pushRecent(app.key)
        store.bumpLaunch(app.key)
        // Android replaces any opening animation a non-system launcher asks for with its own sideways
        // slide. So every style except "Zoom from icon" does its whole animation here first (color,
        // fade to dark, or the glass pane filling the screen) and then asks Android to show the app
        // with no animation of its own: one clean cut from our full-screen cover to the app.
        if (weather && !app.isWeb && !app.isShortcut && app.component.packageName == ChimeLink.PKG &&
            chimeImpl.openWeather(noAnimation = store.openAnim != 3)) return
        if (store.openAnim == 3) {
            val opts = if (bounds.isEmpty) null
                else ActivityOptions.makeScaleUpAnimation(arc, bounds.left, bounds.top, bounds.width(), bounds.height()).toBundle()
            repo.launch(app, bounds, opts)
        } else {
            repo.launch(app, bounds, null, noSystemAnimation = true)
        }
    }

    override fun pickForSlot(ring: Int, slot: Int, editing: Boolean) {
        sheet.show(
            mode = if (editing) PickerSheet.Mode.EDIT else PickerSheet.Mode.PICK,
            kickerText = "${store.name(ring).uppercase()} · SLOT ${slot + 1}",
            color = Retro.RING[ring],
            titleText = if (editing) "Swap or clear" else "What goes here?",
            onChoose = { app ->
                if (store.slot(ring, slot) != null) withUndo("Swapped in ${app.label}") { store.setSlot(ring, slot, app.key) }
                else store.setSlot(ring, slot, app.key)
                arc.invalidate()
            },
            onClear = { withUndo(if (store.folderId(ring, slot) != null) "Folder removed" else "Removed") { store.setSlot(ring, slot, null) }; arc.invalidate() },
            currentKey = if (editing) store.slot(ring, slot) else null,
            onIconChanged = { Glyph.overrides = store.iconOverrides(); arc.invalidate() },
            onMakeFolder = {
                store.newFolder(ring, slot)
                arc.invalidate()
                editFolder(ring, slot)
            },
        )
    }

    override fun pickForQuick(index: Int, editing: Boolean) {
        sheet.show(
            mode = if (editing) PickerSheet.Mode.EDIT else PickerSheet.Mode.PICK,
            kickerText = "QUICK SET ${index / 5 + 1} · APP ${index % 5 + 1}",
            color = Retro.INK,
            titleText = if (editing) "Swap or clear" else "One tap opens…",
            onChoose = { app ->
                if (store.quick(index) != null) withUndo("Swapped in ${app.label}") { store.setQuick(index, app.key) }
                else store.setQuick(index, app.key)
                arc.invalidate()
            },
            onClear = { withUndo("Removed") { store.setQuick(index, null) }; arc.invalidate() },
            currentKey = if (editing) store.quick(index) else null,
            onIconChanged = { Glyph.overrides = store.iconOverrides(); arc.invalidate() },
        )
    }

    override fun openSearch() {
        sheet.show(
            mode = PickerSheet.Mode.SEARCH,
            kickerText = "SEARCH",
            color = Retro.RING[1],
            titleText = "Find anything",
            onChoose = { app -> openApp(app, Rect()) },
        )
    }

    override fun openSettings() {
        if (!setup.isShowing) setup.show(first = false)
        undoPill.post { undoPill.reposition() }
    }

    override fun expandShade() {
        if (!SystemUi.expandNotifications(this)) {
            toast("To pull down notifications, turn on Pane in Settings → Accessibility.")
        }
    }

    override fun lockScreen() {
        if (!LockService.lock()) {
            toast("Double-tap to lock needs Pane turned on in Settings → Accessibility.")
        }
    }

    override fun openClock() {
        if (!startSafely(Intent(AlarmClock.ACTION_SHOW_ALARMS))) toast("No clock app found.")
    }

    override fun openCalendar() {
        val uri = CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
        ContentUris.appendId(uri, System.currentTimeMillis())
        if (!startSafely(Intent(Intent.ACTION_VIEW).setData(uri.build()))) toast("No calendar app found.")
    }

    override fun openWeather() {
        val app = repo.get(store.weatherApp)
        if (app != null) open(app, Rect(), weather = true) else pickWeatherApp()
    }

    override fun portraitToday(): DailyPortrait.Today? = if (::portrait.isInitialized) portrait.today else null

    override fun openPortrait() {
        if (!portrait.openCamera(this)) toast("Install Daily Portrait to take today's pic from here.")
    }

    /**
     * Coming home after the time you chose without today's pic: a small note slides up once ("No
     * portrait yet today · TAKE IT"), at most every few hours, never over Settings or arranging.
     */
    private fun maybePortraitNudge() {
        if (!isResumedNow || setup.isShowing || widgetBar.isOpen || sheet.isOpen || undoPill.showing) return
        val t = portrait.today ?: return
        if (t.done) return
        val piece = HomeWidgets.load(store)?.firstOrNull { it.type == HomeWidgets.PORTRAIT } ?: return
        val hour = piece.opt.optInt("nudge", 0)
        if (hour <= 0 || java.time.LocalTime.now().hour < hour) return
        val now = System.currentTimeMillis()
        if (lastPortraitNudge != 0L && now - lastPortraitNudge < 3L * 3600_000L) return
        lastPortraitNudge = now
        undoPill.show("No portrait yet today", Retro.RING[1], "Take it", 9000L) { openPortrait() }
    }

    override fun openGlucoseApp() {
        val dex = repo.apps.filter { it.component.packageName.startsWith("com.dexcom") }
        val app = dex.firstOrNull { it.component.packageName.contains("follow") } ?: dex.firstOrNull()
        if (app != null) openApp(app, Rect()) else toast("Install Dexcom Follow to open it from here.")
    }

    override fun glucoseOn(): Boolean = glucoseImpl.enabled

    override fun glucoseState(): String = when {
        !glucoseImpl.enabled -> "Off"
        glucoseImpl.retryAt > System.currentTimeMillis() -> "Waiting to retry"
        glucoseImpl.lastError != null -> "Needs attention"
        glucoseImpl.value == null -> "Connecting"
        else -> "On"
    }

    override fun setupGlucose(report: (String) -> Unit) {
        if (glucoseImpl.enabled) {
            val retry = glucoseImpl.retryAt
            val paused = retry > System.currentTimeMillis()
            val at = java.time.Instant.ofEpochMilli(retry).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
                .format(java.time.format.DateTimeFormatter.ofPattern("h:mm a"))
            val note = if (paused) "\n\nDexcom turned the login down. It says \"wrong password\" during a short lockout too, " +
                "so Pane leaves it alone and tries again by itself at $at (then further apart, until Dexcom lets it in). " +
                "Try now does it straight away; if the password changed, sign out and connect with the new one." else ""
            if (!glucoseImpl.signedIn) {
                ask.show("Glucose from Bug Tile", "Bug Tile asks Dexcom, and Pane shows what it gets, so only one app signs in." +
                    (glucoseImpl.lastError?.let { "\n\nLast problem: $it" } ?: ""), listOf(
                    Ask.Button("Turn off") { glucoseImpl.stop(); glucoseImpl.signOut(); report("Glucose is off."); true },
                    Ask.Button("Refresh", main = true) { glucoseImpl.refresh { m -> report(m); toast(m) }; true },
                ))
                return
            }
            val bug = if (glucoseImpl.viaBug) "\n\nReadings are coming from Bug Tile, so only one app signs in to Dexcom. Pane asks Dexcom itself only if Bug Tile stops." else ""
            ask.show("Dexcom glucose", "Signed in as ${store.dexcomUser}." + bug + (glucoseImpl.lastError?.let { "\n\nLast problem: $it" } ?: "") + note, listOf(
                Ask.Button("Sign out") {
                    glucoseImpl.stop()
                    glucoseImpl.signOut()
                    report("Glucose is off and the login was removed.")
                    true
                },
                Ask.Button(if (paused) "Try now" else "Refresh", main = true) {
                    if (paused) glucoseImpl.tryAgain { m -> report(m); toast(m); glucoseImpl.start() }
                    else glucoseImpl.refresh { m -> report(m); toast(m) }
                    true
                },
            ))
            return
        }
        val user = ask.field("Her Dexcom username, email or phone", type = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val pass = ask.field("Her Dexcom password", type = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        ask.show("Show glucose on home", "Uses Dexcom Share with the account of the person wearing the sensor (Share must be on in the Dexcom app). " +
            "The password is encrypted on this phone. Unofficial and for glancing only; use the Dexcom app or meter for decisions.",
            listOf(if (!BugTile.there(this)) Ask.Button("Cancel") else Ask.Button("Use Bug Tile") {
                store.glucoseFromBug = true
                glucoseImpl.refresh { msg -> report(msg); toast(msg); glucoseImpl.start() }
                true
            }, Ask.Button("Connect", main = true) {
                val u = user.text.toString().trim()
                val pw = pass.text.toString()
                if (u.isEmpty() || pw.isEmpty()) { toast("Enter both the username and password."); return@Button false }
                store.dexcomUser = u
                store.dexcomPass = try { Secret.encrypt(pw) } catch (e: Exception) { null }
                if (store.dexcomPass == null) { toast("Couldn't store the password securely on this phone."); return@Button false }
                store.glucoseFromBug = false
                glucoseImpl.credentialsChanged()
                report("Connecting to Dexcom…")
                glucoseImpl.refresh { msg ->
                    report(msg)
                    toast(msg)
                    glucoseImpl.start()
                }
                true
            })) { box -> ask.add(box, user); ask.add(box, pass, 8) }
        ask.type(user)
    }

    override fun openPlayer() {
        glanceImpl.openPlayer()
    }

    override fun appBackground(app: AppEntry): Int {
        if (!app.bgTried) repo.backgroundAsync(app) { arc.invalidate() }
        if (app.bgColor != 0) return app.bgColor
        // Not known (yet): most apps start on near-black in dark mode and near-white in light mode.
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) android.graphics.Color.rgb(14, 14, 14) else android.graphics.Color.rgb(248, 248, 248)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Dark mode switched: apps start on different colors now.
        repo.forgetBackgrounds()
        repo.prewarm(store.placedKeys())
    }

    override fun notice(text: String) = toast(text)

    override fun openCamera() {
        if (!startSafely(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) toast("No camera app found.")
    }

    override fun refreshWeatherIfOld() {
        if (glanceImpl.weatherAge > 20L * 60 * 1000 || glanceImpl.hours.isEmpty() || glanceImpl.days.isEmpty()) glanceImpl.refreshWeather(true)
    }

    override fun openVerse() {
        val usfm = store.verseUsfm
        val url = if (usfm != null) DailyVerse.link(usfm, store.verseMode)
            else "https://www.bible.com/search/bible?q=" + Uri.encode((store.verseRef ?: "").substringBefore(" ·"))
        if (!startSafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)))) toast("No browser or Bible app found.")
    }

    // ---------------------------------------------------------------- web apps

    /** Looks the site up (its app name and icon), then asks what to call it and adds it. */
    private fun addWebApp(rawUrl: String) {
        val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
        val host = Uri.parse(url).host ?: url
        toast("Getting $host ready…")
        Thread {
            val info = try { WebMeta.fetch(url) } catch (e: Exception) { WebMeta.Info(null, null, null) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val dd = resources.displayMetrics.density
                val nameField = ask.field("Its name", info.name ?: host.removePrefix("www.").substringBefore('.').replaceFirstChar { it.uppercase() })
                ask.show("Add as a web app", "Opens $host full screen in its own window, like an app.",
                    listOf(Ask.Button("Cancel"), Ask.Button("Add", main = true) {
                        val name = nameField.text.toString().trim().ifEmpty { host }
                        val app = WebApps.add(store, name, url)
                        info.icon?.let { WebApps.saveIcon(this, app.id, it) }
                        repo.reloadAsync(emptySet()) {
                            sheet.refresh()
                            arc.dataChanged()
                        }
                        toast("Added \u201C$name\u201D. Swipe up to find it, or put it in a slot.")
                        true
                    })) { box ->
                    if (info.icon != null) box.addView(android.widget.ImageView(this).apply { setImageBitmap(info.icon) },
                        android.widget.LinearLayout.LayoutParams((56 * dd).toInt(), (56 * dd).toInt()).apply { topMargin = (14 * dd).toInt() })
                    ask.add(box, nameField)
                }
            }
        }.start()
    }

    override fun deleteWebApp(app: AppEntry) {
        if (!app.isWeb) return
        // No asking first: it goes, and the pill brings it (and its picture) back.
        val before = store.webAppsJson
        val icon = WebApps.loadIcon(this, app.webId)
        fun reload() = repo.reloadAsync(emptySet()) {
            sheet.refresh()
            arc.dataChanged()
        }
        WebApps.remove(this, store, app.webId)
        reload()
        undoPill.show("Deleted ${app.label}", Retro.RING[1]) {
            store.webAppsJson = before
            if (icon != null) WebApps.saveIcon(this, app.webId, icon)
            reload()
        }
    }

    override fun lastApp(): AppEntry? {
        // With usage access we know the app you were really in, even if you got there another way.
        val ops = getSystemService(AppOpsManager::class.java)
        val allowed = ops?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED
        val usm = getSystemService(UsageStatsManager::class.java)
        if (allowed && usm != null) {
            try {
                val byPkg = repo.apps.filter { !it.isShortcut && !it.isWeb }.associateBy { it.component.packageName }
                val end = System.currentTimeMillis()
                val events = usm.queryEvents(end - 6L * 3600 * 1000, end)
                val e = UsageEvents.Event()
                var last: AppEntry? = null
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    if (e.eventType != UsageEvents.Event.ACTIVITY_RESUMED || e.packageName == packageName) continue
                    byPkg[e.packageName]?.let { last = it }
                }
                if (last != null) return last
            } catch (e: Exception) { }
        }
        return store.recents().asSequence().mapNotNull { repo.get(it) }.firstOrNull()
    }

    override fun openAppInfo(app: AppEntry) {
        startSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + (app.shortcutPkg ?: app.component.packageName))))
    }

    override fun clearQuick(index: Int) {
        withUndo("Removed") { store.setQuick(index, null) }
        arc.invalidate()
    }

    override fun clearSlot(ring: Int, slot: Int) {
        withUndo(if (store.folderId(ring, slot) != null) "Folder removed" else "Removed") { store.setSlot(ring, slot, null) }
        arc.invalidate()
    }

    override fun iconStyleLabel(app: AppEntry): String {
        val ov = store.iconOverride(app.key)
        return if (ov < 0) "Auto" else Glyph.styleNames[ov.coerceIn(0, 3)]
    }

    override fun cycleIconStyle(app: AppEntry): String {
        val next = store.iconOverride(app.key) + 1
        store.setIconOverride(app.key, if (next > 3) -1 else next)
        Glyph.overrides = store.iconOverrides()
        arc.invalidate()
        return iconStyleLabel(app)
    }

    // ---------------------------------------------------------------- SetupView.Actions

    override fun onDone() {
        arc.applySettings()
        matchWallpaperOnce()
        // First time through: the short tour, once the home screen has settled in.
        if (!store.tourDone) mainHandler.postDelayed({ if (!setup.isShowing) tour.show() }, 900L)
    }

    override fun showTour() {
        setup.hide()
        mainHandler.postDelayed({ tour.show() }, 450L)
    }

    override fun settingsChanged() {
        Glyph.style = store.iconStyle; Glyph.tintRing = store.iconTint; Glyph.overrides = store.iconOverrides()
        DailyVerse.refresh(store) { arc.invalidate() }
        night.update()
        matchWallpaperOnce()
        applyStatusBar()
        if (!store.showMusic) glanceImpl.stopMedia() else glanceImpl.startMedia()
        glanceImpl.refreshWeather(false)
        arc.applySettings()
    }

    override fun checkUpdates(report: (String) -> Unit) = Updater.check(this, force = true, report = report) { f -> confirmUpdate(f, report) }

    /** "Check for updates" found one: one confirm, then it downloads, installs and restarts on its own. */
    override fun confirmUpdate(f: Updater.Found, report: (String) -> Unit) {
        ask.show("Update to build ${f.build}?", "You're on build ${Updater.build(this)}. Pane downloads it, installs it and restarts by itself. " +
            "Your layout and settings stay as they are.",
            listOf(Ask.Button("Not now"), Ask.Button("Update", main = true) { Updater.update(this, f, report); true })) { box ->
            for (n in f.notes.take(10)) ask.add(box, bullet(n), 10)
            if (f.notes.size > 10) ask.add(box, ask.words("…and ${f.notes.size - 10} more"), 10)
        }
    }

    override fun matchWallpaper(report: (String) -> Unit) {
        syncWallpaper(force = true) { ok ->
            report(if (ok) "Home wallpaper now matches the launcher's background." else "Couldn't set the wallpaper.")
        }
    }

    override fun moveDot() = arc.startPlacing()

    override fun openHidden() {
        sheet.show(
            mode = PickerSheet.Mode.HIDDEN,
            kickerText = "HIDDEN",
            color = Retro.RING[1],
            titleText = "Hidden apps",
            onChoose = { },
        )
    }

    override fun pickWeatherApp() {
        sheet.show(
            mode = PickerSheet.Mode.PICK,
            kickerText = "WEATHER",
            color = Retro.RING[2],
            titleText = "Which app shows weather?",
            onChoose = { app ->
                store.weatherApp = app.key
                if (setup.isShowing) setup.refreshAll()
            },
        )
    }

    override fun requestWeather(report: (String) -> Unit) {
        if (!glanceImpl.hasLocation()) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
            report("Allow approximate location so the weather knows where you are.")
        } else {
            glanceImpl.refreshWeather(true)
            report("Weather is on.")
        }
    }

    override fun requestMusic(report: (String) -> Unit) {
        if (glanceImpl.hasMediaAccess()) {
            glanceImpl.startMedia()
            report("Now playing is on.")
            return
        }
        startSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        report("Turn on Pane under Notification access. If it's greyed out: Settings → Apps → Pane → ⋮ → Allow restricted settings, then try again.")
    }

    override fun requestLock(report: (String) -> Unit) {
        if (LockService.isEnabled(this)) {
            report("Double-tap to lock is on.")
            return
        }
        startSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        report("Open Downloaded apps → Pane and turn it on. If it's greyed out: Settings → Apps → Pane → ⋮ → Allow restricted settings, then try again.")
    }

    override fun appFontChanged() {
        Fonts.init(this, store.appFont)
        reopenSettings = true
        recreate()
    }

    override fun appLabel(key: String?): String? = repo.get(key)?.label

    override fun lockReady(): Boolean = LockService.isEnabled(this)

    override fun musicReady(): Boolean = glanceImpl.hasMediaAccess()

    override fun weatherReady(): Boolean = glanceImpl.hasLocation()

    override fun liveWallpaperOn(): Boolean = liveWallpaperActive()

    override fun webAppCount(): Int = WebApps.list(store).size

    override fun manageWebApps() {
        sheet.show(
            mode = PickerSheet.Mode.PICK,
            kickerText = "WEB APPS",
            color = Retro.RING[0],
            titleText = if (webAppCount() == 0) "No web apps yet" else "Tap one to delete",
            onChoose = { app -> deleteWebApp(app) },
            only = { it.isWeb },
        )
    }

    override fun setupLiveWallpaper(report: (String) -> Unit) {
        if (liveWallpaperActive()) {
            report("The smooth home wallpaper is on.")
            return
        }
        val i = Intent(android.app.WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(android.app.WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                android.content.ComponentName(this, HomeWallpaperService::class.java))
        if (startSafely(i)) {
            report("Tap Set wallpaper, then Home screen (or both, if you want it on the lock screen too).")
        } else {
            report("Couldn't open the wallpaper picker.")
        }
    }

    override fun ringColorsChanged() {
        applyRingColors()
        sheet.refresh()
    }

    override fun photoColorsReady(): Boolean = photoColors != null

    override fun autoRingColor(ring: Int): Int =
        (if (store.ringPalette == 1) photoColors?.getOrNull(ring) else null) ?: Retro.RETRO_RING[ring]

    // ---------------------------------------------------------------- backup to a file

    override fun exportBackup(report: (String) -> Unit) {
        pendingReport = report
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "pane-backup-${java.time.LocalDate.now()}.zip"), REQ_EXPORT)
        } catch (e: Exception) {
            report("Couldn't open the file picker.")
        }
    }

    override fun importBackup(report: (String) -> Unit) {
        pendingReport = report
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), REQ_IMPORT)
        } catch (e: Exception) {
            report("Couldn't open the file picker.")
        }
    }

    private fun writeBackup(uri: Uri) {
        val prefsJson = store.exportJson()
        setup.setStatus("Saving…")
        Thread {
            val msg = try {
                val n = contentResolver.openOutputStream(uri, "wt")?.use { Backup.write(this, prefsJson, it) }
                    ?: throw IllegalStateException("no stream")
                "Saved. Your rings, apps, folders, layout, look and settings are in that file" +
                    (if (n > 0) ", with all $n photos in your sets" else "") + " (not the Dexcom login)."
            } catch (e: Exception) {
                "Couldn't save the backup."
            }
            runOnUiThread { pendingReport?.invoke(msg); setup.setStatus(msg) }
        }.start()
    }

    private fun readBackup(uri: Uri) {
        setup.setStatus("Reading the backup…")
        Thread {
            val found = try { contentResolver.openInputStream(uri)?.use { Backup.read(this, it) } } catch (e: Exception) { null }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (found == null) { setup.setStatus("That file isn't a Pane backup."); return@runOnUiThread }
                setup.setStatus("")
                val day = if (found.savedAt > 0L) " from " + java.time.Instant.ofEpochMilli(found.savedAt).atZone(java.time.ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("MMMM d")) else ""
                val photos = found.photos
                ask.show("Restore this backup?", "Your rings, apps, folders, layout and settings become the ones saved$day" +
                    (if (photos > 0) ", with its $photos photos." else ". It has no photo sets in it, so yours stay as they are."),
                    listOf(Ask.Button("Cancel") { setup.setStatus("Nothing changed."); true },
                        Ask.Button("Restore", main = true) { applyBackup(found); true }))
            }
        }.start()
    }

    private fun applyBackup(found: Backup.Found) {
        setup.setStatus("Restoring…")
        Thread {
            val ok = try { Backup.apply(this, store, found); true } catch (e: Exception) { false }
            runOnUiThread {
                Glyph.style = store.iconStyle; Glyph.tintRing = store.iconTint; Glyph.overrides = store.iconOverrides()
                Fonts.init(this, store.appFont)
                Toast.makeText(this, if (ok) "Your backup is back." else "Part of that backup couldn't be restored.", Toast.LENGTH_SHORT).show()
                reopenSettings = true
                recreate()
            }
        }.start()
    }

    override fun fillRings(report: (String) -> Unit) {
        val ops = getSystemService(AppOpsManager::class.java)
        val mode = ops?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        if (mode != AppOpsManager.MODE_ALLOWED) {
            startSafely(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            report("Allow usage access for Pane, then come back and tap Fill again.")
            return
        }
        val usm = getSystemService(UsageStatsManager::class.java)
        val end = System.currentTimeMillis()
        val stats = usm?.queryAndAggregateUsageStats(end - 30L * 24 * 3600 * 1000, end) ?: emptyMap()
        val placed = store.placedKeys()
        val hidden = store.hidden
        val ranked = repo.apps
            .filter { it.key !in placed && it.key !in hidden && !it.isShortcut && !it.isWeb }
            .map { it to (stats[it.component.packageName]?.totalTimeInForeground ?: 0L) }
            .filter { it.second > 60_000L }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.component.packageName }
        val snap = store.layoutSnapshot()
        var next = 0
        var filled = 0
        for (q in 0 until store.quickCount) {
            if (store.quick(q) == null && next < ranked.size) { store.setQuick(q, ranked[next++].key); filled++ }
        }
        for (r in 0 until store.ringCount) for (j in 0 until store.slotCount) {
            if (store.slot(r, j) == null && next < ranked.size) { store.setSlot(r, j, ranked[next++].key); filled++ }
        }
        arc.invalidate()
        if (filled > 0) offerUndo("Filled $filled slots", snap)
        report(if (filled == 0) "Nothing to fill: every slot is taken, or there's no usage history yet." else "Filled $filled empty slots with your most-used apps. Hold any to swap.")
    }

    companion object {
        /** Set before recreating for a font change, so Settings comes back open. */
        private var reopenSettings = false
        private const val REQ_PHOTO = 41
        private const val REQ_ALBUM = 51
        /** The most photos that take turns. */
        private const val ALBUM_MAX = 20
        /** As many sets of photos as it keeps. */
        private const val SETS_MAX = 12
        private const val REQ_LOCATION = 43
        /** A wallpaper is being set (kept across a restart caused by new system colors). */
        @Volatile private var wallpaperBusy = false
        /** Longest we'll wait after coming home for Android to finish its home animation. */
        private const val SETTLE_MS = 1200L
        private const val REQ_EXPORT = 44
        private const val REQ_IMPORT = 45
        private const val REQ_ICON = 46
        private const val REQ_CALENDAR = 47
        private const val REQ_BIND_WIDGET = 48
        private const val REQ_CONFIG_WIDGET = 49
        private const val REQ_STEPS = 50
        private const val REQ_PLAN = 52
        private const val WIDGET_HOST_ID = 0x0B10
    }
}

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
    private lateinit var glanceImpl: Glance
    private lateinit var chimeImpl: ChimeLink
    private lateinit var scratch: ScratchPad
    internal lateinit var placer: PhotoPlacer
    /** Whether today's Daily Portrait pic is in (for its piece and the note on coming home). */
    private lateinit var portrait: DailyPortrait
    private var portraitNudgePending = false
    private var lastPortraitNudge = 0L
    private var tickDay = java.time.LocalDate.now()
    private lateinit var glucoseImpl: Glucose
    private var backdrop: Bitmap? = null
    /** What the photo in [backdrop] was made from (the file, its color tone and blur). */
    private var backdropSig = ""
    private var backdropGen = 0
    private val lookFile by lazy { File(filesDir, HomeBackdrop.LOOK_FILE) }
    internal lateinit var undoPill: UndoPill
    private lateinit var iconMenu: IconMenu
    private lateinit var tour: Tour
    internal lateinit var calendar: CalendarPage
    private lateinit var lookEditor: LookEditor
    private lateinit var widgetBar: WidgetBar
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
                Intent.ACTION_SCREEN_OFF -> albumTurn(screenOff = true)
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
        loadBackdrop()
        // Know right away whether the wallpaper already matches, so a fresh start never paints its
        // own copy of the photo first and then swaps to the wallpaper.
        checkWallpaper()
        glanceImpl = Glance(this, store) { if (::arc.isInitialized) arc.invalidate() }
        chimeImpl = ChimeLink(this) { if (::arc.isInitialized) arc.invalidate() }
        glucoseImpl = Glucose(store) { onGlucose() }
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
        sheet.glassSource = {
            val p = backdrop
            val b = backdropBlur
            if (store.backdrop == 2 && p != null && b != null) p to b else null
        }
        setup = SetupView(this, store, this)
        setup.glassSource = sheet.glassSource
        night = NightOverlay(this, store)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        root.addView(arc, FrameLayout.LayoutParams(match, match))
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
        undoPill.above = { if (::scratch.isInitialized && scratch.isOpen) scratch.coverBottom() else widgetBar.coverBottom() }
        // The bar hops and changes height; the undo pill keeps just above it.
        widgetBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (undoPill.visibility == android.view.View.VISIBLE) undoPill.reposition() }
        iconMenu = IconMenu(this, store) { sheet.glassSource?.invoke() }
        root.addView(iconMenu, FrameLayout.LayoutParams(match, match))
        tour = Tour(this, store) { sheet.glassSource?.invoke() }
        root.addView(tour, FrameLayout.LayoutParams(match, match))
        scratch = ScratchPad(this, store, { c -> drawHomeForGlass(c) }) { msg, action, act ->
            if (::undoPill.isInitialized) undoPill.show(msg, Retro.RING[1], action, if (act == null) 2500L else 5000L) { act?.invoke() }
        }
        root.addView(scratch, FrameLayout.LayoutParams(match, match))
        placer = PhotoPlacer(this, store, { albumFiles() }) { changed ->
            // The one showing now was moved: show it as it was left.
            if (store.backdrop == 2 && store.albumCurrent in changed) useAlbumPhoto(store.albumCurrent)
            if (changed.isNotEmpty()) status(if (changed.size == 1) "Placed 1 photo." else "Placed ${changed.size} photos.")
        }
        root.addView(placer, FrameLayout.LayoutParams(match, match))
        sweepPhotoSets()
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
        setup.covered = { widgetBar.isOpen || iconMenu.isOpen || lookEditor.isOpen || sheet.isOpen || placer.isOpen }
        setup.otherBack = { handleBack() }
        DebugHooks.handle(this, intent)
    }

    /** The backdrop setting changed from outside Settings (screenshots): read it again. */
    internal fun reloadBackdrop() { loadBackdrop(); settingsChanged() }

    private fun handleBack() {
        when {
            widgetBar.isOpen -> if (!widgetBar.back()) closeWidgetEditor()
            iconMenu.isOpen -> iconMenu.hide()
            tour.isOpen -> tour.hide()
            scratch.isOpen -> scratch.hide()
            placer.isOpen -> placer.close()
            lookEditor.isOpen -> lookEditor.hide()
            calendar.isOpen && !sheet.isOpen && !setup.isShowing -> { if (!calendar.back()) calendar.close() }
            sheet.isOpen -> sheet.hide()
            setup.isShowing && store.setupDone -> { if (!setup.back()) setup.hide() }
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
            // Vault has no internet of its own: Bloom fetches its updates, and installs them while home is showing.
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
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("What's new in build $build")
            .setMessage(if (notes.isEmpty()) "No notes for this build." else notes.joinToString("\n\n") { "• $it" })
            .setPositiveButton("Nice", null)
            .show()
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** A note for you: in Settings when it's open, otherwise a toast. */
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
        // Bloom paints the backdrop itself, as it does while a wallpaper is on its way.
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
        val first = if (backdropFile.exists()) {
            try { BitmapFactory.decodeFile((if (cached) lookFile else backdropFile).absolutePath) } catch (e: Exception) { null }
        } else {
            null
        }
        if (first == null) {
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
        // While a new grade is worked out, keep showing the current photo rather than flashing the plain one.
        if (!needGrade || backdrop == null) {
            backdrop = first
            backdropSig = if (needGrade) "" else sig
            HomeBackdrop.photo = first
            backdropBlur = null
        }
        Thread {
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
                }
            }
        }.start()
    }

    /** A wallpaper look setting changed (dim, grain, blur, color, vignette, position). */
    override fun lookChanged(regrade: Boolean) {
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

    private fun closeWidgetEditor() {
        arc.editingWidgets = false
        widgetLayer.passThrough = false
        widgetBar.hide()
        undoPill.postDelayed({ undoPill.reposition() }, 260L)
        // Widgets you removed (and didn't undo) give their spot back to Android a little later.
        mainHandler.postDelayed({ cleanUpWidgets() }, 9000L)
    }

    private fun cleanUpWidgets() {
        if (widgetBar.isOpen) return
        // An undo might still bring a widget back: try again once it's gone.
        if (undoPill.showing) { mainHandler.postDelayed({ cleanUpWidgets() }, 6000L); return }
        val used = arc.widgetIdsInUse()
        try {
            for (id in widgetHost.appWidgetIds) if (id !in used) widgetHost.deleteAppWidgetId(id)
        } catch (e: Exception) { }
    }

    override fun appWidgets(spots: List<WidgetLayer.Spot>) = widgetLayer.sync(spots)

    override fun homeAction(key: String) {
        when (key) {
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
        val dd = resources.displayMetrics.density
        val field = android.widget.EditText(this).apply {
            setText(p.opt.optString("text", ""))
            setSelection(text.length)
            minLines = 1
            maxLines = 6
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = FrameLayout(this).apply {
            setPadding((22 * dd).toInt(), (8 * dd).toInt(), (22 * dd).toInt(), 0)
            addView(field)
        }
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Your words")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                p.opt.put("text", field.text.toString().trim())
                arc.piecesStyled()
            }
            .setNegativeButton("Cancel", null)
            .show()
        field.requestFocus()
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
        val labels = rows.map { (app, name, _) -> if (name.equals(app, true)) app else "$app · $name" }.toTypedArray()
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add a widget")
            .setItems(labels) { _, i ->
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
            .setNegativeButton("Cancel", null)
            .show()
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

    /** Deletes a set (not the first); the pill's Undo brings it back, photos and all, until Bloom next starts. */
    override fun deletePhotoSet(id: String) {
        if (id.isEmpty()) return
        val sets = store.photoSets()
        val at = sets.indexOfFirst { it.id == id }
        if (at < 0) return
        val gone = sets[at]
        if (store.albumSet == id) switchPhotoSet(sets[(at - 1).coerceAtLeast(0)].id)
        store.savePhotoSets(store.photoSets().filter { it.id != id })
        if (setup.isShowing) setup.refreshAll()
        undoPill.show("Deleted ${gone.name.ifBlank { "the set" }}", Retro.RING[1]) {
            val now = store.photoSets().toMutableList()
            if (now.none { it.id == id }) now.add(at.coerceAtMost(now.size), gone)
            store.savePhotoSets(now)
            switchPhotoSet(id)
            if (setup.isShowing) setup.refreshAll()
        }
    }

    /** Sets deleted (and not brought back) lose their photos when Bloom next starts. */
    private fun sweepPhotoSets() {
        val keep = store.photoSets().map { it.id }.toSet()
        val dir = File(filesDir, "sets")
        Thread {
            dir.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name !in keep) {
                    f.listFiles()?.forEach { store.setAlbumPlace(it.name, null) }
                    f.deleteRecursively()
                }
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
                } else src.copyTo(backdropFile, overwrite = true)
                true
            } catch (e: Throwable) { false }
            runOnUiThread {
                if (!ok) return@runOnUiThread
                store.albumCurrent = name
                store.albumAt = System.currentTimeMillis()
                store.backdrop = 2
                loadBackdrop()
                if (setup.isShowing) setup.refreshAll()
                arc.invalidate()
            }
        }.start()
    }

    /** Time for the next photo? (Called when the screen goes off and when Bloom goes to the background.) */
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
        val cur = files.indexOfFirst { it.name == store.albumCurrent }
        val next = if (store.albumShuffle) {
            var k: Int
            do { k = kotlin.random.Random.nextInt(files.size) } while (k == cur)
            k
        } else (cur + 1) % files.size
        useAlbumPhoto(files[next].name)
    }

    /** Opens the picked photos into the album (downsized like the backdrop), then shows one if there's no photo yet. */
    private fun addToAlbum(uris: List<Uri>) {
        Thread {
            val added = ArrayList<String>()
            val base = System.currentTimeMillis()
            uris.take(ALBUM_MAX - albumFiles().size).forEachIndexed { k, u ->
                val name = "${base + k}.jpg"
                if (savePhoto(u, File(albumDir, name))) added.add(name)
            }
            runOnUiThread {
                if (added.isEmpty()) { status("Couldn't use those photos."); return@runOnUiThread }
                status(if (added.size == 1) "Added a photo." else "Added ${added.size} photos.")
                if (store.backdrop != 2 || store.albumCurrent.isEmpty()) useAlbumPhoto(added.first())
                if (setup.isShowing) setup.refreshAll()
            }
        }.start()
    }

    /** A picked photo, downsized to the screen and saved as a JPEG. */
    private fun savePhoto(uri: Uri, to: File): Boolean = try {
        val dm = resources.displayMetrics
        val target = max(dm.widthPixels, dm.heightPixels)
        val src = ImageDecoder.createSource(contentResolver, uri)
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val big = max(info.size.width, info.size.height)
            if (big > target) {
                val s = target.toFloat() / big
                decoder.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        to.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        true
    } catch (e: Exception) {
        false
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
            val ok = try {
                val dm = resources.displayMetrics
                val target = max(dm.widthPixels, dm.heightPixels)
                val src = ImageDecoder.createSource(contentResolver, uri)
                val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    val big = max(info.size.width, info.size.height)
                    if (big > target) {
                        val s = target.toFloat() / big
                        decoder.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                backdropFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread {
                if (ok) {
                    loadBackdrop()
                    store.backdrop = 2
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
        val theme = android.R.style.Theme_DeviceDefault_Dialog_Alert
        if (glucoseImpl.enabled) {
            val retry = glucoseImpl.retryAt
            val paused = retry > System.currentTimeMillis()
            val at = java.time.Instant.ofEpochMilli(retry).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
                .format(java.time.format.DateTimeFormatter.ofPattern("h:mm a"))
            val note = if (paused) "\n\nDexcom turned the login down. It says \"wrong password\" during a short lockout too, " +
                "so Pane leaves it alone and tries again by itself at $at (then further apart, until Dexcom lets it in). " +
                "Try now does it straight away; if the password changed, sign out and connect with the new one." else ""
            android.app.AlertDialog.Builder(this, theme)
                .setTitle("Dexcom glucose")
                .setMessage("Signed in as ${store.dexcomUser}." + (glucoseImpl.lastError?.let { "\n\nLast problem: $it" } ?: "") + note)
                .setPositiveButton(if (paused) "Try now" else "Refresh now") { _, _ ->
                    if (paused) glucoseImpl.tryAgain { m -> report(m); toast(m); glucoseImpl.start() }
                    else glucoseImpl.refresh { m -> report(m); toast(m) }
                }
                .setNegativeButton("Sign out") { _, _ ->
                    glucoseImpl.stop()
                    glucoseImpl.signOut()
                    report("Glucose is off and the login was removed.")
                }
                .setNeutralButton("Close", null)
                .show()
            return
        }
        val dd = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dd).toInt(), (8 * dd).toInt(), (24 * dd).toInt(), 0)
        }
        val user = android.widget.EditText(this).apply {
            hint = "Her Dexcom username, email or phone"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pass = android.widget.EditText(this).apply {
            hint = "Her Dexcom password"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(user)
        box.addView(pass)
        android.app.AlertDialog.Builder(this, theme)
            .setTitle("Show glucose on home")
            .setMessage("Uses Dexcom Share with the account of the person wearing the sensor (Share must be on in the Dexcom app). " +
                "The password is encrypted on this phone. Unofficial and for glancing only; use the Dexcom app or meter for decisions.")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val u = user.text.toString().trim()
                val pw = pass.text.toString()
                if (u.isEmpty() || pw.isEmpty()) { report("Enter both the username and password."); return@setPositiveButton }
                store.dexcomUser = u
                store.dexcomPass = try { Secret.encrypt(pw) } catch (e: Exception) { null }
                if (store.dexcomPass == null) { report("Couldn't store the password securely on this phone."); return@setPositiveButton }
                glucoseImpl.credentialsChanged()
                report("Connecting to Dexcom…")
                glucoseImpl.refresh { msg ->
                    report(msg)
                    toast(msg)
                    glucoseImpl.start()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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

    override fun notice(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun openCamera() {
        if (!startSafely(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) toast("No camera app found.")
    }

    override fun refreshWeatherIfOld() {
        if (glanceImpl.weatherAge > 20L * 60 * 1000 || glanceImpl.hours.isEmpty()) glanceImpl.refreshWeather(true)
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
        Toast.makeText(this, "Getting $host ready…", Toast.LENGTH_SHORT).show()
        Thread {
            val info = try { WebMeta.fetch(url) } catch (e: Exception) { WebMeta.Info(null, null, null) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val dd = resources.displayMetrics.density
                val box = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding((24 * dd).toInt(), (8 * dd).toInt(), (24 * dd).toInt(), 0)
                }
                if (info.icon != null) {
                    box.addView(android.widget.ImageView(this).apply { setImageBitmap(info.icon) },
                        android.widget.LinearLayout.LayoutParams((56 * dd).toInt(), (56 * dd).toInt()).apply { bottomMargin = (8 * dd).toInt() })
                }
                val nameField = android.widget.EditText(this).apply {
                    setText(info.name ?: host.removePrefix("www.").substringBefore('.').replaceFirstChar { it.uppercase() })
                    isSingleLine = true
                    selectAll()
                }
                box.addView(nameField)
                android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Add as a web app")
                    .setMessage("Opens $host full screen in its own window, like an app.")
                    .setView(box)
                    .setPositiveButton("Add") { _, _ ->
                        val name = nameField.text.toString().trim().ifEmpty { host }
                        val app = WebApps.add(store, name, url)
                        info.icon?.let { WebApps.saveIcon(this, app.id, it) }
                        repo.reloadAsync(emptySet()) {
                            sheet.refresh()
                            arc.dataChanged()
                        }
                        toast("Added \u201C$name\u201D. Swipe up to find it, or put it in a slot.")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }.start()
    }

    override fun deleteWebApp(app: AppEntry) {
        if (!app.isWeb) return
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Delete ${app.label}?")
            .setMessage("Removes this web app from the launcher. Its logins are kept in case you add it again.")
            .setPositiveButton("Delete") { _, _ ->
                WebApps.remove(this, store, app.webId)
                repo.reloadAsync(emptySet()) {
                    sheet.refresh()
                    arc.dataChanged()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Update Pane?")
            .setMessage("Build ${f.build} is out (you're on build ${Updater.build(this)}). Pane downloads it, installs it and restarts by itself. " +
                "Your layout and settings stay as they are." +
                (if (f.notes.isEmpty()) "" else "\n\nWhat's new:\n" + f.notes.take(8).joinToString("\n") { "• $it" } +
                    (if (f.notes.size > 8) "\n• …and ${f.notes.size - 8} more" else "")))
            .setPositiveButton("Update") { _, _ -> Updater.update(this, f, report) }
            .setNegativeButton("Not now", null)
            .show()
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
                .setType("application/json")
                .putExtra(Intent.EXTRA_TITLE, "pane-backup.json"), REQ_EXPORT)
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
        Thread {
            val msg = try {
                val root = org.json.JSONObject()
                    .put("app", "pane")
                    .put("format", 1)
                    .put("savedAt", System.currentTimeMillis())
                    .put("prefs", prefsJson)
                if (backdropFile.exists() && backdropFile.length() < 8L * 1024 * 1024) {
                    root.put("backdrop", android.util.Base64.encodeToString(backdropFile.readBytes(), android.util.Base64.NO_WRAP))
                }
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(root.toString().toByteArray()) }
                    ?: throw IllegalStateException("no stream")
                "Saved. Your rings, slots, folders, colors, settings and photo are in that file (not the Dexcom login)."
            } catch (e: Exception) {
                "Couldn't save the backup."
            }
            runOnUiThread { pendingReport?.invoke(msg); setup.setStatus(msg) }
        }.start()
    }

    private fun readBackup(uri: Uri) {
        Thread {
            val root = try {
                contentResolver.openInputStream(uri)?.use { org.json.JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            } catch (e: Exception) { null }
            val prefs = root?.optJSONObject("prefs")
            if (root == null || prefs == null || root.optString("app") !in setOf("pane", "kade-launcher")) {
                runOnUiThread { setup.setStatus("That file isn't a Pane backup.") }
                return@Thread
            }
            val photo = root.optString("backdrop", "")
            runOnUiThread {
                android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Restore this backup?")
                    .setMessage("Your rings, quick apps, folders and settings" + (if (photo.isNotEmpty()) ", and the backdrop photo," else "") +
                        " will be replaced with the ones in the file.")
                    .setPositiveButton("Restore") { _, _ -> applyBackup(prefs, photo) }
                    .setNegativeButton("Cancel") { _, _ -> setup.setStatus("Nothing changed.") }
                    .show()
            }
        }.start()
    }

    private fun applyBackup(prefs: org.json.JSONObject, photo: String) {
        Thread {
            if (photo.isNotEmpty()) {
                try { backdropFile.writeBytes(android.util.Base64.decode(photo, android.util.Base64.DEFAULT)) } catch (e: Exception) { }
            }
            runOnUiThread {
                val n = store.importJson(prefs)
                Glyph.style = store.iconStyle; Glyph.tintRing = store.iconTint; Glyph.overrides = store.iconOverrides()
                Fonts.init(this, store.appFont)
                Toast.makeText(this, "Restored $n settings.", Toast.LENGTH_SHORT).show()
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
        private const val WIDGET_HOST_ID = 0x0B10
    }
}

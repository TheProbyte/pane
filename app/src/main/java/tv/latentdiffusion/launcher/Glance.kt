package tv.latentdiffusion.launcher

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** The small info line on the home screen: weather, battery, and what's playing. */
class Glance(private val ctx: Context, private val store: Store, private val onChange: () -> Unit) {

    private val main = Handler(Looper.getMainLooper())

    // Battery
    var batteryPct = -1
        private set
    var charging = false
        private set
    /** "84%", made once when the level changes rather than on every frame. */
    var batteryText = ""
        private set
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            // This fires for every small voltage or temperature change; only redraw when what we show changes.
            batteryTemp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (pct == batteryPct && chg == charging) return
            // Remember when it came off the charger (and at what level), for the battery card's estimate.
            if (batteryPct >= 0 && charging && !chg) { store.batUnplugAt = System.currentTimeMillis(); store.batUnplugPct = pct }
            if (chg) store.batUnplugAt = 0L
            batteryPct = pct
            charging = chg
            batteryText = "$pct%"
            onChange()
        }
    }

    // Weather
    var weather: String? = null
        private set

    /** The next hours (for the weather card): label like "9PM", temperature, rain chance %, condition. */
    class Hour(val label: String, val temp: Int, val rain: Int, val word: String, val code: Int, val day: Boolean)
    var hours: List<Hour> = emptyList()
        private set

    /** The days after today (for the weather card): "Fri", its weather code, low, high and rain chance %. */
    class Day(val label: String, val code: Int, val low: Int, val high: Int, val rain: Int)
    var days: List<Day> = emptyList()
        private set
    /** Daylight right now, as the forecast has it (a sun or a moon). */
    var isDay = true
        private set
    var high: Int? = null
        private set
    var low: Int? = null
        private set
    var nowWord: String = ""
        private set
    /** The current weather code (Open-Meteo / WMO), -1 if unknown. */
    var nowCode: Int = -1
        private set
    /** When the weather was last fetched (ms). */
    val weatherAge get() = System.currentTimeMillis() - store.weatherTime
    private var fetching = false

    // Media
    var trackTitle: String? = null
        private set
    var trackArtist: String? = null
        private set
    var playing = false
        private set
    /** When playback last stopped (0 = playing or never), so a paused track can stay on screen a while. */
    var pausedAt = 0L
        private set
    /** "Title · Artist", ready to draw. */
    var trackLine = ""
        private set
    /** The album picture (small, square-ish) and a color out of it to tint the music card with, if the player gives one. */
    var art: android.graphics.Bitmap? = null
        private set
    var artColor = 0
        private set
    private var artFrom: Any? = null
    private var controller: MediaController? = null
    private val listenerComp = ComponentName(ctx, MediaListener::class.java)
    private val sessions = ctx.getSystemService(MediaSessionManager::class.java)
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }
    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = update()
        override fun onMetadataChanged(metadata: MediaMetadata?) = update()
        override fun onSessionDestroyed() {
            controller = null
            update()
        }
    }
    private var started = false
    private var mediaOn = false

    fun start() {
        if (started) return
        started = true
        try {
            ctx.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) { }
        startMedia()
        loadCachedWeather()
        refreshWeather(false)
    }

    fun stop() {
        if (!started) return
        started = false
        try { ctx.unregisterReceiver(batteryReceiver) } catch (e: Exception) { }
        stopMedia()
    }

    // ---------------------------------------------------------------- weather

    fun hasLocation() = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun loadCachedWeather() {
        weather = if (store.showWeather) store.weatherCache else null
        if (hours.isEmpty()) parseForecast(store.weatherJson)
    }

    fun refreshWeather(force: Boolean) {
        if (!store.showWeather) { weather = null; onChange(); return }
        if (!hasLocation() || fetching) return
        if (!force && System.currentTimeMillis() - store.weatherTime < 30L * 60 * 1000 && store.weatherCache != null) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        var best: Location? = null
        try {
            for (p in lm.getProviders(true)) {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            }
        } catch (e: SecurityException) { return }
        // A last-known spot older than 2 hours may be somewhere you've left: ask for a fresh one.
        val loc = best?.takeIf { System.currentTimeMillis() - it.time < 2L * 60 * 60 * 1000 }
        if (loc != null) {
            fetch(loc.latitude, loc.longitude)
        } else {
            try {
                val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.NETWORK_PROVIDER
                lm.getCurrentLocation(provider, null, ctx.mainExecutor) { l -> if (l != null) fetch(l.latitude, l.longitude) }
            } catch (e: Exception) { }
        }
    }

    private fun fetch(lat: Double, lon: Double) {
        store.lastLat = lat.toFloat()
        store.lastLon = lon.toFloat()
        fetching = true
        val fahrenheit = Locale.getDefault().country in setOf("US", "LR", "MM")
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.3f&longitude=%.3f&current=temperature_2m,weather_code,is_day" +
                "&hourly=temperature_2m,weather_code,precipitation_probability,is_day&forecast_hours=13" +
                "&daily=temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max&forecast_days=6&timezone=auto&temperature_unit=%s",
            lat, lon, if (fahrenheit) "fahrenheit" else "celsius",
        )
        Thread {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 10000
                c.readTimeout = 10000
                val body = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val cur = JSONObject(body).getJSONObject("current")
                val t = Math.round(cur.getDouble("temperature_2m")).toInt()
                val text = "$t° ${word(cur.optInt("weather_code", -1))}"
                main.post {
                    store.weatherCache = text
                    store.weatherJson = body
                    store.weatherTime = System.currentTimeMillis()
                    weather = text
                    parseForecast(body)
                    onChange()
                }
            } catch (e: Exception) {
                // keep the last value
            } finally {
                fetching = false
            }
        }.start()
    }

    /** Reads the hourly forecast and today's high/low out of the saved weather response. */
    private fun parseForecast(body: String?) {
        if (body == null) return
        try {
            val j = JSONObject(body)
            nowCode = j.optJSONObject("current")?.optInt("weather_code", -1) ?: -1
            nowWord = word(nowCode)
            isDay = j.optJSONObject("current")?.optInt("is_day", 1) != 0
            val h = j.getJSONObject("hourly")
            val times = h.getJSONArray("time")
            val temps = h.getJSONArray("temperature_2m")
            val codes = h.optJSONArray("weather_code")
            val rain = h.optJSONArray("precipitation_probability")
            val light = h.optJSONArray("is_day")
            val out = ArrayList<Hour>()
            for (i in 0 until times.length()) {
                val hour = times.getString(i).substringAfter('T').substringBefore(':').toIntOrNull() ?: continue
                val label = when {
                    i == 0 -> "NOW"
                    hour == 0 -> "12AM"
                    hour == 12 -> "12PM"
                    hour < 12 -> "${hour}AM"
                    else -> "${hour - 12}PM"
                }
                out.add(Hour(label, Math.round(temps.getDouble(i)).toInt(), rain?.optInt(i, 0) ?: 0, word(codes?.optInt(i, -1) ?: -1),
                    codes?.optInt(i, -1) ?: -1, light?.optInt(i, 1) != 0))
            }
            hours = out
            val d = j.optJSONObject("daily")
            high = d?.optJSONArray("temperature_2m_max")?.optDouble(0)?.takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }
            low = d?.optJSONArray("temperature_2m_min")?.optDouble(0)?.takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }
            val dates = d?.optJSONArray("time")
            val his = d?.optJSONArray("temperature_2m_max")
            val los = d?.optJSONArray("temperature_2m_min")
            val dayCodes = d?.optJSONArray("weather_code")
            val dayRain = d?.optJSONArray("precipitation_probability_max")
            val next = ArrayList<Day>()
            if (dates != null && his != null && los != null) for (i in 1 until dates.length()) {
                val hi = his.optDouble(i)
                val lo = los.optDouble(i)
                if (hi.isNaN() || lo.isNaN()) continue
                val name = java.time.LocalDate.parse(dates.getString(i)).dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault())
                next.add(Day(name, dayCodes?.optInt(i, -1) ?: -1, Math.round(lo).toInt(), Math.round(hi).toInt(), dayRain?.optInt(i, 0) ?: 0))
            }
            days = next
        } catch (e: Exception) { }
    }

    private fun word(code: Int) = when (code) {
        0 -> "clear"
        1 -> "mostly clear"
        2 -> "partly cloudy"
        3 -> "cloudy"
        45, 48 -> "fog"
        51, 53, 55, 56, 57 -> "drizzle"
        61, 63, 65, 66, 67 -> "rain"
        71, 73, 75, 77 -> "snow"
        80, 81, 82 -> "showers"
        85, 86 -> "snow showers"
        95, 96, 99 -> "storms"
        else -> ""
    }

    // ---------------------------------------------------------------- media

    fun hasMediaAccess(): Boolean =
        ctx.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(listenerComp) == true

    fun startMedia() {
        if (mediaOn || !store.showMusic || !hasMediaAccess() || sessions == null) return
        try {
            sessions.addOnActiveSessionsChangedListener(sessionsListener, listenerComp, main)
            mediaOn = true
            pick(sessions.getActiveSessions(listenerComp))
        } catch (e: SecurityException) { }
    }

    fun stopMedia() {
        try { sessions?.removeOnActiveSessionsChangedListener(sessionsListener) } catch (e: Exception) { }
        mediaOn = false
        controller?.unregisterCallback(mediaCallback)
        controller = null
        update()
    }

    /** Screenshots only: something playing, with a drawn picture. */
    internal fun demoMusic(title: String, artist: String, picture: android.graphics.Bitmap) {
        trackTitle = title; trackArtist = artist; trackLine = "$title · $artist"; playing = true
        art = picture; artColor = try { PhotoPalette.extract(picture)?.firstOrNull() } catch (e: Exception) { null } ?: 0
        onChange()
    }

    /** Screenshots only: a made-up forecast, read just like a real one. */
    internal fun demoWeather(body: String) {
        store.showWeather = true
        store.weatherCache = "61° partly cloudy"; store.weatherJson = body; store.weatherTime = System.currentTimeMillis()
        weather = store.weatherCache
        parseForecast(body)
        onChange()
    }

    private fun pick(list: List<MediaController>?) {
        val c = list?.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list?.firstOrNull()
        if (c?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(mediaCallback)
            controller = c
            c?.registerCallback(mediaCallback, main)
        }
        update()
    }

    private fun update() {
        val c = controller
        val nowPlaying = store.showMusic && c?.playbackState?.state == PlaybackState.STATE_PLAYING
        val md = c?.metadata
        loadArt(md)
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        // Players report position changes often; only redraw when what's shown changes.
        if (nowPlaying == playing && title == trackTitle && artist == trackArtist) return
        if (playing && !nowPlaying) pausedAt = System.currentTimeMillis()
        if (nowPlaying) pausedAt = 0L
        playing = nowPlaying
        trackTitle = title
        trackArtist = artist
        trackLine = if (title.isNullOrBlank()) "" else if (artist.isNullOrBlank()) title else "$title · $artist"
        onChange()
    }

    /** Fetches the album picture when it changes (players often send it a moment after the title), made small off the main thread. */
    private fun loadArt(md: MediaMetadata?) {
        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val uri = if (bmp != null) null else listOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI).firstNotNullOfOrNull { k -> md?.getString(k)?.takeIf { it.startsWith("content://") } }
        // The same picture comes back as a new object each time: told apart by the song and its size.
        val key: Any? = if (bmp != null) "${md?.getString(MediaMetadata.METADATA_KEY_TITLE)}|${md?.getString(MediaMetadata.METADATA_KEY_ALBUM)}|${bmp.width}x${bmp.height}" else uri
        if (key == artFrom) return
        artFrom = key
        if (key == null) { if (art != null) { art = null; artColor = 0; onChange() }; return }
        Thread {
            val small = try {
                val src = bmp ?: android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(ctx.contentResolver, android.net.Uri.parse(uri))) { dec, info, _ ->
                    dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val k = 320f / maxOf(info.size.width, info.size.height)
                    if (k < 1f) dec.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
                }
                // A plain square copy (the player may let its own go).
                val side = 320
                val out = android.graphics.Bitmap.createBitmap(side, side, android.graphics.Bitmap.Config.ARGB_8888)
                val soft = if (src.config == android.graphics.Bitmap.Config.HARDWARE) src.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else src
                val s = side.toFloat() / minOf(soft.width, soft.height)
                val cv = android.graphics.Canvas(out)
                cv.translate((side - soft.width * s) / 2f, (side - soft.height * s) / 2f)
                cv.scale(s, s)
                cv.drawBitmap(soft, 0f, 0f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                out
            } catch (e: Throwable) { null }
            val color = small?.let { b -> try { PhotoPalette.extract(b)?.firstOrNull() } catch (e: Exception) { null } } ?: 0
            main.post {
                if (key != artFrom) return@post
                art = small
                artColor = color
                onChange()
            }
        }.start()
    }

    /** Media buttons for the music card. */
    fun playPause() {
        val c = controller ?: return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
    }
    fun next() { controller?.transportControls?.skipToNext() }

    /** Where the track is now, ms (worked out from the player's last report); -1 if unknown. */
    fun position(): Long {
        val s = controller?.playbackState ?: return -1L
        if (s.position < 0) return -1L
        var p = s.position
        if (s.state == PlaybackState.STATE_PLAYING && s.lastPositionUpdateTime > 0) {
            p += ((android.os.SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
        }
        val dur = duration()
        return if (dur > 0) p.coerceIn(0L, dur) else p
    }
    fun duration(): Long = controller?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 } ?: -1L
    val canSeek: Boolean get() = ((controller?.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L && duration() > 0
    fun seekTo(ms: Long) { controller?.transportControls?.seekTo(ms) }

    /** Battery temperature in tenths of a °C, or Int.MIN_VALUE. */
    var batteryTemp = Int.MIN_VALUE
        private set

    /** Charging: about how long until full, ms (Android's own estimate), or -1. */
    fun chargeTimeLeft(): Long = try {
        (ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).computeChargeTimeRemaining()
    } catch (e: Exception) { -1L }
    fun previous() { controller?.transportControls?.skipToPrevious() }
    val hasPlayer get() = controller != null

    fun openPlayer(): Boolean {
        val c = controller ?: return false
        try {
            val pi = c.sessionActivity
            if (pi != null) {
                val opts = if (android.os.Build.VERSION.SDK_INT >= 34) {
                    android.app.ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        .toBundle()
                } else {
                    null
                }
                pi.send(ctx, 0, null, null, null, null, opts)
                return true
            }
        } catch (e: Exception) { }
        val launch = ctx.packageManager.getLaunchIntentForPackage(c.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(launch)
        return true
    }
}

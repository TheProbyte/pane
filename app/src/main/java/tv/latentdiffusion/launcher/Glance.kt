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
    class Hour(val label: String, val temp: Int, val rain: Int, val word: String)
    var hours: List<Hour> = emptyList()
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
            "https://api.open-meteo.com/v1/forecast?latitude=%.3f&longitude=%.3f&current=temperature_2m,weather_code" +
                "&hourly=temperature_2m,weather_code,precipitation_probability&forecast_hours=13" +
                "&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto&temperature_unit=%s",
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
            val h = j.getJSONObject("hourly")
            val times = h.getJSONArray("time")
            val temps = h.getJSONArray("temperature_2m")
            val codes = h.optJSONArray("weather_code")
            val rain = h.optJSONArray("precipitation_probability")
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
                out.add(Hour(label, Math.round(temps.getDouble(i)).toInt(), rain?.optInt(i, 0) ?: 0, word(codes?.optInt(i, -1) ?: -1)))
            }
            hours = out
            val d = j.optJSONObject("daily")
            high = d?.optJSONArray("temperature_2m_max")?.optDouble(0)?.takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }
            low = d?.optJSONArray("temperature_2m_min")?.optDouble(0)?.takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }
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

    /** Opens the app that's playing. */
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

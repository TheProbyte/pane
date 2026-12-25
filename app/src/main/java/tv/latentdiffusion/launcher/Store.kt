package tv.latentdiffusion.launcher

import android.content.Context

/** Everything the launcher remembers, saved on the phone. */
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("kade_launcher", Context.MODE_PRIVATE)

    /** Goes up by one on every change, so views can keep a cheap snapshot and refresh it only when needed. */
    var version = 0
        private set
    private val changeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        // Dexcom bookkeeping (session, last reading) changes every few minutes and never affects the layout.
        if (k?.startsWith("dexcom_") != true) version++
    }
    init { prefs.registerOnSharedPreferenceChangeListener(changeListener) }

    private fun bool(key: String, def: Boolean) = prefs.getBoolean(key, def)
    private fun setBool(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()
    private fun int(key: String, def: Int) = prefs.getInt(key, def)
    private fun setInt(key: String, v: Int) = prefs.edit().putInt(key, v).apply()

    var setupDone: Boolean
        get() = bool("setup_done", false)
        set(v) = setBool("setup_done", v)

    /** What the system wallpaper was last made from (backdrop mode, photo, screen size). */
    var wallpaperSig: String
        get() = prefs.getString("wallpaper_sig", "") ?: ""
        set(v) = prefs.edit().putString("wallpaper_sig", v).apply()

    /** Android's id for the wallpaper we set, to notice if it gets changed elsewhere. */
    var wallpaperId: Int
        get() = int("wallpaper_id", 0)
        set(v) = setInt("wallpaper_id", v)

    var wallpaperMatched: Boolean
        get() = bool("wallpaper_matched", false)
        set(v) = setBool("wallpaper_matched", v)

    var fullColorIcons: Boolean
        get() = bool("full_color_icons", false)
        set(v) = setBool("full_color_icons", v)

    /** 0 themed, 1 retro duotone, 2 full color. */
    var iconStyle: Int
        get() = int("icon_style", if (bool("full_color_icons", false)) 2 else 0)
        set(v) = setInt("icon_style", v)

    /** Tint every icon toward its ring's color, for a more cohesive look. */
    var iconTint: Boolean
        get() = bool("icon_tint", false)
        set(v) = setBool("icon_tint", v)

    /** Per-app icon style override (-1 = follow the global setting). */
    fun iconOverride(key: String): Int = int("iconov_$key", -1)
    fun setIconOverride(key: String, v: Int) = if (v < 0) prefs.edit().remove("iconov_$key").apply() else setInt("iconov_$key", v)
    fun iconOverrides(): Map<String, Int> = prefs.all.filterKeys { it.startsWith("iconov_") }
        .mapNotNull { (k, v) -> (v as? Int)?.let { k.removePrefix("iconov_") to it } }.toMap()

    /** 0 icons sit inside frosted discs (all the same size), 1 icons fill the circle. */
    var iconFit: Int
        get() = int("icon_fit", 0)
        set(v) = setInt("icon_fit", v)

    var hideStatusBar: Boolean
        get() = bool("hide_status_bar", true)
        set(v) = setBool("hide_status_bar", v)

    /** How many rings (3–5) and slots per ring (5–7). */
    var ringCount: Int
        get() = int("ring_count", 3).coerceIn(3, MAX_RINGS)
        set(v) = setInt("ring_count", v)
    var slotCount: Int
        get() = int("slot_count", 5).coerceIn(5, MAX_SLOTS)
        set(v) = setInt("slot_count", v)

    /** Quick apps around the dot: 0 (off), 3 or 5. */
    var quickCount: Int
        get() = int("quick_count", 5).let { if (it >= 5) 5 else if (it >= 3) 3 else 0 }
        set(v) = setInt("quick_count", v)

    /** How many sets of quick apps you can swipe between (1 or 2). */
    var quickSets: Int
        get() = int("quick_sets", 2).coerceIn(1, 2)
        set(v) = setInt("quick_sets", v)

    /** 0 small, 1 medium, 2 large. */
    var ringSize: Int
        get() = int("ring_size", 1)
        set(v) = setInt("ring_size", v)

    /** 0 off, 1 light, 2 strong. */
    /** The calendar new plans go in (its id on this phone; -1: your main one). */
    var addCalendar: Long
        get() = prefs.getLong("add_calendar", -1L)
        set(v) = prefs.edit().putLong("add_calendar", v).apply()

    var haptics: Int
        get() = int("haptics", 1)
        set(v) = setInt("haptics", v)
    /** Opening a ring buzzes once per bubble as they rise (a ripple), rather than once. */
    var hapticRipple: Boolean
        get() = bool("haptic_ripple", false)
        set(v) = setBool("haptic_ripple", v)

    /** 0 calm, 1 normal, 2 snappy, 3 even snappier. */
    var animSpeed: Int
        get() = int("anim_speed", 1)
        set(v) = setInt("anim_speed", v)

    /** How apps open: 0 color + name, 1 color, 2 fade, 3 zoom from icon, 4 instant, 5 glass zoom. */
    var openAnim: Int
        get() = int("open_anim", 0)
        set(v) = setInt("open_anim", v)

    /** 0 none, 1 film grain, 2 photo (+ grain). */
    var backdrop: Int
        get() = int("backdrop", 0)
        set(v) = setInt("backdrop", v)

    /** Index into [Fonts.clockNames]. */
    var clockFont: Int
        get() = int("clock_font", 0)
        set(v) = setInt("clock_font", v)

    /** Where the dot sits, as fractions of the screen. Negative x means "not set yet" (-1 right edge, -2 left). */
    var anchorX: Float
        get() = prefs.getFloat("anchor_x", if (bool("anchor_right", true)) -1f else -2f)
        set(v) = prefs.edit().putFloat("anchor_x", v).apply()
    var anchorY: Float
        get() = prefs.getFloat("anchor_y", 0.66f)
        set(v) = prefs.edit().putFloat("anchor_y", v).apply()

    fun resetAnchor() = prefs.edit().remove("anchor_x").remove("anchor_y").putBoolean("anchor_right", true).apply()

    // Home-screen info
    var showWeather: Boolean
        get() = bool("show_weather", true)
        set(v) = setBool("show_weather", v)
    var showBattery: Boolean
        get() = bool("show_battery", true)
        set(v) = setBool("show_battery", v)
    var showMusic: Boolean
        get() = bool("show_music", true)
        set(v) = setBool("show_music", v)
    var weatherCache: String?
        get() = prefs.getString("weather_cache", null)
        set(v) = put("weather_cache", v)
    /** The last full weather response (hourly forecast for the weather card). */
    var weatherJson: String?
        get() = prefs.getString("weather_json", null)
        set(v) = put("weather_json", v)
    var weatherTime: Long
        get() = prefs.getLong("weather_time", 0L)
        set(v) = prefs.edit().putLong("weather_time", v).apply()

    // ---- Profiles (see Profiles)
    var profilesJson: String
        get() = prefs.getString("profile_list", "[]") ?: "[]"
        set(v) = prefs.edit().putString("profile_list", v).apply()
    /** The profile in use ("" the first). */
    var profile: String
        get() = prefs.getString("profile_now", "") ?: ""
        set(v) = prefs.edit().putString("profile_now", v).apply()
    /** When you (or the time of day) last switched (ms). */
    var profileAt: Long
        get() = prefs.getLong("profile_at", 0L)
        set(v) = prefs.edit().putLong("profile_at", v).apply()

    fun profileSnap(id: String): org.json.JSONObject? = try {
        prefs.getString("profile_snap_$id", null)?.let { org.json.JSONObject(it) }
    } catch (e: Exception) { null }

    fun setProfileSnap(id: String, o: org.json.JSONObject) = prefs.edit().putString("profile_snap_$id", o.toString()).apply()

    fun dropProfileSnaps(keep: Set<String>) {
        val gone = prefs.all.keys.filter { it.startsWith("profile_snap_") && it.removePrefix("profile_snap_") !in keep }
        if (gone.isEmpty()) return
        val e = prefs.edit()
        for (k in gone) e.remove(k)
        e.apply()
    }

    /** The settings [mine] matches, as JSON. */
    fun pick(mine: Regex): org.json.JSONObject {
        val out = org.json.JSONObject()
        for ((k, v) in prefs.all) if (mine.matches(k)) pack(v)?.let { out.put(k, it) }
        return out
    }

    /** Replaces the settings [mine] matches with [json]'s, all at once ([except] stay as they are). */
    fun putBack(mine: Regex, json: org.json.JSONObject, except: Set<String>) {
        val e = prefs.edit()
        for (k in prefs.all.keys) if (mine.matches(k) && k !in except) e.remove(k)
        for (k in json.keys()) if (mine.matches(k) && k !in except) json.optJSONObject(k)?.let { unpack(e, k, it) }
        e.commit()
    }

    /** A small dot on apps (and their rings) with something waiting in the notification shade. */
    var notifDots: Boolean
        get() = bool("notif_dots", true)
        set(v) = setBool("notif_dots", v)

    // ---- Photos that take turns as the backdrop
    /** How often the next one comes in: 0 off, 1 each unlock, 2 hourly, 3 every 3 hours, 4 daily, 5 weekly. */
    var albumEvery: Int
        get() = int("album_every", 0)
        set(v) = setInt("album_every", v)
    /** A random one each time, rather than in order. */
    var albumShuffle: Boolean
        get() = bool("album_shuffle", false)
        set(v) = setBool("album_shuffle", v)
    /**
     * Sets of photos kept to come back to: each its own album (up to 20), with a name and the photo it was
     * showing when it was left. The first ("" , kept in "album") is always there.
     */
    data class PhotoSet(val id: String, val name: String, val current: String)

    fun photoSets(): List<PhotoSet> {
        val out = ArrayList<PhotoSet>()
        try {
            val a = org.json.JSONArray(prefs.getString("album_sets", "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(PhotoSet(o.optString("id"), o.optString("name"), o.optString("current")))
            }
        } catch (e: Exception) { }
        if (out.none { it.id == "" }) out.add(0, PhotoSet("", "My photos", ""))
        return out
    }

    fun savePhotoSets(sets: List<PhotoSet>) {
        val a = org.json.JSONArray()
        for (s in sets) a.put(org.json.JSONObject().put("id", s.id).put("name", s.name).put("current", s.current))
        prefs.edit().putString("album_sets", a.toString()).apply()
    }

    /** Sets you deleted, whose photos go the next time Pane starts (Undo takes one back out of here). */
    var setsTrash: Set<String>
        get() = prefs.getStringSet("album_trash", emptySet())?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("album_trash", HashSet(v)).apply()

    /** The set in use now ("" the first). */
    var albumSet: String
        get() = prefs.getString("album_set", "") ?: ""
        set(v) = prefs.edit().putString("album_set", v).apply()

    /** The file name of the album photo showing now. */
    var albumCurrent: String
        get() = prefs.getString("album_current", "") ?: ""
        set(v) = prefs.edit().putString("album_current", v).apply()
    /**
     * Where each album photo sits on the screen, if it was moved or sized (Place each photo): by file name,
     * how far it's zoomed in past filling the screen (1 = just fills it), and the point of the photo at the
     * screen's middle, as parts of its width and height. A photo with none is fitted as the Position setting says.
     */
    fun albumPlace(name: String): FloatArray? = try {
        val a = org.json.JSONObject(prefs.getString("album_place", "{}") ?: "{}").optJSONArray(name)
        if (a == null || a.length() < 3) null else FloatArray(3) { a.getDouble(it).toFloat() }
    } catch (e: Exception) { null }

    fun setAlbumPlace(name: String, p: FloatArray?) {
        val o = try { org.json.JSONObject(prefs.getString("album_place", "{}") ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
        if (p == null) o.remove(name) else o.put(name, org.json.JSONArray().put(p[0].toDouble()).put(p[1].toDouble()).put(p[2].toDouble()))
        prefs.edit().putString("album_place", o.toString()).apply()
    }

    /**
     * Each photo's own look, if you gave it one (Edit the look live, on This photo): dim %, blur and color by
     * file name. The rest use [lookBase].
     */
    var lookPerPhoto: Boolean
        get() = bool("album_look_each", true)
        set(v) = setBool("album_look_each", v)
    var lookBase: IntArray?
        get() = prefs.getString("album_look_base", null)?.split(',')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 3 }?.toIntArray()
        set(v) = prefs.edit().putString("album_look_base", v?.joinToString(",")).apply()

    fun photoLook(name: String): IntArray? = try {
        val a = org.json.JSONObject(prefs.getString("album_look", "{}") ?: "{}").optJSONArray(name)
        if (a == null || a.length() < 3) null else IntArray(3) { a.getInt(it) }
    } catch (e: Exception) { null }

    fun setPhotoLook(name: String, v: IntArray?) {
        val o = try { org.json.JSONObject(prefs.getString("album_look", "{}") ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
        if (v == null) o.remove(name) else o.put(name, org.json.JSONArray(v.toList()))
        prefs.edit().putString("album_look", o.toString()).apply()
    }

    fun clearPhotoLooks() = prefs.edit().remove("album_look").apply()

    /** The look as it is now, the way [photoLook] keeps it. */
    var lookNow: IntArray
        get() = intArrayOf(bdDim, bdBlur, bdTone)
        set(v) { bdDim = v[0]; bdBlur = v[1]; bdTone = v[2] }

    /** When the photo last changed (ms). */
    var albumAt: Long
        get() = prefs.getLong("album_at", 0L)
        set(v) = prefs.edit().putLong("album_at", v).apply()

    // ---- Develop: the first unlock each morning, home develops like a Polaroid
    var developMorning: Boolean
        get() = bool("develop_morning", true)
        set(v) = setBool("develop_morning", v)
    /** The last day it developed (yyyy-mm-dd). */
    var developDay: String
        get() = prefs.getString("develop_day", "") ?: ""
        set(v) = prefs.edit().putString("develop_day", v).apply()
    /** Install new builds found in the background on its own (when you're away from the home screen). */
    var autoUpdate: Boolean
        get() = bool("auto_update", false)
        set(v) = setBool("auto_update", v)
    /** Keep Vault (the password manager) up to date: it has no internet, so Pane fetches and installs its updates. */
    var vaultUpdates: Boolean
        get() = bool("vault_updates", true)
        set(v) = setBool("vault_updates", v)
    /** When Pane last looked for a newer Vault (on its own, or asked to). */
    var vaultCheckedAt: Long
        get() = prefs.getLong("vault_checked_at", 0L)
        set(v) = prefs.edit().putLong("vault_checked_at", v).apply()
    /** The build that last ran, to say "Updated to build N" once after an update. */
    var seenBuild: Long
        get() = prefs.getLong("seen_build", 0L)
        set(v) = prefs.edit().putLong("seen_build", v).apply()
    /** App opened by tapping the weather (a component key), or null = ask. */
    var weatherApp: String?
        get() = prefs.getString("weather_app", null)
        set(v) = put("weather_app", v)

    /** Glucose comes from Bug Tile, with no Dexcom login here. */
    var glucoseFromBug: Boolean
        get() = prefs.getBoolean("glucose_bug", false)
        set(v) = setBool("glucose_bug", v)
    /** How far back the glucose card looks: 3, 6 or 24 hours. */
    var glucoseSpan: Int
        get() = int("glucose_span", 3)
        set(v) = setInt("glucose_span", v)

    // Dexcom Share (the sharer's own account); the password is stored encrypted (see Secret).
    var dexcomUser: String?
        get() = prefs.getString("dexcom_user", null)
        set(v) = put("dexcom_user", v)
    var dexcomPass: String?
        get() = prefs.getString("dexcom_pass", null)
        set(v) = put("dexcom_pass", v)
    /** The Dexcom session (encrypted), kept so an update or restart doesn't have to sign in again. */
    var dexcomSession: String?
        get() = prefs.getString("dexcom_session", null)
        set(v) = put("dexcom_session", v)
    /** Dexcom's id for the account, so signing in again is one request instead of two. */
    var dexcomAccount: String?
        get() = prefs.getString("dexcom_account", null)
        set(v) = put("dexcom_account", v)
    /** The last reading and its graph (JSON), shown right away after a restart. */
    var dexcomLast: String?
        get() = prefs.getString("dexcom_last", null)
        set(v) = put("dexcom_last", v)
    /** When Pane last tried to sign in to Dexcom (ms), so sign-ins can't pile up. */
    var dexcomLoginAt: Long
        get() = prefs.getLong("dexcom_login_at", 0L)
        set(v) = prefs.edit().putLong("dexcom_login_at", v).apply()
    /** Sign-ins Dexcom turned down in a row. */
    var dexcomStrikes: Int
        get() = int("dexcom_strikes", 0)
        set(v) = setInt("dexcom_strikes", v)
    /** Turned down twice: no more automatic tries until it's retried by hand or signed in again. */
    var dexcomPaused: Boolean
        get() = bool("dexcom_paused", false)
        set(v) = setBool("dexcom_paused", v)

    // Gestures and layout
    var swipeDownShade: Boolean
        get() = bool("swipe_down_shade", true)
        set(v) = setBool("swipe_down_shade", v)
    var doubleTapLock: Boolean
        get() = bool("double_tap_lock", true)
        set(v) = setBool("double_tap_lock", v)
    /** Double-tap the dot to jump back to the last app. */
    var doubleTapDot: Boolean
        get() = bool("double_tap_dot", true)
        set(v) = setBool("double_tap_dot", v)
    var lockLayout: Boolean
        get() = bool("lock_layout", false)
        set(v) = setBool("lock_layout", v)
    /** 0 glass, 1 solid, 2 outline. */
    var ringStyle: Int
        get() = int("ring_style", 0)
        set(v) = setInt("ring_style", v)
    /** Font for ring names, labels, sheets and the open animation; index into [Fonts.clockNames]. */
    var appFont: Int
        get() = int("app_font", 0)
        set(v) = setInt("app_font", v)

    var contactsDeclined: Boolean
        get() = bool("contacts_declined", false)
        set(v) = setBool("contacts_declined", v)

    // Recently opened apps (newest first)
    /** When the phone last came off the charger, and its level then (the battery card's estimate). */
    var batUnplugAt: Long
        get() = prefs.getLong("bat_unplug_at", 0L)
        set(v) = prefs.edit().putLong("bat_unplug_at", v).apply()
    var batUnplugPct: Int
        get() = int("bat_unplug_pct", -1)
        set(v) = setInt("bat_unplug_pct", v)
    /** The scratchpad's words while it's open (kept if Pane restarts, or if Notes isn't installed). */
    var scratch: String
        get() = prefs.getString("scratch", "") ?: ""
        set(v) = prefs.edit().putString("scratch", v).apply()
    /** The backdrop follows the day: crisp mornings, a warm glow near sunset, deep and soft at night. */
    var filmStock: Boolean
        get() = bool("film_stock", true)
        set(v) = setBool("film_stock", v)
    /** The scratchpad's pen: which colour (0 cream, then the rings' colours, blue, pink) and how thick (0 fine … 3 bold). */
    var scratchColor: Int
        get() = int("scratch_color", 0)
        set(v) = setInt("scratch_color", v)
    var scratchSize: Int
        get() = int("scratch_size", 1)
        set(v) = setInt("scratch_size", v)

    /** Swipe left on the home screen for the scratchpad. */
    var scratchOn: Boolean
        get() = bool("scratch_on", true)
        set(v) = setBool("scratch_on", v)

    /** What's new in a build (from its release), kept so it shows without the network. */
    fun notesFor(build: Long): List<String>? {
        if (prefs.getLong("notes_build", 0L) != build) return null
        return prefs.getString("notes_text", null)?.split("\n")?.filter { it.isNotBlank() }
    }
    fun setNotes(build: Long, lines: List<String>) {
        prefs.edit().putLong("notes_build", build).putString("notes_text", lines.joinToString("\n")).apply()
    }

    /** The first-run tour has been seen (or skipped). */
    var tourDone: Boolean
        get() = bool("tour_done", false)
        set(v) = setBool("tour_done", v)
    /** Settings sections whose little intro has been read ("Got it"). */
    fun introSeen(page: Int): Boolean = prefs.getStringSet("intros_seen", emptySet())!!.contains(page.toString())
    fun markIntroSeen(page: Int) {
        val s = HashSet(prefs.getStringSet("intros_seen", emptySet())!!)
        s.add(page.toString())
        prefs.edit().putStringSet("intros_seen", s).apply()
    }

    /** Search's Recent row puts the newest app on the right (nearest a right thumb). */
    var recentsRight: Boolean
        get() = bool("recents_right", false)
        set(v) = setBool("recents_right", v)

    fun recents(): List<String> = (prefs.getString("recents", "") ?: "").split('\n').filter { it.isNotEmpty() }
    fun pushRecent(key: String) {
        val list = (listOf(key) + recents().filter { it != key }).take(12)
        prefs.edit().putString("recents", list.joinToString("\n")).apply()
    }

    // Folders live in a slot as "folder:<id>"
    fun folderId(ring: Int, index: Int): Int? = slot(ring, index)?.takeIf { it.startsWith("folder:") }?.substringAfter("folder:")?.toIntOrNull()
    fun folderName(id: Int): String = prefs.getString("folder_name_$id", null)?.ifBlank { null } ?: "Folder"
    fun setFolderName(id: Int, v: String) = prefs.edit().putString("folder_name_$id", v.trim()).apply()
    fun folderApps(id: Int): List<String> = (prefs.getString("folder_apps_$id", "") ?: "").split('\n').filter { it.isNotEmpty() }
    fun setFolderApps(id: Int, keys: List<String>) = prefs.edit().putString("folder_apps_$id", keys.joinToString("\n")).apply()
    fun newFolder(ring: Int, index: Int): Int {
        val id = int("folder_next", 1)
        setInt("folder_next", id + 1)
        setSlot(ring, index, "folder:$id")
        return id
    }

    /** Every app key already placed somewhere (quick arc, rings, folders). */
    fun placedKeys(): Set<String> {
        val out = HashSet<String>()
        for (i in 0 until MAX_QUICK) quick(i)?.let { out.add(it) }
        for (r in 0 until MAX_RINGS) for (j in 0 until MAX_SLOTS) {
            val v = slot(r, j) ?: continue
            if (v.startsWith("folder:")) v.substringAfter("folder:").toIntOrNull()?.let { out.addAll(folderApps(it)) } else out.add(v)
        }
        return out
    }

    fun rawName(ring: Int): String = prefs.getString("ring_$ring", "") ?: ""
    fun name(ring: Int): String = rawName(ring).trim().ifEmpty { Retro.DEFAULT_NAMES[ring] }
    fun setName(ring: Int, value: String) = prefs.edit().putString("ring_$ring", value.trim()).apply()

    fun slot(ring: Int, index: Int): String? = prefs.getString("slot_${ring}_$index", null)
    fun setSlot(ring: Int, index: Int, key: String?) = put("slot_${ring}_$index", key)

    fun quick(index: Int): String? = prefs.getString("quick_$index", null)
    fun setQuick(index: Int, key: String?) = put("quick_$index", key)

    private fun put(k: String, v: String?) {
        val e = prefs.edit()
        if (v == null) e.remove(k) else e.putString(k, v)
        e.apply()
    }

    fun anySlotFilled(): Boolean =
        (0 until ringCount).any { r -> (0 until slotCount).any { j -> slot(r, j) != null } } ||
            (0 until MAX_QUICK).any { quick(it) != null }

    /** How many times each app was opened from here (ranks search results). */
    fun launchCount(key: String): Int = int("uses_$key", 0)
    fun bumpLaunch(key: String) = setInt("uses_$key", launchCount(key) + 1)
    fun launchCounts(): Map<String, Int> = prefs.all.filterKeys { it.startsWith("uses_") }
        .mapNotNull { (k, v) -> (v as? Int)?.let { k.removePrefix("uses_") to it } }.toMap()

    // Glucose lines (mg/dL)
    var glucoseLow: Int
        get() = int("glucose_low", 70)
        set(v) = setInt("glucose_low", v)
    var glucoseHigh: Int
        get() = int("glucose_high", 180)
        set(v) = setInt("glucose_high", v)

    /** 0 off, 1 after sunset, 2 always. */
    var nightMode: Int
        get() = int("night_mode", 0)
        set(v) = setInt("night_mode", v)
    /** Last known rough location (from the weather), for sunset times. NaN = unknown. */
    var lastLat: Float
        get() = prefs.getFloat("last_lat", Float.NaN)
        set(v) = prefs.edit().putFloat("last_lat", v).apply()
    var lastLon: Float
        get() = prefs.getFloat("last_lon", Float.NaN)
        set(v) = prefs.edit().putFloat("last_lon", v).apply()

    /** Ring colors: 0 retro palette, 1 picked from the backdrop photo. */
    var ringPalette: Int
        get() = int("ring_palette", 0)
        set(v) = setInt("ring_palette", v)
    /** A color you picked for one ring (0 = automatic). */
    fun ringColor(ring: Int): Int = int("ring_color_$ring", 0)
    fun setRingColor(ring: Int, color: Int) = if (color == 0) prefs.edit().remove("ring_color_$ring").apply() else setInt("ring_color_$ring", color)

    /** Everything except the Dexcom login, as JSON (for backing up to a file). */
    fun exportJson(): org.json.JSONObject {
        val out = org.json.JSONObject()
        for ((k, v) in prefs.all) {
            if (k.startsWith("dexcom_") || k in setOf("weather_cache", "weather_time", "weather_json", "verse_text", "verse_day", "look_sig", "subject_sig", "album_trash", "notes_text")) continue
            out.put(k, pack(v) ?: continue)
        }
        return out
    }

    /** One setting with its kind, so it comes back as the same kind. */
    private fun pack(v: Any?): org.json.JSONObject? {
        val o = org.json.JSONObject()
        return when (v) {
            is Boolean -> o.put("t", "b").put("v", v)
            is Int -> o.put("t", "i").put("v", v)
            is Long -> o.put("t", "l").put("v", v)
            is Float -> o.put("t", "f").put("v", v.toDouble())
            is String -> o.put("t", "s").put("v", v)
            is Set<*> -> o.put("t", "set").put("v", org.json.JSONArray(v.map { it.toString() }))
            else -> null
        }
    }

    private fun unpack(e: android.content.SharedPreferences.Editor, k: String, o: org.json.JSONObject): Boolean {
        when (o.optString("t")) {
            "b" -> e.putBoolean(k, o.optBoolean("v"))
            "i" -> e.putInt(k, o.optInt("v"))
            "l" -> e.putLong(k, o.optLong("v"))
            "f" -> e.putFloat(k, o.optDouble("v").toFloat())
            "s" -> e.putString(k, o.optString("v"))
            "set" -> {
                val a = o.optJSONArray("v") ?: return false
                e.putStringSet(k, (0 until a.length()).map { a.optString(it) }.toHashSet())
            }
            else -> return false
        }
        return true
    }

    /**
     * Replaces the layout and settings with a backup (keeps the Dexcom login). [keepPhotos]: the backup came
     * without its photos, so the photo sets, what's in them and the profiles on this phone stay as they are.
     * Returns how many values were restored.
     */
    fun importJson(json: org.json.JSONObject, keepPhotos: Boolean): Int {
        fun stays(k: String) = k.startsWith("dexcom_") || k == "glucose_bug" || keepPhotos && (k.startsWith("album_") || k.startsWith("profile"))
        val e = prefs.edit()
        for (k in prefs.all.keys) if (!stays(k)) e.remove(k)
        var n = 0
        for (k in json.keys()) {
            if (stays(k)) continue
            val o = json.optJSONObject(k) ?: continue
            if (unpack(e, k, o)) n++
        }
        e.commit()
        return n
    }

    /** Websites added as apps (see WebApps), as JSON. */
    var webAppsJson: String
        get() = prefs.getString("web_apps", "[]") ?: "[]"
        set(v) = prefs.edit().putString("web_apps", v).apply()

    // Daily verse: 0 off, 1 World English Bible, 2 King James, 3 NIV. Today's verse is kept here.
    var verseMode: Int
        get() = int("verse_mode", 3)
        set(v) = setInt("verse_mode", v)
    var verseDay: Int
        get() = int("verse_day", 0)
        set(v) = setInt("verse_day", v)
    var verseFor: Int
        get() = int("verse_for", 0)
        set(v) = setInt("verse_for", v)
    var verseText: String?
        get() = prefs.getString("verse_text", null)
        set(v) = put("verse_text", v)
    var verseRef: String?
        get() = prefs.getString("verse_ref", null)
        set(v) = put("verse_ref", v)
    var verseUsfm: String?
        get() = prefs.getString("verse_usfm", null)
        set(v) = put("verse_usfm", v)

    // Backdrop look: dim %, grain level (0–3), blur (0 off, 1 soft, 2 dreamy), color tone,
    // vignette, and which part of the photo to show (0 center, 1 higher, 2 lower).
    var bdDim: Int
        get() = int("bd_dim", 55)
        set(v) = setInt("bd_dim", v)
    var bdGrain: Int
        get() = int("bd_grain", 1)
        set(v) = setInt("bd_grain", v)
    var bdBlur: Int
        get() = int("bd_blur", 0)
        set(v) = setInt("bd_blur", v)
    var bdTone: Int
        get() = int("bd_tone", 0)
        set(v) = setInt("bd_tone", v)
    var bdVignette: Boolean
        get() = bool("bd_vignette", false)
        set(v) = setBool("bd_vignette", v)
    var bdFocus: Int
        get() = int("bd_focus", 0)
        set(v) = setInt("bd_focus", v)
    /** A soft shade behind the clock, info and verse on a photo: 0 auto (only when it's bright), 1 soft, 2 strong, 3 off. */
    var textShade: Int
        get() = int("text_shade", 0)
        set(v) = setInt("text_shade", v)
    /** Tuck the clock behind the photo's subject (when it reaches up there). */
    var clockBehind: Boolean
        get() = bool("clock_behind", true)
        set(v) = setBool("clock_behind", v)
    /** Which saved photo the subject outline was worked out for. */
    var subjectSig: String
        get() = prefs.getString("subject_sig", "") ?: ""
        set(v) = prefs.edit().putString("subject_sig", v).apply()
    /** Raindrops, fog and a sunset glow on the photo, following the weather. */
    var weatherGlass: Boolean
        get() = bool("weather_glass", true)
        set(v) = setBool("weather_glass", v)
    // How the weather on the glass looks.
    /** How many drops, 0–100. */
    var rainAmount: Int
        get() = int("rain_amount", 50)
        set(v) = setInt("rain_amount", v)
    /** Drop size: 0 small, 1 medium, 2 large. */
    var rainSize: Int
        get() = int("rain_size", 1)
        set(v) = setInt("rain_size", v)
    /** How often a drop runs down: 0 rarely, 1 sometimes, 2 often. */
    var rainRuns: Int
        get() = int("rain_runs", 1)
        set(v) = setInt("rain_runs", v)
    var rainTrails: Boolean
        get() = bool("rain_trails", true)
        set(v) = setBool("rain_trails", v)
    /** How much the drops catch the light: 0 subtle, 1 normal, 2 bright. */
    var rainShine: Int
        get() = int("rain_shine", 1)
        set(v) = setInt("rain_shine", v)
    /** Fog haze: 0 light, 1 medium, 2 thick. */
    var fogLevel: Int
        get() = int("fog_level", 1)
        set(v) = setInt("fog_level", v)
    /** Sunset glow: 0 off, 1 soft, 2 warm. */
    var sunsetGlow: Int
        get() = int("sunset_glow", 1)
        set(v) = setInt("sunset_glow", v)
    /** Blur the photo while you hold the dot: 0 off, 1 soft, 2 strong. */
    var holdBlur: Int
        get() = int("hold_blur", 1)
        set(v) = setInt("hold_blur", v)
    /** What the saved, already-graded copy of the photo was made with. */
    var lookSig: String
        get() = prefs.getString("look_sig", "") ?: ""
        set(v) = prefs.edit().putString("look_sig", v).apply()

    // ---- Undo: a copy of the layout (what's in each slot and quick spot, folders, hidden apps, icon picks).
    private val layoutKey = Regex("^(slot_\\d+_\\d+|quick_\\d+|folder_(name|apps)_\\d+|iconov_.*|hidden_apps)$")
    private fun isLayoutKey(k: String) = layoutKey.matches(k)

    fun layoutSnapshot(): Map<String, Any?> = prefs.all.filterKeys { isLayoutKey(it) }.mapValues { (_, v) ->
        if (v is Set<*>) HashSet(v) else v
    }

    fun restoreLayout(snap: Map<String, Any?>) {
        val e = prefs.edit()
        for (k in prefs.all.keys) if (isLayoutKey(k)) e.remove(k)
        for ((k, v) in snap) when (v) {
            is String -> e.putString(k, v)
            is Int -> e.putInt(k, v)
            is Boolean -> e.putBoolean(k, v)
            is Float -> e.putFloat(k, v)
            is Long -> e.putLong(k, v)
            is Set<*> -> e.putStringSet(k, v.map { it.toString() }.toHashSet())
        }
        e.apply()
    }

    /** Calendars you've hidden from (or brought back into) the home calendar page, by calendar id. */
    var calHidden: Set<String>
        get() = prefs.getStringSet("cal_hidden", emptySet())?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("cal_hidden", HashSet(v)).apply()
    /** Events counted down to on the home screen (JSON). */
    var countdownsJson: String
        get() = prefs.getString("countdowns", "[]") ?: "[]"
        set(v) = prefs.edit().putString("countdowns", v).apply()
    /** Home text layout: 0 tidy (one "now" line that takes turns, the verse low beside the dot), 1 classic. */
    var homeLayout: Int
        get() = int("home_layout", 0)
        set(v) = setInt("home_layout", v)
    /** The grid while arranging home widgets (index into HomeWidgets.GRIDS). */
    var homeGrid: Int
        get() = int("home_grid", 0)
        set(v) = setInt("home_grid", v)
    /** How keenly pieces snap while arranging (index into HomeWidgets.SNAP_NAMES; 2 = normal). */
    var homeSnap: Int
        get() = int("home_snap", 2)
        set(v) = setInt("home_snap", v)
    /** Pieces dragged up against each other join into one pill. */
    var joinPills: Boolean
        get() = prefs.getBoolean("join_pills", true)
        set(v) = prefs.edit().putBoolean("join_pills", v).apply()
    /** Your home widget layout (JSON; empty = the built-in layout). */
    var homeWidgetsJson: String
        get() = prefs.getString("home_widgets", "") ?: ""
        set(v) = prefs.edit().putString("home_widgets", v).apply()
    /** Custom shade behind text, as an opacity percent. */
    var shadeOpacity: Int
        get() = int("shade_opacity", 35)
        set(v) = setInt("shade_opacity", v)
    /** Shade busier days darker in the calendar. */
    var calShade: Boolean
        get() = bool("cal_shade", false)
        set(v) = setBool("cal_shade", v)
    var calShown: Set<String>
        get() = prefs.getStringSet("cal_shown", emptySet())?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("cal_shown", HashSet(v)).apply()

    var hidden: Set<String>
        get() = prefs.getStringSet("hidden_apps", emptySet())?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("hidden_apps", HashSet(v)).apply()

    companion object {
        const val MAX_RINGS = 5
        const val MAX_SLOTS = 7
        const val MAX_QUICK = 10 // two sets of five
    }
}

package tv.latentdiffusion.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Whole homes to switch between: each profile holds its own rings and apps, widgets, look and photo set. The one
 * in use is simply home as it is now; it's written down when you leave it and put back when you return. A
 * profile can come in by itself at a time of day, and stays until another one's time comes (or you switch).
 */
object Profiles {
    /** [from]: minutes after midnight it comes in by itself, or -1 for only by hand. */
    class Profile(val id: String, val name: String, val from: Int)

    const val MAX = 6
    /** When a profile can come in: by hand, or at one of these times. */
    val TIMES = intArrayOf(-1, 6 * 60, 9 * 60, 13 * 60, 17 * 60, 20 * 60, 22 * 60)
    val TIME_NAMES = listOf("By hand", "6 AM", "9 AM", "1 PM", "5 PM", "8 PM", "10 PM")

    /** The settings that belong to a profile; everything else (accounts, search, feel, updates) is shared. */
    private val MINE = Regex(
        "slot_\\d+_\\d+|quick_\\d+|folder_(name|apps)_\\d+|ring_\\d+|ring_color_\\d+|ring_count|ring_palette|ring_size|ring_style|slot_count|" +
            "quick_count|quick_sets|anchor_(x|y|right)|home_widgets|home_layout|backdrop|bd_\\w+|text_shade|shade_opacity|clock_behind|clock_font|" +
            "app_font|film_stock|hold_blur|weather_glass|rain_\\w+|fog_level|sunset_glow|night_mode|hide_status_bar|icon_style|icon_fit|icon_tint|" +
            "iconov_.*|verse_mode|album_set|album_current|album_every|album_shuffle|album_look_base")

    fun list(store: Store): List<Profile> {
        val out = ArrayList<Profile>()
        try {
            val a = JSONArray(store.profilesJson)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Profile(o.optString("id"), o.optString("name"), o.optInt("from", -1)))
            }
        } catch (e: Exception) { }
        if (out.none { it.id == "" }) out.add(0, Profile("", "Everyday", -1))
        return out
    }

    fun save(store: Store, all: List<Profile>) {
        val a = JSONArray()
        for (p in all) a.put(JSONObject().put("id", p.id).put("name", p.name).put("from", p.from))
        store.profilesJson = a.toString()
    }

    fun edit(store: Store, id: String, change: (Profile) -> Profile) = save(store, list(store).map { if (it.id == id) change(it) else it })

    /** Where a profile's own backdrop is kept while another is in use (when it isn't one of a set's photos). */
    private fun photo(ctx: Context, id: String) = File(File(ctx.filesDir, "profiles").apply { mkdirs() }, "${id.ifEmpty { "everyday" }}.jpg")

    /** Writes home as it is now down as the profile in use. */
    fun keep(ctx: Context, store: Store, backdrop: File) {
        store.setProfileSnap(store.profile, store.pick(MINE))
        val f = photo(ctx, store.profile)
        // Its photo is the set's own, or on its own: then the file itself is kept too.
        if (store.backdrop == 2 && store.albumCurrent.isEmpty() && backdrop.exists()) try { backdrop.copyTo(f, overwrite = true) } catch (e: Exception) { }
        else f.delete()
    }

    /** What putting profile [id] back needs done with the photo afterwards. */
    class Back(val set: String?, val current: String, val photo: File?, val fontChanged: Boolean)

    /** Puts profile [id]'s settings in place of the current ones. Null if it has none written down. */
    fun put(ctx: Context, store: Store, id: String): Back? {
        val snap = store.profileSnap(id) ?: return null
        val font = store.appFont
        val set = snap.optJSONObject("album_set")?.optString("v") ?: ""
        val cur = snap.optJSONObject("album_current")?.optString("v") ?: ""
        // Which photo set, and the photo in it, are switched by home itself (each set remembers where it was).
        snap.remove("album_set")
        snap.remove("album_current")
        store.putBack(MINE, snap, except = setOf("album_set", "album_current"))
        return Back(set.takeIf { s -> store.photoSets().any { it.id == s } }, cur, photo(ctx, id).takeIf { it.exists() }, store.appFont != font)
    }

    /** The profile whose time last came: its id and when that was (ms), or null if none comes in by itself. */
    fun due(store: Store, now: Long = System.currentTimeMillis()): Pair<String, Long>? {
        val zone = ZoneId.systemDefault()
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        var best: Pair<String, Long>? = null
        for (p in list(store)) {
            if (p.from < 0) continue
            for (day in listOf<LocalDate>(today.minusDays(1), today)) {
                val at = day.atTime(p.from / 60, p.from % 60).atZone(zone).toInstant().toEpochMilli()
                if (at <= now && (best == null || at > best.second)) best = p.id to at
            }
        }
        return best
    }

    /** The layouts of the profiles not in use. */
    fun layouts(store: Store): List<String> = list(store).filter { it.id != store.profile }
        .mapNotNull { store.profileSnap(it.id)?.optJSONObject("home_widgets")?.optString("v") }

    /** Android widgets that profiles not in use still have on them (so they're not thrown away). */
    fun widgetIds(store: Store): Set<Int> {
        val out = HashSet<Int>()
        for (json in layouts(store)) {
            try {
                val a = JSONObject(json).getJSONArray("p")
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    if (o.optInt("t") == HomeWidgets.APPWIDGET) out.add(o.optJSONObject("opt")?.optInt("id", -1) ?: -1)
                }
            } catch (e: Exception) { }
        }
        return out
    }

    /** Forgets what deleted profiles left behind (when Bloom starts, so Undo has had its chance). */
    fun sweep(ctx: Context, store: Store) {
        val ids = list(store).map { it.id }.toSet()
        store.dropProfileSnaps(ids)
        val names = ids.map { photo(ctx, it).name }.toSet()
        File(ctx.filesDir, "profiles").listFiles()?.forEach { if (it.name !in names) it.delete() }
    }
}

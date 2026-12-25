package tv.latentdiffusion.launcher

import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks this repo's GitHub Releases for a newer build, downloads it, and installs it over itself.
 * Pane declares UPDATE_PACKAGES_WITHOUT_USER_ACTION and installs with USER_ACTION_NOT_REQUIRED, so Android lets
 * it update itself with no install screen (once "Install unknown apps" is allowed for it). If Android still wants
 * a tap (an older build doing the installing, or a rule change), InstallReceiver shows the system's screen.
 * Needs the repo's releases to be readable without signing in (a public repo).
 */
object Updater {
    // GitHub keeps redirecting the old repo name, so this keeps working if the repo is renamed.
    private const val REPO = "https://api.github.com/repos/TheProbyte/pane"
    private const val LATEST = "$REPO/releases/latest"
    private const val EVERY_MS = 3L * 60 * 60 * 1000

    @Volatile private var busy = false
    /** What it's busy with, said if you ask meanwhile. */
    @Volatile private var doing = "Checking…"
    /** An update downloaded in the background, waiting until you leave the home screen to install. */
    @Volatile private var pending: File? = null
    /** You asked while a check or download was already going by itself: answered as soon as that's done. */
    @Volatile private var asked: Asked? = null
    private class Asked(val report: (String) -> Unit, val onFound: ((Found) -> Unit)?, val install: Boolean)

    /** Installs a waiting update. Called when the launcher goes to the background (an app opens, the screen turns off). */
    fun installPending(ctx: Context) {
        val f = pending ?: return
        pending = null
        if (f.exists()) install(ctx.applicationContext, f, null)
    }

    fun versionName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    private fun versionCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** A newer build on GitHub: its number, where its APK is, and what's new in it. */
    class Found(val build: Long, val url: String, val notes: List<String> = emptyList())

    /**
     * The "What's new" lines from a release's notes: the bullet lines CI writes under "## What's new"
     * (one per change since the build before).
     */
    fun notesFrom(body: String): List<String> {
        val lines = body.lines()
        val start = lines.indexOfFirst { it.trim().equals("## What's new", ignoreCase = true) }
        if (start < 0) return emptyList()
        return lines.drop(start + 1).takeWhile { !it.startsWith("## ") }
            .map { it.trim() }.filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() }.filter { it.isNotEmpty() }
    }

    /** What's new in build [build] (this one, usually), from its release page; null if it can't be reached. Call off the main thread. */
    fun notesFor(build: Long): List<String>? = try {
        notesFrom(JSONObject(get("$REPO/releases/tags/build-$build")).optString("body"))
    } catch (e: Exception) {
        null
    }

    /** Fetches [build]'s notes in the background, keeps them, then hands them to [done] on the main thread. */
    fun loadNotes(store: Store, build: Long, done: (List<String>) -> Unit) {
        val have = store.notesFor(build)
        if (have != null) { done(have); return }
        val main = Handler(Looper.getMainLooper())
        Thread {
            val n = notesFor(build)
            if (n != null) store.setNotes(build, n)
            main.post { done(n ?: emptyList()) }
        }.start()
    }

    /** The newest build seen on the last check, when it's newer than this one (shown in Settings). */
    @Volatile var found: Found? = null
        private set

    fun build(ctx: Context): Long = versionCode(ctx)

    /**
     * Looks for a newer build. Asked for ([report] given): says what it found and hands a newer build to
     * [onFound] (Settings asks "Update?"). On its own: every few hours; [auto] = download it now and install it
     * the next time you leave the home screen, otherwise just tell [onFound].
     */
    fun check(ctx: Context, force: Boolean, report: ((String) -> Unit)? = null, auto: Boolean = false, onFound: ((Found) -> Unit)? = null) {
        val app = ctx.applicationContext
        val prefs = app.getSharedPreferences("kade_launcher", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("last_update_check", 0L) < EVERY_MS) return
        if (busy) {
            if (report != null) { asked = Asked(report, onFound, install = false); report(doing) }
            return
        }
        busy = true
        doing = "Checking…"
        prefs.edit().putLong("last_update_check", now).apply()
        val main = Handler(Looper.getMainLooper())
        report?.invoke("Checking…")
        Thread {
            try {
                val json = JSONObject(get(LATEST))
                val remote = json.optString("tag_name").substringAfter("build-").toLongOrNull() ?: 0L
                if (remote <= versionCode(app)) {
                    found = null
                    main.post { report?.invoke("You're on the latest version (build ${versionCode(app)}).") }
                } else {
                    val assets = json.getJSONArray("assets")
                    var url: String? = null
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
                    }
                    if (url == null) throw IllegalStateException("no apk")
                    val f = Found(remote, url, notesFrom(json.optString("body")))
                    found = f
                    if (report == null && auto) {
                        // Found on its own with "Update by itself" on: fetch it now, install when you're away from home.
                        doing = "Downloading build $remote…"
                        val file = File(app.cacheDir, "update.apk")
                        pending = null
                        download(url, file)
                        main.post {
                            val a = asked
                            asked = null
                            if (a?.install == true) install(app, file, a.report) else {
                                pending = file
                                a?.report?.invoke("Build $remote is ready.")
                                a?.onFound?.invoke(f)
                            }
                        }
                    } else {
                        main.post {
                            report?.invoke("Build $remote is ready.")
                            onFound?.invoke(f)
                        }
                    }
                }
            } catch (e: Exception) {
                // GitHub only answers so many questions an hour from one network (a phone carrier's is shared).
                val words = if (e.message == "HTTP 403" || e.message == "HTTP 429") "GitHub is busy for this network. Try again in a while, or on Wi-Fi."
                    else "Couldn't reach the updates page."
                main.post { report?.invoke(words); asked?.report?.invoke(words); asked = null }
            } finally {
                busy = false
            }
            // Asked during a check that had nothing to download: the same answer.
            main.post {
                val a = asked ?: return@post
                if (busy) return@post
                asked = null
                val f = found
                a.report(if (f != null) "Build ${f.build} is ready." else "You're on the latest version (build ${versionCode(app)}).")
                if (f != null) a.onFound?.invoke(f)
            }
        }.start()
    }

    /** "Update": downloads [f] and installs it over Pane, which then restarts by itself. */
    fun update(ctx: Context, f: Found, report: ((String) -> Unit)? = null) {
        if (busy) {
            // It's already coming down by itself: this installs it as soon as it's here.
            if (report != null) { asked = Asked(report, null, install = true); report(doing) }
            return
        }
        val app = ctx.applicationContext
        // Already here, waiting for you to leave home: no need to fetch it again.
        pending?.takeIf { it.exists() && buildOf(app, it) == f.build }?.let {
            pending = null
            install(app, it, report ?: {})
            return
        }
        busy = true
        doing = "Downloading build ${f.build}…"
        val main = Handler(Looper.getMainLooper())
        report?.invoke(doing)
        Thread {
            try {
                val file = File(app.cacheDir, "update.apk")
                download(f.url, file)
                main.post { install(app, file, report ?: {}) }
            } catch (e: Exception) {
                main.post { report?.invoke("The download didn't finish. Try again in a moment.") }
            } finally {
                busy = false
                asked = null
            }
        }.start()
    }

    private fun buildOf(ctx: Context, apk: File): Long =
        try { ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.longVersionCode ?: -1L } catch (e: Exception) { -1L }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "Pane")
        c.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        return c
    }

    private fun get(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun download(url: String, to: File) {
        var c = open(url)
        // Follow GitHub's redirect to its file host by hand, in case the hop isn't followed.
        var hops = 0
        while (c.responseCode in 300..399 && hops < 5) {
            val next = c.getHeaderField("Location") ?: break
            c.disconnect()
            c = open(next)
            hops++
        }
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            c.inputStream.use { input -> to.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
    }

    private fun install(ctx: Context, apk: File, report: ((String) -> Unit)?) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            // In the background (nobody asked just now): keep it waiting rather than pop a settings screen up.
            if (report == null) { pending = apk; return }
            report.invoke("Allow Pane to install updates, then check again.")
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { ctx.startActivity(i) } catch (e: Exception) { }
            return
        }
        try {
            val installer = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("update.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val status = Intent(ctx, InstallReceiver::class.java)
                val pending = PendingIntent.getBroadcast(
                    ctx, id, status, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
            report?.invoke("Installing… Pane restarts by itself in a moment.")
        } catch (e: Exception) {
            report?.invoke("Update failed to install.")
        }
    }

    /** Paints the home-screen wallpaper the launcher's background color, so going home doesn't flash the old one. */
    /**
     * Makes the system (home) wallpaper an exact copy of the home screen's background. Android
     * shows the wallpaper while it animates an app closing, so the app shrinks over your photo
     * and the home screen appears on top with nothing changing underneath.
     */
    fun matchWallpaper(ctx: Context, photo: Bitmap?, mode: Int, done: ((Boolean, Int) -> Unit)? = null) {
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        val bounds = try {
            ctx.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        } catch (e: Exception) {
            null
        }
        val w = bounds?.width() ?: ctx.resources.displayMetrics.widthPixels
        val h = bounds?.height() ?: ctx.resources.displayMetrics.heightPixels
        Thread {
            val id = try {
                val bmp = HomeBackdrop.render(photo, mode, w, h)
                val wm = WallpaperManager.getInstance(app)
                try { wm.suggestDesiredDimensions(w, h) } catch (e: Exception) { }
                wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM)
            } catch (e: Exception) {
                0
            }
            main.post { done?.invoke(id > 0, id) }
        }.start()
    }
}

class InstallReceiver : BroadcastReceiver() {
    companion object {
        /** Which app the install was for, when it isn't Pane itself (Vault). */
        const val EXTRA_APP = "tv.latentdiffusion.launcher.INSTALL_APP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { context.startActivity(confirm) } catch (e: Exception) { }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Pane restarts itself after its own update; another app (Vault) just says it's done.
                intent.getStringExtra(EXTRA_APP)?.let { Toast.makeText(context, "$it updated", Toast.LENGTH_SHORT).show() }
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"
                val app = intent.getStringExtra(EXTRA_APP)
                val what = if (app != null) "$app's update" else "Update"
                Toast.makeText(context, "$what didn't install: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}

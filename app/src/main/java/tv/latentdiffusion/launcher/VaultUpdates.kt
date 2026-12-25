package tv.latentdiffusion.launcher

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateUtils
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps Vault (the password manager, which has no internet on purpose) up to date for it.
 *
 * By itself: every hour or so Pane looks at Vault's public releases; a newer Vault is downloaded in
 * the background and installed the next time the home screen is showing, so never while you're in
 * Vault. By hand: Settings › Updates › "Check for Vault updates" looks right away and says what it
 * finds, and installs a newer Vault there and then.
 *
 * Before installing, Pane checks the download is Vault, newer, and signed with the same key as the
 * Vault on the phone (Android checks that too, and refuses anything else). The first time, Android
 * asks you to confirm (Pane isn't yet the app that installed Vault); after that it's quiet.
 */
object VaultUpdates {
    const val PKG = "com.theprobyte.vault"
    private const val LATEST = "https://api.github.com/repos/TheProbyte/vault/releases/latest"
    private const val EVERY_MS = 60L * 60 * 1000

    @Volatile private var busy = false

    private fun file(ctx: Context) = File(ctx.cacheDir, "vault-update.apk")

    /** Vault's build number, or null when it isn't on this phone. */
    fun installedBuild(ctx: Context): Long? = try {
        ctx.packageManager.getPackageInfo(PKG, 0).longVersionCode
    } catch (e: Exception) {
        null
    }

    /** The line under "Check for Vault updates": the version you have, and when Pane last looked. */
    fun summary(ctx: Context, store: Store): String {
        val name = try { ctx.packageManager.getPackageInfo(PKG, 0).versionName } catch (e: Exception) { null } ?: "?"
        val at = store.vaultCheckedAt
        val looked = if (at <= 0L) "not checked yet"
            else "checked " + DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
        return "You have Vault $name · $looked"
    }

    /** On its own, about once an hour (when Vault is installed and the setting is on): fetch a newer Vault. */
    fun check(ctx: Context, store: Store) {
        if (!store.vaultUpdates) return
        val now = System.currentTimeMillis()
        // One already downloaded waits for the home screen; no need to fetch it again.
        if (busy || file(ctx).exists() || now - store.vaultCheckedAt < EVERY_MS) return
        look(ctx.applicationContext, store, null)
    }

    /** "Check for Vault updates": look now, say what's found, and install a newer Vault right away. */
    fun checkNow(ctx: Context, store: Store, report: (String) -> Unit) {
        if (busy) { report("Already looking for Vault updates…"); return }
        look(ctx.applicationContext, store, report)
    }

    private fun look(app: Context, store: Store, report: ((String) -> Unit)?) {
        val have = installedBuild(app)
        if (have == null) { report?.invoke("Vault isn't on this phone."); return }
        busy = true
        store.vaultCheckedAt = System.currentTimeMillis()
        val main = Handler(Looper.getMainLooper())
        val say: (String) -> Unit = { m -> if (report != null) main.post { report(m) } }
        say("Looking for Vault updates…")
        Thread {
            try {
                val json = JSONObject(get(LATEST))
                val remote = json.optString("tag_name").substringAfter("build-").toLongOrNull() ?: 0L
                if (remote <= have) {
                    file(app).delete()
                    say("Vault is up to date (0.1.$have).")
                    return@Thread
                }
                val assets = json.getJSONArray("assets")
                var url: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
                }
                if (url == null) { say("Vault 0.1.$remote is out, but its download isn't up yet. Try again in a few minutes."); return@Thread }
                say("Downloading Vault 0.1.$remote…")
                val f = file(app)
                download(url, f)
                if (!fits(app, f)) {
                    f.delete()
                    say("That download wasn't signed with Vault's own key, so it was left alone.")
                    return@Thread
                }
                // Asked for: install now. On its own: it waits for the home screen (see installWaiting).
                if (report != null) main.post { install(app, f, remote, report) }
            } catch (e: Exception) {
                say("Couldn't reach Vault's updates page. Check you're online and try again.")
            } finally {
                busy = false
            }
        }.start()
    }

    /**
     * The home screen is showing (so Vault isn't): install a Vault update downloaded earlier. It's kept
     * as a file, so it's still found after Android closes Pane in the background.
     */
    fun installWaiting(ctx: Context, store: Store) {
        if (busy || !store.vaultUpdates) return
        val app = ctx.applicationContext
        val f = file(app)
        if (!f.exists()) return
        // Not allowed to install apps yet: keep it for later rather than pop a settings screen up.
        if (!app.packageManager.canRequestPackageInstalls()) return
        install(app, f, null, null)
    }

    private fun install(app: Context, f: File, build: Long?, report: ((String) -> Unit)?) {
        if (!app.packageManager.canRequestPackageInstalls()) {
            // Keep the download; the next check (or going home, once allowed) installs it.
            report?.invoke("Allow Pane to install apps, then check again.")
            if (report != null) {
                val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { app.startActivity(i) } catch (e: Exception) { }
            }
            return
        }
        if (!fits(app, f)) { f.delete(); report?.invoke("Vault is up to date."); return }
        try {
            val installer = app.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(PKG)
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("vault.apk", 0, f.length()).use { out ->
                    f.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val status = Intent(app, InstallReceiver::class.java).putExtra(InstallReceiver.EXTRA_APP, "Vault")
                val pending = PendingIntent.getBroadcast(app, id, status, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
            report?.invoke("Installing Vault${if (build != null) " 0.1.$build" else ""}… If Android asks, tap Update.")
        } catch (e: Exception) {
            report?.invoke("Vault's update didn't install. Try again in a moment.")
        } finally {
            f.delete()
        }
    }

    /** The download is Vault, newer than the one on the phone, and signed with the same key. */
    private fun fits(ctx: Context, apk: File): Boolean = try {
        val pm = ctx.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val incoming: PackageInfo? = pm.getPackageArchiveInfo(apk.path, flags)
        val installed = pm.getPackageInfo(PKG, flags)
        val a = incoming?.signingInfo?.apkContentsSigners?.toSet()
        val b = installed.signingInfo?.apkContentsSigners?.toSet()
        incoming != null && incoming.packageName == PKG && incoming.longVersionCode > installed.longVersionCode &&
            !a.isNullOrEmpty() && a == b
    } catch (e: Exception) {
        false
    }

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
        // Into a side file first, so a half-finished download is never taken for a whole one.
        val part = File(to.path + ".part")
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
            c.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            if (!part.renameTo(to)) throw IllegalStateException("rename")
        } finally {
            c.disconnect()
            part.delete()
        }
    }
}

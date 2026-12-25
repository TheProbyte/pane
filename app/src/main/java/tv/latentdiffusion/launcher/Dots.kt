package tv.latentdiffusion.launcher

import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Which apps have something waiting in the notification shade, for the small dots on apps and rings. Only the
 * app's name is ever looked at, never what a notification says, and nothing is kept.
 */
object Dots {
    @Volatile private var waiting: Set<String> = emptySet()
    /** Told on the main thread when an app gains or loses its dot. */
    var onChange: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    private fun key(pkg: String, user: UserHandle) = "$pkg|${user.hashCode()}"

    fun has(app: AppEntry) = !app.isShortcut && !app.isWeb && key(app.component.packageName, app.user) in waiting

    internal fun set(now: Set<String>) {
        if (now == waiting) return
        waiting = now
        main.post { onChange?.invoke() }
    }

    /** What counts: something you could swipe away, from an app allowed to show dots. */
    internal fun counts(n: StatusBarNotification, ranking: NotificationListenerService.RankingMap?): Boolean {
        if (n.isOngoing || !n.isClearable) return false
        if (n.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false
        val r = NotificationListenerService.Ranking()
        return ranking?.getRanking(n.key, r) != true || r.canShowBadge()
    }

    internal fun keyOf(n: StatusBarNotification) = key(n.packageName, n.user)

    /** Screenshots only. */
    internal fun demo(apps: List<AppEntry>) = set(apps.map { key(it.component.packageName, it.user) }.toSet())
}

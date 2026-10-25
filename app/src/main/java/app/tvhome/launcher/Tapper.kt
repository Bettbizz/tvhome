package app.tvhome.launcher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Opens an app and selects an entry in it for you (a PlayFy match, a YouCine channel), through the accessibility
 * helper: find the entry's text on screen and click it; if it is not there, try the app's own tabs (navSteps),
 * then scroll the list. Gives up after 25 s with a message.
 * Also "refresh": open the app just long enough for its list to be read, then come back home.
 */
internal object Tapper {
    private class Job(val pkg: String, val title: String?, val navSteps: List<String>, val until: Long) {
        var stepsTried = 0
        var scrolls = 0
        var lastAction = 0L
    }

    private var job: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private var service: AccessibilityService? = null

    fun attach(s: AccessibilityService?) { service = s }

    // Tabs that lead to the lists, tried in order when the entry is not on the first screen
    private val navFor = mapOf(
        AppCatalog.PLAYFY to listOf("Live", "LIVE", "Matches", "Today", "Football"),
        AppCatalog.YOUCINE to listOf("TV", "Live TV", "LIVE", "Channels", "Canais", "Livestream")
    )

    fun play(ctx: Context, pkg: String, title: String) {
        if (service == null) {
            Toast.makeText(ctx, "Opening ${WatchListen.appLabel(ctx, pkg)}… pick it there", Toast.LENGTH_SHORT).show()
            TvSystem.launchApp(ctx, pkg)
            return
        }
        job = Job(pkg, title, navFor[pkg] ?: emptyList(), SystemClock.uptimeMillis() + 25_000)
        TvSystem.launchApp(ctx, pkg)
        tick()
    }

    /** Open the app so its list gets read, then return home once it was (or after 12 s). */
    fun refresh(ctx: Context, pkg: String) {
        val app = ctx.applicationContext
        job = Job(pkg, null, navFor[pkg] ?: emptyList(), SystemClock.uptimeMillis() + 12_000)
        var done = false
        val l: (String) -> Unit = { p -> if (p == pkg && !done) { done = true; main.postDelayed({ finishRefresh(app) }, 1500) } }
        AppCatalog.addListener(l)
        main.postDelayed({ AppCatalog.removeListener(l); if (!done) { done = true; finishRefresh(app) } }, 12_000)
        TvSystem.launchApp(app, pkg)
        tick()
    }

    private fun finishRefresh(ctx: Context) {
        job = null
        TvSystem.shellAsync(ctx, "am start -a android.intent.action.MAIN -c android.intent.category.HOME")
    }

    private val tickRunnable = Runnable { tick() }

    /** Runs every 600 ms while a job is open, and on the app's screen changes. */
    fun tick() {
        main.removeCallbacks(tickRunnable)
        val j = job ?: return
        val s = service ?: return
        val now = SystemClock.uptimeMillis()
        if (now > j.until) {
            job = null
            if (j.title != null) Toast.makeText(s, "Couldn't find \"${j.title}\" in ${WatchListen.appLabel(s, j.pkg)}", Toast.LENGTH_LONG).show()
            return
        }
        main.postDelayed(tickRunnable, 600)
        val root = s.rootInActiveWindow ?: return
        if (root.packageName?.toString() != j.pkg) return
        // Let the screen settle after each step
        if (now - j.lastAction < 1200) return
        if (j.title == null) {
            // Refresh: just get to the list screen
            if (j.stepsTried < j.navSteps.size && j.stepsTried < 2 && clickText(root, j.navSteps[j.stepsTried])) j.lastAction = now
            j.stepsTried++
            return
        }
        if (clickText(root, j.title)) {
            job = null
            return
        }
        j.lastAction = now
        // Not on this screen: try the tabs, then scroll the list
        while (j.stepsTried < j.navSteps.size) {
            val step = j.navSteps[j.stepsTried++]
            if (clickText(root, step)) return
        }
        if (j.scrolls < 15 && scrollForward(root)) j.scrolls++
    }

    /** Click the item whose text is exactly t (or starts with it), through its clickable parent. */
    private fun clickText(root: AccessibilityNodeInfo, t: String): Boolean {
        val nodes = root.findAccessibilityNodeInfosByText(t)
        val match = nodes.firstOrNull { (it.text ?: it.contentDescription)?.toString()?.trim() == t }
            ?: nodes.firstOrNull { (it.text ?: it.contentDescription)?.toString()?.trim()?.startsWith(t) == true }
            ?: return false
        var n: AccessibilityNodeInfo? = match
        while (n != null && !n.isClickable && !n.isFocusable) n = n.parent
        val target = n ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun scrollForward(root: AccessibilityNodeInfo): Boolean {
        var best: AccessibilityNodeInfo? = null
        var bestSize = 0
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25) return
            if (n.isScrollable) {
                val r = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                val size = r.width() * r.height()
                if (size > bestSize) { best = n; bestSize = size }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return best?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
    }
}

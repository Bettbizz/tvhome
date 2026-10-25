package app.tvhome.launcher

import android.content.Context

/**
 * The apps most recently brought to the front, recorded by InputSwitchService from accessibility window events.
 * Used for Continue Watching / Listening: Android's usage log is unreliable on this TV, whose clock starts in 2030
 * after each boot until it syncs, so the day's usage is filed under the wrong date.
 */
internal object RecentApps {
    private const val KEY = "recent_apps"
    private const val MAX = 15

    // Never "continue" these: this launcher, the TV's own screens and system UI
    private val ignored = setOf(
        "app.tvhome.launcher", "android", "com.android.systemui", "com.android.tv.settings",
        "com.hisilicon.tvui", "com.hikeen.tvsettings", "com.hikeen.tv.factorymenu",
        "com.android.permissioncontroller", "com.google.android.inputmethod.latin", "com.android.inputmethod.latin"
    )
    private val launchable = HashMap<String, Boolean>()

    fun record(ctx: Context, pkg: String) {
        if (pkg in ignored) return
        val ok = launchable.getOrPut(pkg) {
            val pm = ctx.packageManager
            pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null
        }
        if (!ok) return
        try {
            val now = System.currentTimeMillis()
            val list = entries(ctx).filter { it.first != pkg }.take(MAX - 1)
            val text = (listOf(Pair(pkg, now)) + list).joinToString("|") { "${it.first}:${it.second}" }
            ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).edit().putString(KEY, text).apply()
        } catch (_: Exception) {
            // Before the first unlock after boot the app's storage is not available yet
        }
    }

    /** Drop one app from the list (after closing it). */
    fun remove(ctx: Context, pkg: String) {
        try {
            val list = entries(ctx).filter { it.first != pkg }
            val text = list.joinToString("|") { "${it.first}:${it.second}" }
            ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).edit().putString(KEY, text).apply()
        } catch (_: Exception) {
        }
    }

    fun clear(ctx: Context) {
        try {
            ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).edit().remove(KEY).apply()
        } catch (_: Exception) {
        }
    }

    /** Newest first: (package, time it came to the front). */
    fun entries(ctx: Context): List<Pair<String, Long>> {
        val text = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        return text.split("|").mapNotNull { e ->
            val i = e.lastIndexOf(':')
            if (i <= 0) null else e.substring(i + 1).toLongOrNull()?.let { Pair(e.substring(0, i), it) }
        }
    }
}

package app.tvhome.launcher

import android.content.Context

/**
 * Channels and matches you've pinned to the home screen. Each pin is an app package + the entry's title, opened with
 * the same helper that drives the Live/Matches cards.
 */
internal object Pins {
    private const val KEY = "pins"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("catalog", Context.MODE_PRIVATE)

    class Pin(val pkg: String, val title: String)

    fun list(ctx: Context): List<Pin> =
        (prefs(ctx).getString(KEY, "") ?: "").split("\n").filter { it.contains("\u0001") }
            .map { Pin(it.substringBefore("\u0001"), it.substringAfter("\u0001")) }

    fun isPinned(ctx: Context, pkg: String, title: String): Boolean =
        list(ctx).any { it.pkg == pkg && it.title == title }

    fun toggle(ctx: Context, pkg: String, title: String): Boolean {
        val cur = list(ctx)
        val pinned = cur.any { it.pkg == pkg && it.title == title }
        val next = if (pinned) cur.filterNot { it.pkg == pkg && it.title == title }
        else cur + Pin(pkg, title)
        prefs(ctx).edit().putString(KEY, next.joinToString("\n") { "${it.pkg}\u0001${it.title}" }).apply()
        return !pinned
    }
}

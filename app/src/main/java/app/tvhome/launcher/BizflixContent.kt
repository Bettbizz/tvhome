package app.tvhome.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Bizflix (`app.bizflix.tv`): the TV's own streaming app, installed as version 185.
 *
 * It has no public deep-link schemes, but two of its activities take plain intent extras (confirmed on the TV):
 *  - DetailsActivity: tmdb_id, name, is_series, year, poster, backdrop, overview, vote
 *  - PlayerActivity:  tmdb_id, name, is_series, season, episode, … and for live channels queryOverride "PROVIDER:index"
 * DetailsActivity, the live screens and the search screen are not exported, so they are started with `su 0 am start`
 * through the launcher's own adb shell (the same route MovieBoxHistory uses). PlayerActivity is exported and is
 * started directly.
 *
 * What is on the screen / being watched is read from Bizflix's own library file (continue_watching, recent_channels,
 * my_list), which is root-only, so the same shell reads it. When anything there is unavailable the caller falls back to
 * Brody's TV / MovieBox, exactly as before.
 */
internal object BizflixContent {
    const val PKG = "app.bizflix.tv"
    private const val DETAILS = "app.bizflix.tv.ui.details.DetailsActivity"
    private const val PLAYER = "app.bizflix.tv.ui.player.PlayerActivity"
    private const val SEARCH = "app.bizflix.tv.ui.search.SearchActivity"
    private const val LIVE_CHANNELS = "app.bizflix.tv.ui.live.LiveChannelsActivity"
    private const val CHANNELS_247 = "app.bizflix.tv.ui.live.Channels247Activity"
    private const val SPORTS = "app.bizflix.tv.ui.live.SportsActivity"
    private const val LIBRARY = "/data/data/app.bizflix.tv/shared_prefs/bizflix_library.xml"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/"

    /** A title from Bizflix's own library (continue watching / my list / recently added). */
    class Title(
        val id: Int,
        val name: String,
        val isTv: Boolean,
        val season: Int = 1,
        val episode: Int = 1,
        val overview: String? = null,
        val posterPath: String? = null,
        val backdropPath: String? = null,
        val year: Int = 0,
        val vote: Double = 0.0,
        val ts: Long = 0L
    ) {
        val posterUrl: String? get() = posterPath?.takeIf { it.startsWith("/") }?.let { TMDB_IMG + "w500" + it }
        val backdropUrl: String? get() = backdropPath?.takeIf { it.startsWith("/") }?.let { TMDB_IMG + "w780" + it }
        val episodeLabel: String get() = if (isTv) "S$season E$episode" else (if (year > 0) "$year" else "Movie")
    }

    /** A live channel Bizflix remembers (recent_channels / last_watched_channel). */
    class Channel(val provider: String, val index: Int, val name: String, val group: String?, val logo: String?, val ts: Long) {
        val id: String get() = "$provider:$index"
    }

    // ---------- availability ----------

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getApplicationInfo(PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    // ---------- open ----------

    /** Open the exact title's page in Bizflix. */
    fun openDetails(
        ctx: Context, id: Int, name: String, isSeries: Boolean, year: Int = 0,
        posterPath: String? = null, backdropPath: String? = null, overview: String? = null, vote: Double = 0.0
    ) {
        val extras = StringBuilder()
            .append(" --ei tmdb_id ").append(id)
            .append(" --es name ").append(q(name))
            .append(" --ez is_series ").append(if (isSeries) "true" else "false")
        if (year > 0) extras.append(" --ei year ").append(year)
        if (!posterPath.isNullOrBlank()) extras.append(" --es poster ").append(q(posterPath))
        if (!backdropPath.isNullOrBlank()) extras.append(" --es backdrop ").append(q(backdropPath))
        if (!overview.isNullOrBlank()) extras.append(" --es overview ").append(q(overview))
        if (vote > 0.0) extras.append(" --ed vote ").append(vote)
        startPrivate(ctx, DETAILS, extras.toString())
    }

    fun openDetails(ctx: Context, t: Title) = openDetails(
        ctx, t.id, t.name, t.isTv, t.year, t.posterPath, t.backdropPath, t.overview, t.vote
    )

    /** Play a title straight away (Continue: the exact season and episode Bizflix remembers). */
    fun openPlayer(ctx: Context, t: Title) {
        val intent = Intent().setComponent(ComponentName(PKG, PLAYER))
            .putExtra("tmdb_id", t.id)
            .putExtra("name", t.name)
            .putExtra("is_series", t.isTv)
            .putExtra("season", t.season)
            .putExtra("episode", t.episode)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (t.year > 0) intent.putExtra("year", t.year)
        if (t.vote > 0.0) intent.putExtra("vote", t.vote)
        t.posterPath?.let { intent.putExtra("poster", it) }
        t.backdropPath?.let { intent.putExtra("backdrop", it) }
        t.overview?.let { intent.putExtra("overview", it) }
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {
            startPrivate(ctx, PLAYER, "")
        }
    }

    /** Tune straight into a live channel (the same extra Bizflix's own live hub uses). */
    fun openChannel(ctx: Context, provider: String, index: Int, name: String?) {
        val intent = Intent().setComponent(ComponentName(PKG, PLAYER))
            .putExtra("queryOverride", "$provider:$index")
            .putExtra("is_series", false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!name.isNullOrBlank()) intent.putExtra("name", name)
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {
            openApp(ctx)
        }
    }

    fun openChannel(ctx: Context, ch: Channel) = openChannel(ctx, ch.provider, ch.index, ch.name)

    /** The full 24/7 grid (the "Live 24/7" item). */
    fun openChannels247(ctx: Context) = startPrivate(ctx, CHANNELS_247, "")

    /** Every live channel Bizflix has. */
    fun openLiveChannels(ctx: Context) = startPrivate(ctx, LIVE_CHANNELS, "")

    /** Bizflix's live sports board. */
    fun openSports(ctx: Context) = startPrivate(ctx, SPORTS, " --es mode LIVE_SPORTS")

    fun openSearch(ctx: Context) = startPrivate(ctx, SEARCH, "")

    fun openApp(ctx: Context) {
        val intent = ctx.packageManager.getLeanbackLaunchIntentForPackage(PKG)
            ?: ctx.packageManager.getLaunchIntentForPackage(PKG)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { ctx.startActivity(intent) } catch (_: Exception) {}
        }
    }

    /**
     * Bizflix's screens are not exported, so only root may start them. Runs through the launcher's adb shell;
     * if that fails, fall back to Bizflix's (exported) home screen instead of doing nothing.
     */
    private fun startPrivate(ctx: Context, activity: String, extras: String) {
        val app = ctx.applicationContext
        TvSystem.shellAsync(app, "su 0 am start -n $PKG/$activity$extras") { out ->
            android.util.Log.i("TvHome", "startPrivate $activity out=${out?.replace('\n', ' ')?.take(160)}")
            // A singleTask screen that is already running answers with "Activity not started, its current
            // task has been brought to the front" — that is a success (it resumed the existing instance),
            // not a failure, and falling back to the home screen here opened the wrong screen.
            val started = out != null &&
                (out.contains("Starting") || out.contains("brought to the front")) &&
                !out.contains("Error")
            if (!started) openApp(app)
        }
    }

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    // ---------- Bizflix's library (root read) ----------

    private fun library(ctx: Context): String? = try {
        TvSystem.rootShell(ctx, "su 0 cat '$LIBRARY'")
    } catch (_: Exception) {
        null
    }

    private fun stringPref(xml: String, key: String): String? =
        Regex("""<string name="${Regex.escape(key)}">([\s\S]*?)</string>""").find(xml)
            ?.groupValues?.get(1)?.let(::unescape)

    private fun unescape(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    /** Newest first, from Bizflix's own "Continue Watching" row. */
    fun continueWatching(ctx: Context): List<Title> {
        val json = library(ctx)?.let { stringPref(it, "continue_watching") } ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i -> title(arr.optJSONObject(i)) }.sortedByDescending { it.ts }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun myList(ctx: Context): List<Title> {
        val json = library(ctx)?.let { stringPref(it, "my_list") } ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i -> title(arr.optJSONObject(i)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun title(item: JSONObject?): Title? {
        val o = item ?: return null
        val id = o.optInt("id", 0)
        if (id <= 0) return null
        val name = o.optString("name").ifEmpty { "Title" }
        return Title(
            id = id,
            name = name,
            isTv = o.optBoolean("isTv", false),
            season = o.optInt("season", 1).coerceAtLeast(1),
            episode = o.optInt("episode", 1).coerceAtLeast(1),
            overview = o.optString("overview").ifEmpty { null },
            posterPath = o.optString("posterPath").ifEmpty { null },
            backdropPath = o.optString("backdropPath").ifEmpty { null },
            year = o.optInt("year", 0),
            vote = o.optDouble("vote", 0.0),
            ts = o.optLong("ts", 0L)
        )
    }

    /** Channels Bizflix remembers, newest first (favorites from the launcher come first when asked). */
    fun recentChannels(ctx: Context, limit: Int = 6, favouritesFirst: Set<String> = emptySet()): List<Channel> {
        val json = library(ctx)?.let { stringPref(it, "recent_channels") } ?: return emptyList()
        val list = try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val provider = o.optString("provider").ifEmpty { return@mapNotNull null }
                Channel(
                    provider = provider,
                    index = o.optInt("index", -1).takeIf { it >= 0 } ?: return@mapNotNull null,
                    name = o.optString("name").ifEmpty { "Channel" },
                    group = o.optString("group").ifEmpty { null },
                    logo = o.optString("logo").ifEmpty { null },
                    ts = o.optLong("ts", 0L)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
        val ordered = list.sortedByDescending { it.ts }.distinctBy { it.id }
        if (favouritesFirst.isEmpty()) return ordered.take(limit)
        val favs = ordered.filter { it.id in favouritesFirst }
        val rest = ordered.filterNot { it.id in favouritesFirst }
        return (favs + rest).take(limit)
    }

    /** The channel Bizflix last tuned, if it is still in the recent list. */
    fun lastChannel(ctx: Context): Channel? {
        val xml = library(ctx) ?: return null
        val id = stringPref(xml, "last_watched_channel")
        val name = stringPref(xml, "last_watched_channel_name")
        val recent = recentChannels(ctx, 20)
        recent.firstOrNull { it.id == id }?.let { return it }
        if (id == null) return null
        val provider = id.substringBefore(":", "")
        val index = id.substringAfter(":", "").toIntOrNull() ?: return null
        if (provider.isEmpty()) return null
        return Channel(provider, index, name ?: "Channel", null, null, 0L)
    }

    /** Launcher-side favourites for Bizflix channels (Bizflix keeps its own list to itself). */
    fun favouriteChannels(ctx: Context): Set<String> =
        ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
            .getStringSet("bizflix_ch_favs", emptySet()) ?: emptySet()

    fun toggleFavouriteChannel(ctx: Context, id: String): Boolean {
        val prefs = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
        val cur = HashSet(favouriteChannels(ctx))
        val added = if (cur.remove(id)) false else cur.add(id)
        prefs.edit().putStringSet("bizflix_ch_favs", cur).apply()
        return added
    }

    /** The thumbnail URL for a channel tile (the provider logo, when it has one). */
    fun channelArt(ch: Channel): String? = ch.logo

    /** Apps whose video the Orbit PiP card follows (Bizflix, MovieBox, live TV clients, YouTube, …). */
    object StreamingApps {
        val packages: Set<String> = setOf(
            PKG, AppCatalog.MBOX, AppCatalog.YOUCINE, AppCatalog.PLAYFY,
            "io.gh.reisxd.tizentube.cobalt", "com.streamflixreborn.streamflix",
            "com.google.android.youtube.tv", "com.google.android.youtube.tvkids",
            "com.netflix.ninja", "com.disney.disneyplus", "com.amazon.amazonvideo.livingroom"
        )

        fun isStreaming(pkg: String?): Boolean = pkg != null && pkg in packages
    }

    // ---------- Playback progress ----------
    // Bizflix keeps the episode, not the position. While its player controls are on screen the accessibility helper
    // reads the seek bar (range 0..1) and the total duration it prints, and saves them here. Orbit's Continue row
    // then shows a real "1:12:40 of 2:04:00 · 51 min left" for the title Bizflix last played.

    class Progress(val name: String, val frac: Float, val durMs: Long, val ts: Long)

    private const val PROGRESS_KEY = "bf_progress"
    private val TIME_RE = Regex("""^(\d{1,3}):(\d{2})(?::(\d{2}))?$""")
    private val CONTROL_TEXTS = setOf(
        "play", "pause", "skip intro", "back", "mute", "unmute", "auto", "episodes", "next episode", "restart"
    )

    /** Called by InputSwitchService with the player's accessibility tree. */
    fun scanPlayer(ctx: Context, root: AccessibilityNodeInfo) {
        var frac = -1f
        var durMs = 0L
        var title: String? = null
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        val bounds = android.graphics.Rect()
        val screenH = ctx.resources.displayMetrics.heightPixels
        while (stack.isNotEmpty()) {
            val (n, depth) = stack.removeLast()
            if (depth > 25) continue
            val ri = n.rangeInfo
            if (ri != null && ri.max > ri.min) {
                val f = ((ri.current - ri.min) / (ri.max - ri.min)).toFloat()
                if (f.isFinite() && f >= 0f) frac = f.coerceIn(0f, 1f)
            }
            val text = n.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                val m = TIME_RE.matchEntire(text)
                if (m != null) {
                    val g = m.groupValues
                    val ms = if (g[3].isNotEmpty()) {
                        (g[1].toLong() * 3600 + g[2].toLong() * 60 + g[3].toLong()) * 1000
                    } else {
                        (g[1].toLong() * 60 + g[2].toLong()) * 1000
                    }
                    if (ms > durMs) durMs = ms
                } else if (title == null && text.length in 1..80 && text.lowercase() !in CONTROL_TEXTS &&
                    !text.contains("scores", ignoreCase = true)
                ) {
                    n.getBoundsInScreen(bounds)
                    if (bounds.top in 0..(screenH / 5)) title = text
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it to depth + 1) }
        }
        if (frac >= 0f && durMs > 0L) saveProgress(ctx, title ?: "", frac, durMs)
        android.util.Log.i("TvScreen", "bf scan title='$title' frac=$frac durMs=$durMs")
    }

    fun saveProgress(ctx: Context, name: String, frac: Float, durMs: Long) {
        val prefs = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
        val rounded = (frac * 1000f).roundToInt() / 1000f
        val prev = loadProgress(ctx)
        if (prev != null && prev.name == name && kotlin.math.abs(prev.frac - rounded) < 0.002f && prev.durMs == durMs) return
        prefs.edit().putString(PROGRESS_KEY, "$name\u0001$rounded\u0001$durMs\u0001${System.currentTimeMillis()}").apply()
    }

    fun loadProgress(ctx: Context): Progress? {
        val raw = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).getString(PROGRESS_KEY, null) ?: return null
        val p = raw.split("\u0001")
        if (p.size < 4) return null
        val frac = p[1].toFloatOrNull() ?: return null
        val dur = p[2].toLongOrNull() ?: 0L
        val ts = p[3].toLongOrNull() ?: 0L
        return Progress(p[0], frac.coerceIn(0f, 1f), dur, ts)
    }

    /** The saved progress when it belongs to this Bizflix title (by name). */
    fun progressFor(ctx: Context, name: String): Progress? {
        val p = loadProgress(ctx) ?: return null
        if (p.name.isBlank()) return p
        return if (name.contains(p.name, ignoreCase = true) || p.name.contains(name, ignoreCase = true)) p else null
    }
}

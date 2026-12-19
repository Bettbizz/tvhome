package app.tvhome.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Launcher side of the Bizflix (`app.bizflix.tv`) contract.
 *
 * Everything goes through stable public entry points owned by Bizflix:
 *  - `app.bizflix.tv.OPEN` -> exported RouterActivity (type=home|details|player|search|catalog|sports|live|
 *    channels247|continue|mylist|settings)
 *  - `content://app.bizflix.tv.library/<name>` -> read-only library JSON
 *  - `app.bizflix.tv.PLAY_INFO` / `SET_POSITION` -> PiP mirror, unchanged
 *
 * No root, no adb shell, no XML file reads, no accessibility scraping. If an older Bizflix without these
 * entry points is installed the queries simply return empty lists; Bizflix itself still launches from any TV.
 */
internal object BizflixContent {
    const val PKG = "app.bizflix.tv"
    private const val ACTION_OPEN = "app.bizflix.tv.OPEN"
    private const val AUTHORITY = "app.bizflix.tv.library"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/"

    private const val TYPE_HOME = "home"
    private const val TYPE_DETAILS = "details"
    private const val TYPE_PLAYER = "player"
    private const val TYPE_SEARCH = "search"
    private const val TYPE_SPORTS = "sports"
    private const val TYPE_LIVE = "live"
    private const val TYPE_CHANNELS247 = "channels247"

    private const val LIB_CONTINUE = "continue"
    private const val LIB_MYLIST = "mylist"
    private const val LIB_RECENT_CHANNELS = "recent_channels"
    private const val LIB_FAVORITE_CHANNELS = "favorite_channels"
    private const val LIB_LIVE_STATE = "live_state"

    /** A title from Bizflix's library (continue watching / my list / recently added). */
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
        val ts: Long = 0L,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L
    ) {
        val posterUrl: String? get() = posterPath?.takeIf { it.startsWith("/") }?.let { TMDB_IMG + "w500" + it }
        val backdropUrl: String? get() = backdropPath?.takeIf { it.startsWith("/") }?.let { TMDB_IMG + "w780" + it }
        val episodeLabel: String get() = if (isTv) "S$season E$episode" else (if (year > 0) "$year" else "Movie")
    }

    /** A live channel Bizflix remembers (recent_channels / last_watched_channel). */
    class Channel(
        val provider: String,
        val index: Int,
        val name: String,
        val group: String?,
        val logo: String?,
        val ts: Long,
        val tab: String? = null,
        val folder: String? = null
    ) {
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
        val i = openIntent(ctx, TYPE_DETAILS)
            .putExtra("tmdbId", id)
            .putExtra("title", name)
            .putExtra("isSeries", isSeries)
        if (year > 0) i.putExtra("year", year)
        if (!posterPath.isNullOrBlank()) i.putExtra("poster", posterPath)
        if (!backdropPath.isNullOrBlank()) i.putExtra("backdrop", backdropPath)
        if (!overview.isNullOrBlank()) i.putExtra("overview", overview)
        if (vote > 0.0) i.putExtra("vote", vote)
        start(ctx, i)
    }

    fun openDetails(ctx: Context, t: Title) = openDetails(
        ctx, t.id, t.name, t.isTv, t.year, t.posterPath, t.backdropPath, t.overview, t.vote
    )

    /** Play a title straight away (Continue: the exact season and episode Bizflix remembers). */
    fun openPlayer(ctx: Context, t: Title) {
        val i = openIntent(ctx, TYPE_PLAYER)
            .putExtra("tmdb_id", t.id)
            .putExtra("name", t.name)
            .putExtra("is_series", t.isTv)
            .putExtra("season", t.season)
            .putExtra("episode", t.episode)
        if (t.year > 0) i.putExtra("year", t.year)
        if (t.vote > 0.0) i.putExtra("vote", t.vote)
        t.posterPath?.let { i.putExtra("poster", it) }
        t.backdropPath?.let { i.putExtra("backdrop", it) }
        t.overview?.let { i.putExtra("overview", it) }
        start(ctx, i)
    }

    /** Tune straight into a live channel (the same extra Bizflix's own live hub uses). */
    fun openChannel(ctx: Context, provider: String, index: Int, name: String?) {
        val i = openIntent(ctx, TYPE_PLAYER)
            .putExtra("queryOverride", "$provider:$index")
            .putExtra("is_series", false)
        if (!name.isNullOrBlank()) i.putExtra("name", name)
        if (!start(ctx, i)) openApp(ctx)
    }

    fun openChannel(ctx: Context, ch: Channel) = openChannel(ctx, ch.provider, ch.index, ch.name)

    /** The full 24/7 grid (the "Live 24/7" item). */
    fun openChannels247(ctx: Context, tab: String? = null, folder: String? = null) {
        val i = openIntent(ctx, TYPE_CHANNELS247)
        tab?.let { i.putExtra("tab", it) }
        folder?.let { i.putExtra("folder", it) }
        start(ctx, i)
    }

    /** Every live channel Bizflix has. */
    fun openLiveChannels(ctx: Context, tab: String? = null, folder: String? = null) {
        val i = openIntent(ctx, TYPE_LIVE)
        tab?.let { i.putExtra("tab", it) }
        folder?.let { i.putExtra("folder", it) }
        start(ctx, i)
    }

    /** Bizflix's live sports board. */
    fun openSports(ctx: Context) {
        start(ctx, openIntent(ctx, TYPE_SPORTS).putExtra("mode", "LIVE_SPORTS"))
    }

    fun openSearch(ctx: Context, query: String? = null) {
        val i = openIntent(ctx, TYPE_SEARCH)
        query?.takeIf { it.isNotBlank() }?.let { i.putExtra("query", it) }
        start(ctx, i)
    }

    fun openApp(ctx: Context) {
        start(ctx, openIntent(ctx, TYPE_HOME))
    }

    fun openAppFromLauncher(ctx: Context) {
        val intent = ctx.packageManager.getLeanbackLaunchIntentForPackage(PKG)
            ?: ctx.packageManager.getLaunchIntentForPackage(PKG)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(intent) }
        }
    }

    private fun openIntent(ctx: Context, type: String): Intent =
        Intent(ACTION_OPEN).setComponent(ComponentName(PKG, "$PKG.contract.RouterActivity"))
            .putExtra("type", type)
            .apply { if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    private fun start(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    // ---------- Bizflix's library (read-only ContentProvider) ----------

    private fun libraryArray(ctx: Context, name: String): JSONArray? {
        if (!installed(ctx)) return null
        return try {
            val uri = Uri.parse("content://$AUTHORITY/$name")
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val idx = c.getColumnIndex("json").let { if (it >= 0) it else 0 }
                val raw = c.getString(idx) ?: return@use null
                JSONArray(raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun libraryObject(ctx: Context, name: String): JSONObject? {
        if (!installed(ctx)) return null
        return try {
            val uri = Uri.parse("content://$AUTHORITY/$name")
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val idx = c.getColumnIndex("json").let { if (it >= 0) it else 0 }
                val raw = c.getString(idx) ?: return@use null
                JSONObject(raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Newest first, from Bizflix's own "Continue Watching" row. */
    fun continueWatching(ctx: Context): List<Title> {
        val arr = libraryArray(ctx, LIB_CONTINUE) ?: return emptyList()
        val out = ArrayList<Title>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { title(it) }?.let { out.add(it) }
        return out.sortedByDescending { it.ts }
    }

    fun myList(ctx: Context): List<Title> {
        val arr = libraryArray(ctx, LIB_MYLIST) ?: return emptyList()
        val out = ArrayList<Title>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { title(it) }?.let { out.add(it) }
        return out
    }

    private fun title(o: JSONObject): Title? {
        val id = o.optInt("id", 0)
        if (id <= 0) return null
        return Title(
            id = id,
            name = o.optString("title").ifEmpty { o.optString("name").ifEmpty { "Title" } },
            isTv = o.optBoolean("isSeries", o.optBoolean("isTv", false)),
            season = o.optInt("season", 1).coerceAtLeast(1),
            episode = o.optInt("episode", 1).coerceAtLeast(1),
            overview = o.optString("overview").ifEmpty { null },
            posterPath = o.optString("poster").ifEmpty { o.optString("posterPath").ifEmpty { null } },
            backdropPath = o.optString("backdrop").ifEmpty { o.optString("backdropPath").ifEmpty { null } },
            year = o.optInt("year", 0),
            vote = o.optDouble("vote", 0.0),
            ts = o.optLong("ts", 0L),
            positionMs = o.optLong("positionMs", 0L),
            durationMs = o.optLong("durationMs", 0L)
        )
    }

    /** Channels Bizflix remembers, newest first (favorites from the launcher come first when asked). */
    fun recentChannels(ctx: Context, limit: Int = 6, favouritesFirst: Set<String> = emptySet()): List<Channel> {
        val arr = libraryArray(ctx, LIB_RECENT_CHANNELS) ?: return emptyList()
        val list = ArrayList<Channel>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val provider = o.optString("provider")
            if (provider.isEmpty()) continue
            val index = o.optInt("index", -1)
            if (index < 0) continue
            list.add(
                Channel(
                    provider = provider,
                    index = index,
                    name = o.optString("name").ifEmpty { "Channel" },
                    group = o.optString("group").ifEmpty { null },
                    logo = o.optString("logo").ifEmpty { null },
                    ts = o.optLong("ts", 0L),
                    tab = o.optString("tab").ifEmpty { null },
                    folder = o.optString("folder").ifEmpty { null }
                )
            )
        }
        val ordered = list.sortedByDescending { it.ts }.distinctBy { it.id }
        if (favouritesFirst.isEmpty()) return ordered.take(limit)
        val favs = ordered.filter { it.id in favouritesFirst }
        val rest = ordered.filterNot { it.id in favouritesFirst }
        return (favs + rest).take(limit)
    }

    fun providerFavoriteChannels(ctx: Context): List<Channel> {
        val arr = libraryArray(ctx, LIB_FAVORITE_CHANNELS) ?: return emptyList()
        val out = ArrayList<Channel>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val provider = o.optString("provider")
            if (provider.isEmpty()) continue
            val index = o.optInt("index", -1)
            if (index < 0) continue
            out.add(
                Channel(
                    provider, index, o.optString("name").ifEmpty { "Channel" },
                    o.optString("group").ifEmpty { null }, o.optString("logo").ifEmpty { null },
                    o.optLong("ts", 0L), o.optString("tab").ifEmpty { null }, o.optString("folder").ifEmpty { null }
                )
            )
        }
        return out
    }

    /** The channel Bizflix last tuned, if it is still in the recent list. */
    fun lastChannel(ctx: Context): Channel? {
        val state = libraryObject(ctx, LIB_LIVE_STATE) ?: return null
        val id = state.optString("lastChannel").ifEmpty { null } ?: return null
        val name = state.optString("lastChannelName").ifEmpty { null }
        val recent = recentChannels(ctx, 20)
        recent.firstOrNull { it.id == id }?.let { return it }
        val provider = id.substringBefore(":", "")
        val index = id.substringAfter(":", "").toIntOrNull() ?: return null
        if (provider.isEmpty()) return null
        return Channel(provider, index, name ?: "Channel", null, null, 0L)
    }

    /** Launcher-side favourites for Bizflix channels (kept on this TV for the Orbit Live row). */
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

    /** The PiP mirror follows Bizflix only. */
    object StreamingApps {
        val packages: Set<String> = setOf(PKG)
        fun isStreaming(pkg: String?): Boolean = pkg == PKG
    }

    // ---------- Playback progress (from the relayed PLAY_INFO contract) ----------

    class Progress(val name: String, val frac: Float, val durMs: Long, val ts: Long)

    /** Last reported playback position for this title, when the relay has a matching title. */
    fun progressFor(ctx: Context, name: String): Progress? {
        val p = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
        val title = p.getString("relay_title", null) ?: return null
        val dur = p.getLong("relay_dur", 0L)
        val pos = p.getLong("relay_pos", 0L)
        if (dur <= 0L) return null
        if (name.isBlank() || !(name.contains(title, ignoreCase = true) || title.contains(name, ignoreCase = true))) return null
        val frac = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        val rounded = (frac * 1000f).roundToInt() / 1000f
        return Progress(title, rounded, dur, p.getLong("left_time", 0L))
    }
}

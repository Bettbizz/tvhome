package app.tvhome.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection

object BrodyContent {
    const val PKG = "tv.brodys.free"
    private const val SHELVES = "/data/data/tv.brodys.free/files/shelves/Movies.json"
    private const val LINEUPS = "/data/data/tv.brodys.free/cache/lineups"
    private const val TMDB = "https://api.themoviedb.org/3"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/"

    data class Movie(
        val title: String,
        val overview: String,
        val backdropUrl: String?,
        val posterUrl: String?,
        val mediaType: String,
        val tmdbId: Int,
        val year: String = ""
    )

    data class Channel(
        val id: String,
        val name: String,
        val poster: String?,
        val backdrop: String?,
        val meta: String?,
        val tmdbId: Int?,
        val mediaType: String?,
        val lineup: String,
        val lineupName: String
    )

    fun trending(ctx: Context): List<Movie> {
        val raw = rootRead(ctx, SHELVES) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val items = if (arr.length() > 0) arr.getJSONObject(0).optJSONArray("items") else null
            val out = ArrayList<Movie>()
            if (items != null) {
                for (i in 0 until items.length()) {
                    val o = items.getJSONObject(i)
                    val id = o.optInt("tmdbId", 0)
                    if (id != 0) {
                        out.add(
                            Movie(
                                title = o.optString("title"),
                                overview = o.optString("description"),
                                backdropUrl = o.optString("backdropUrl").ifEmpty { o.optString("wideUrl").ifEmpty { null } },
                                posterUrl = o.optString("posterUrl").ifEmpty { null },
                                mediaType = o.optString("mediaType", "movie"),
                                tmdbId = id,
                                year = o.optString("year")
                            )
                        )
                    }
                }
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    fun lineups(ctx: Context): List<Pair<String, String>> {
        val out = shell(ctx, "ls $LINEUPS 2>/dev/null") ?: return emptyList()
        return out.lines().map { it.trim() }.filter { it.startsWith("ch-") && it.endsWith(".json") }
            .map { file ->
                val name = file.removePrefix("ch-").removeSuffix(".json")
                    .replace("-", " ").split(" ").joinToString(" ") { w -> w.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() } }
                file to name
            }
    }

    fun channels(ctx: Context, lineupFile: String): List<Channel> {
        val raw = rootRead(ctx, "$LINEUPS/$lineupFile") ?: return emptyList()
        return parseChannels(raw, lineupFile)
    }

    fun allChannels(ctx: Context): List<Channel> {
        val files = lineups(ctx)
        val out = ArrayList<Channel>()
        for ((file, _) in files) out.addAll(channels(ctx, file))
        return out
    }

    fun recentAndFavoriteChannels(ctx: Context, limit: Int = 6): List<Channel> {
        val all = allChannels(ctx)
        if (all.isEmpty()) return emptyList()
        val favs = favIds(ctx)
        val recent = recentIds(ctx)
        val byId = LinkedHashMap<String, Channel>()
        // favorites first, then recents, preserve order
        for (id in favs) all.firstOrNull { it.id == id }?.let { byId[id] = it.copyFavRecent(true, recent.contains(id)) }
        for (id in recent) if (!byId.containsKey(id)) all.firstOrNull { it.id == id }?.let { byId[id] = it.copyFavRecent(favs.contains(id), true) }
        // fill with a few defaults from first lineups
        if (byId.size < limit) {
            for (ch in all) {
                if (byId.size >= limit) {
                    return byId.values.take(limit).toList()
                }
                if (!byId.containsKey(ch.id)) byId[ch.id] = ch.copyFavRecent(favs.contains(ch.id), recent.contains(ch.id))
            }
        }
        return byId.values.take(limit).toList()
    }

    private fun Channel.copyFavRecent(fav: Boolean, rec: Boolean) = Channel(id,name,poster,backdrop,meta,tmdbId,mediaType,lineup,lineupName).also { }

    fun markRecentChannel(ctx: Context, channelId: String) {
        val prefs = ctx.getSharedPreferences("brody_channels", Context.MODE_PRIVATE)
        val cur = recentIds(ctx).filter { it != channelId }.toMutableList()
        cur.add(0, channelId)
        prefs.edit().putString("recent", cur.take(20).joinToString("|")).apply()
    }

    fun toggleFavoriteChannel(ctx: Context, channelId: String): Boolean {
        val prefs = ctx.getSharedPreferences("brody_channels", Context.MODE_PRIVATE)
        val cur = favIds(ctx).toMutableList()
        val nowFav = if (cur.contains(channelId)) { cur.remove(channelId); false } else { cur.add(0, channelId); true }
        prefs.edit().putString("favs", cur.joinToString("|")).apply()
        return nowFav
    }

    fun isFavorite(ctx: Context, channelId: String): Boolean = favIds(ctx).contains(channelId)
    fun favIds(ctx: Context): List<String> = ctx.getSharedPreferences("brody_channels", Context.MODE_PRIVATE).getString("favs", "")!!.split("|").filter { it.isNotBlank() }
    fun recentIds(ctx: Context): List<String> = ctx.getSharedPreferences("brody_channels", Context.MODE_PRIVATE).getString("recent", "")!!.split("|").filter { it.isNotBlank() }

    private fun parseChannels(raw: String, lineupFile: String): List<Channel> {
        return try {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("entries") ?: return emptyList()
            val lineupName = lineupFile.removePrefix("ch-").removeSuffix(".json").replace("-", " ").split(" ").joinToString(" ") { w -> w.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() } }
            val out = ArrayList<Channel>()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i).optJSONObject("item")
                val id = item?.optString("id").orEmpty()
                if (item != null && id.isNotEmpty()) {
                    out.add(
                        Channel(
                            id = id,
                            name = item.optString("title"),
                            poster = item.optString("posterUrl").ifEmpty { null },
                            backdrop = item.optString("wideUrl").ifEmpty { item.optString("backdropUrl").ifEmpty { null } },
                            meta = item.optString("meta").ifEmpty { null },
                            tmdbId = item.optInt("tmdbId", 0).takeIf { it != 0 },
                            mediaType = item.optString("mediaType").ifEmpty { null },
                            lineup = lineupFile,
                            lineupName = lineupName
                        )
                    )
                }
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    data class LastPlayed(val title: String, val subtitle: String, val poster: String?, val backdrop: String?, val tmdbId: Int?, val mediaType: String?, val isSeries: Boolean)

    fun lastPlayed(ctx: Context): LastPlayed? {
        val raw = rootRead(ctx, "/data/data/tv.brodys.free/shared_prefs/title_memory.xml") ?: return null
        // line format: <long name="2352|tv|1|7#Watched" value="1796621716276" />
        val re = Regex("""name="(\d+)\|(movie|tv)\|([^|]*)\|([^#"]*)#Watched"\s+value="(\d+)"""")
        var bestId: Int? = null
        var bestType: String? = null
        var bestTs = -1L
        for (m in re.findAll(raw)) {
            val ts = m.groupValues[5].toLongOrNull()
            if (ts != null && ts > bestTs) { bestTs = ts; bestId = m.groupValues[1].toIntOrNull(); bestType = m.groupValues[2] }
        }
        val id = bestId ?: return null
        val type = bestType ?: "movie"
        val details = tmdbDetails(ctx, id, type)
        val title = details?.optString("title").orEmpty().ifEmpty { details?.optString("name").orEmpty() }.ifEmpty { if (type=="movie") "Movie" else "Series" }
        val posterPath = details?.optString("poster_path").orEmpty()
        val backdropPath = details?.optString("backdrop_path").orEmpty()
        return LastPlayed(
            title = title,
            subtitle = "Resume on Brody's TV",
            poster = posterPath.takeIf { it.isNotBlank() }?.let { TMDB_IMG + "w342" + it },
            backdrop = backdropPath.takeIf { it.isNotBlank() }?.let { TMDB_IMG + "w780" + it },
            tmdbId = id,
            mediaType = type,
            isSeries = type == "tv"
        )
    }

    private fun tmdbDetails(ctx: Context, id: Int, type: String): JSONObject? {
        return try {
            val url = URL("$TMDB/$type/$id")
            val conn = url.openConnection() as HttpsURLConnection
            conn.connectTimeout = 6000; conn.readTimeout = 6000
            TmdbAuth.apply(conn)
            if (conn.responseCode != 200) return null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) { null }
    }

    private fun rootRead(ctx: Context, path: String): String? {
        val out = shell(ctx, "cat '$path'") ?: return null
        return out.ifBlank { null }
    }

    private fun shell(ctx: Context, cmd: String): String? {
        // The app's own shell runs as the adb shell user; Brody's files and lineups are only readable as root
        return try { TvSystem.rootShell(ctx, "su 0 $cmd") } catch (_: Exception) { null }
    }
}

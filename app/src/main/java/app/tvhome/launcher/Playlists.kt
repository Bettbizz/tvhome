package app.tvhome.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Favourite Spotify playlists. Song lists come from the playlist's public embed page (no sign-in needed),
 * cached in prefs so the cards open instantly; playing goes through a spotify: link (Spotify opens it and
 * starts playing).
 */
internal object Playlists {
    class Song(val uri: String, val title: String, val artist: String)
    class Playlist(val id: String, val name: String, val songs: List<Song>)

    private const val PREFS = "playlists"
    private val io = Executors.newSingleThreadExecutor()

    /** Accepts a playlist link (open.spotify.com/playlist/ID?si=...), a spotify:playlist:ID uri or a bare id. */
    fun idFrom(link: String): String? =
        Regex("""playlist[/:]([A-Za-z0-9]{22})""").find(link)?.groupValues?.get(1)
            ?: link.trim().takeIf { Regex("""[A-Za-z0-9]{22}""").matches(it) }

    fun ids(ctx: Context): List<String> =
        ctx.getSharedPreferences(PREFS, 0).getString("ids", "")!!.split(",").filter { it.isNotBlank() }

    fun add(ctx: Context, id: String) {
        val list = ids(ctx).filter { it != id } + id
        ctx.getSharedPreferences(PREFS, 0).edit().putString("ids", list.joinToString(",")).apply()
    }

    fun remove(ctx: Context, id: String) {
        val list = ids(ctx).filter { it != id }
        ctx.getSharedPreferences(PREFS, 0).edit().putString("ids", list.joinToString(",")).remove("pl_$id").apply()
    }

    /** Cached copy, or null when the playlist has not been fetched yet. */
    fun cached(ctx: Context, id: String): Playlist? =
        ctx.getSharedPreferences(PREFS, 0).getString("pl_$id", null)?.let { parse(id, JSONObject(it)) }

    /** Fetches the song list (on a worker thread) and caches it; done gets null on failure. */
    fun load(ctx: Context, id: String, done: (Playlist?) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            val pl = try {
                val conn = URL("https://open.spotify.com/embed/playlist/$id").openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                val json = Regex("""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                    .find(html)?.groupValues?.get(1) ?: error("no data")
                val entity = JSONObject(json).getJSONObject("props").getJSONObject("pageProps")
                    .getJSONObject("state").getJSONObject("data").getJSONObject("entity")
                val slim = JSONObject().put("name", entity.optString("name")).put("songs", JSONArray().also { arr ->
                    val tl = entity.optJSONArray("trackList") ?: JSONArray()
                    for (i in 0 until tl.length()) {
                        val t = tl.getJSONObject(i)
                        arr.put(JSONObject().put("u", t.optString("uri")).put("t", t.optString("title"))
                            .put("a", t.optString("subtitle")))
                    }
                })
                app.getSharedPreferences(PREFS, 0).edit().putString("pl_$id", slim.toString()).apply()
                parse(id, slim)
            } catch (_: Exception) {
                null
            }
            done(pl)
        }
    }

    private fun parse(id: String, o: JSONObject): Playlist {
        val arr = o.optJSONArray("songs") ?: JSONArray()
        val songs = (0 until arr.length()).map {
            val s = arr.getJSONObject(it)
            Song(s.optString("u"), s.optString("t"), s.optString("a").replace(" ", " "))
        }
        return Playlist(id, o.optString("name", "Playlist"), songs)
    }
}

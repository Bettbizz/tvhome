package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * A song's style within its genre, and its era, so the AI DJ doesn't jump from a dancehall riddim into roots reggae
 * (Deezer files both under "Reggae"). The style comes from the main artist's tags on MusicBrainz (the open music
 * database; Spotify no longer gives artist genres to new apps): "dancehall", "roots reggae", "lovers rock"...; the
 * era from the album's release year on Deezer. Kept in prefs "dj_style" per song.
 */
internal object DjStyle {
    private const val TAG = "TvDj"

    class Style(val kind: String?, val year: Int)        // kind: "dancehall", "roots" or null (not known / in between)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_style", Context.MODE_PRIVATE)

    /** The song's style (cached; looked up when fetch is true: worker thread only). */
    fun of(ctx: Context, t: DjSet.Track, fetch: Boolean): Style? {
        prefs(ctx).getString(t.uri, null)?.takeIf { it.contains("\"mb\"") }?.let { s ->
            val o = JSONObject(s); return Style(o.optString("kind").takeIf { it.isNotEmpty() }, o.optInt("year"))
        }
        if (!fetch || !t.uri.startsWith("spotify:track:")) return null
        return try {
            // the release year from Deezer (no quota there; Spotify's Web API is kept for playing the decks)
            val artist = t.artist.split(", ", " & ", " feat").first()
            val q = java.net.URLEncoder.encode("$artist ${t.title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
            val hit = JSONObject(java.net.URL("https://api.deezer.com/search?q=$q&limit=1").readText()).optJSONArray("data")?.optJSONObject(0)
            val albumId = hit?.optJSONObject("album")?.optLong("id") ?: 0L
            val year = if (albumId > 0) JSONObject(java.net.URL("https://api.deezer.com/album/$albumId").readText())
                .optString("release_date").take(4).toIntOrNull() ?: 0 else 0
            val genres = tagsOf(ctx, artist)
            val kind = kindOf(genres)
            prefs(ctx).edit().putString(t.uri, JSONObject().put("kind", kind ?: "").put("year", year).put("mb", true).toString()).apply()
            Log.i(TAG, "style of ${t.title}: ${kind ?: "?"} $year ${genres.take(4)}")
            Style(kind, year)
        } catch (e: Exception) {
            Log.w(TAG, "style ${t.title}: $e"); null
        }
    }

    private var lastMb = 0L

    /** The artist's tags on MusicBrainz, most used first (cached per artist; at most one request a second). */
    private fun tagsOf(ctx: Context, artist: String): List<String> {
        val p = ctx.getSharedPreferences("dj_style_artists", Context.MODE_PRIVATE)
        p.getString("mb:$artist", null)?.let { return it.split("|").filter { g -> g.isNotEmpty() } }
        synchronized(this) {
            val wait = lastMb + 1100 - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastMb = System.currentTimeMillis()
        }
        val q = java.net.URLEncoder.encode("artist:\"$artist\"", "UTF-8")
        val c = java.net.URL("https://musicbrainz.org/ws/2/artist/?query=$q&fmt=json&limit=1").openConnection() as java.net.HttpURLConnection
        c.setRequestProperty("User-Agent", "BizzfyTV-DJ/1.0 (personal TV launcher)")
        c.connectTimeout = 10000; c.readTimeout = 15000
        if (c.responseCode != 200) return emptyList()
        val hit = JSONObject(c.inputStream.bufferedReader().readText()).optJSONArray("artists")?.optJSONObject(0)
        val tags = if (hit == null || hit.optInt("score") < 95 || !hit.optString("name").equals(artist, true)) emptyList() else {
            val arr = hit.optJSONArray("tags")
            (0 until (arr?.length() ?: 0)).map { arr!!.getJSONObject(it) }.sortedByDescending { it.optInt("count") }.map { it.optString("name") }
        }
        p.edit().putString("mb:$artist", tags.joinToString("|")).apply()
        return tags
    }

    private fun kindOf(genres: List<String>): String? {
        val dh = genres.count { g -> listOf("dancehall", "dance hall", "ragga", "bashment").any { it in g } }
        val roots = genres.count { g -> listOf("roots", "rocksteady", "ska", "dub", "lovers rock").any { it in g } }
        return when {
            dh > roots -> "dancehall"
            roots > dh -> "roots"
            else -> null
        }
    }

    /**
     * How badly two songs' styles clash, as a cost for the picker: a different style (dancehall vs roots) as much as a
     * different genre; more than 20 years apart a lot too (the sound has changed); unknown costs nothing.
     */
    fun distance(a: Style?, b: Style?): Double {
        if (a == null || b == null) return 0.0
        var s = 0.0
        if (a.kind != null && b.kind != null && a.kind != b.kind) s += 1.5
        if (a.year > 0 && b.year > 0) {
            val gap = Math.abs(a.year - b.year)
            if (gap > 20) s += 1.0 else if (gap > 12) s += 0.4
        }
        return s
    }

    /** Look up the songs not known yet (in the background, a few per second to stay polite to the API). */
    fun fill(ctx: Context, tracks: List<DjSet.Track>) {
        Thread {
            for (t in tracks.distinctBy { it.uri }) {
                if (prefs(ctx).getString(t.uri, null)?.contains("\"mb\"") == true) continue
                of(ctx, t, fetch = true)
                Thread.sleep(300)
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }
}

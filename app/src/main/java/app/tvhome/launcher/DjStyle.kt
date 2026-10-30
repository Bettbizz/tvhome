package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * A song's style within its genre, and its era, so the AI DJ doesn't jump from a dancehall riddim into roots reggae
 * (Deezer files both under "Reggae"). The style comes from the main artist's genres on Spotify ("dancehall",
 * "roots reggae", "lovers rock"...), the era from the album's release year. Kept in prefs "dj_style" per song.
 */
internal object DjStyle {
    private const val TAG = "TvDj"

    class Style(val kind: String?, val year: Int)        // kind: "dancehall", "roots" or null (not known / in between)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_style", Context.MODE_PRIVATE)

    /** The song's style (cached; looked up on Spotify when fetch is true: worker thread only). */
    fun of(ctx: Context, t: DjSet.Track, fetch: Boolean): Style? {
        prefs(ctx).getString(t.uri, null)?.let { s ->
            val o = JSONObject(s); return Style(o.optString("kind").takeIf { it.isNotEmpty() }, o.optInt("year"))
        }
        if (!fetch || !t.uri.startsWith("spotify:track:")) return null
        return try {
            val tr = SpotifyApi.get(ctx, "/tracks/${t.uri.substringAfterLast(":")}") ?: return null
            val year = tr.optJSONObject("album")?.optString("release_date")?.take(4)?.toIntOrNull() ?: 0
            val artistId = tr.optJSONArray("artists")?.optJSONObject(0)?.optString("id")
            val genres = artistId?.let { id -> genresOf(ctx, id) } ?: emptyList()
            val kind = kindOf(genres)
            prefs(ctx).edit().putString(t.uri, JSONObject().put("kind", kind ?: "").put("year", year).toString()).apply()
            Log.i(TAG, "style of ${t.title}: ${kind ?: "?"} $year ${genres.take(4)}")
            Style(kind, year)
        } catch (e: Exception) {
            Log.w(TAG, "style ${t.title}: $e"); null
        }
    }

    private fun genresOf(ctx: Context, artistId: String): List<String> {
        val p = ctx.getSharedPreferences("dj_style_artists", Context.MODE_PRIVATE)
        p.getString(artistId, null)?.let { return it.split("|").filter { g -> g.isNotEmpty() } }
        val o = SpotifyApi.get(ctx, "/artists/$artistId") ?: return emptyList()
        val arr = o.optJSONArray("genres")
        val g = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        p.edit().putString(artistId, g.joinToString("|")).apply()
        return g
    }

    private fun kindOf(genres: List<String>): String? {
        val dh = genres.count { g -> listOf("dancehall", "ragga", "bashment").any { it in g } }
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
                if (prefs(ctx).contains(t.uri)) continue
                of(ctx, t, fetch = true)
                Thread.sleep(300)
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }
}

package app.tvhome.launcher

import android.content.Context

/**
 * Where a set's songs come from (there are no playlists): the song it starts from and its artist, then, as it plays,
 * the artists Deezer relates to the artist playing (its "fans also like" suggestions), each one's songs found with
 * Spotify's own search (DjSet.grow).
 */
internal object DjSource {
    private const val WEEK = 7 * 24 * 3600_000L

    fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}0-9]"), "")

    /** An artist's name as it leads a song's artist list ("A, B" or "A feat. B" -> "A"). */
    fun lead(artist: String) = artist.split(", ", " & ", " feat", " ft.").first().trim()

    /** Artists Deezer relates to this one, most related first (cached a week). Worker thread only. */
    fun related(ctx: Context, artist: String): List<String> {
        val p = ctx.getSharedPreferences("dj_source", Context.MODE_PRIVATE)
        val key = "rel:${norm(artist)}"
        p.getString(key, null)?.split("\n", limit = 2)?.let { v ->
            val at = v[0].toLongOrNull()
            if (at != null && System.currentTimeMillis() - at < WEEK) return v.getOrElse(1) { "" }.split("\t").filter { it.isNotBlank() }
        }
        val found = DjRiddim.items(DjRiddim.deezer("/search/artist?q=${DjRiddim.enc(artist)}&limit=5"))
        val id = (found.firstOrNull { norm(it.optString("name")) == norm(artist) } ?: found.firstOrNull())?.optLong("id") ?: return emptyList()
        val names = DjRiddim.items(DjRiddim.deezer("/artist/$id/related?limit=20")).map { it.optString("name") }.filter { it.isNotBlank() }
        p.edit().putString(key, "${System.currentTimeMillis()}\n${names.joinToString("\t")}").apply()
        return names
    }
}

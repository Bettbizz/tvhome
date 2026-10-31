package app.tvhome.launcher

import android.content.Context

/**
 * Where a set's songs come from (there are no playlists): the song it starts from and its artist, then, as it plays,
 * the artists Deezer relates to the artist playing (its "fans also like" suggestions). Deezer's data comes first: each
 * artist's top songs and their tempos are scanned there, and only the songs that fit are looked up on Spotify (DjSet.grow).
 */
internal object DjSource {
    private const val WEEK = 7 * 24 * 3600_000L

    fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}0-9]"), "")

    /** An artist's name as it leads a song's artist list ("A, B" or "A feat. B" -> "A"). */
    fun lead(artist: String) = artist.split(", ", " & ", " feat", " ft.").first().trim()

    // ---------------- styles Deezer has no genre for ----------------

    /** Amapiano, Genge, Bongo: ids below 0 (beside Deezer's genre ids); known by the songs on Deezer playlists of that name. */
    val STYLES = listOf(
        Triple(-1L, "Amapiano", listOf("amapiano")),
        Triple(-2L, "Genge", emptyList()),
        Triple(-3L, "Bongo", listOf("bongo flava")),
        Triple(-4L, "Dancehall", listOf("dancehall")),
        Triple(-5L, "Roots reggae", listOf("roots reggae")),
        Triple(-6L, "Soft riddim", listOf("one drop riddim", "lovers rock reggae")),
        Triple(-7L, "Soca", listOf("soca"))
    )
    const val AMAPIANO = -1L
    const val GENGE = -2L
    /** Genge is old-school Kenyan music, which no Deezer playlist names reliably: these artists' own top songs. */
    val GENGE_ARTISTS = listOf("Jua Cali", "Nonini", "Nameless", "E-Sir", "Pilipili", "Wahu", "Mejja", "Longombas",
        "Kleptomaniax", "Big Pin", "Deux Vultures", "Circuit & Jay A")
    private val artistsMemo = HashMap<Long, Set<String>>()

    /** A style's songs (title to artist), from the top Deezer playlists named after it (cached a week). */
    fun styleSongs(ctx: Context, id: Long, fetch: Boolean): List<Pair<String, String>> {
        val p = ctx.getSharedPreferences("dj_source", Context.MODE_PRIVATE)
        val key = "style3:$id"                              // 3: Genge from its artists, the rest from playlists named after them
        p.getString(key, null)?.split("\n")?.let { lines ->
            val at = lines[0].toLongOrNull()
            if (at != null && (System.currentTimeMillis() - at < WEEK || !fetch))
                return lines.drop(1).mapNotNull { l -> l.split("\t").takeIf { it.size == 2 }?.let { it[0] to it[1] } }
        }
        if (!fetch) return emptyList()
        val words = STYLES.firstOrNull { it.first == id }?.third ?: return emptyList()
        val songs = LinkedHashMap<String, Pair<String, String>>()
        if (id == GENGE) for (artist in GENGE_ARTISTS) {
            val aid = artistId(artist) ?: continue
            for (t in DjRiddim.items(DjRiddim.deezer("/artist/$aid/top?limit=25"))) {
                val title = t.optString("title")
                if (title.isNotBlank()) songs.putIfAbsent(norm(title) + "|" + norm(artist), title to artist)
            }
        }
        for (w in words) {
            // Deezer's search also returns near spellings ("genge": Grunge, Mi gente): only playlists that carry the name
            val lists = DjRiddim.items(DjRiddim.deezer("/search/playlist?q=${DjRiddim.enc(w)}&limit=8"))
            for (pl in lists.filter { w in it.optString("title").lowercase() }.ifEmpty { lists }.take(3)) {
                for (t in DjRiddim.items(DjRiddim.deezer("/playlist/${pl.optLong("id")}/tracks?limit=100"))) {
                    val title = t.optString("title"); val artist = t.optJSONObject("artist")?.optString("name") ?: ""
                    if (title.isNotBlank() && artist.isNotBlank()) songs.putIfAbsent(norm(title) + "|" + norm(artist), title to artist)
                }
            }
        }
        if (songs.isNotEmpty()) {
            p.edit().putString(key, (listOf("${System.currentTimeMillis()}") + songs.values.map { "${it.first}\t${it.second}" }).joinToString("\n")).apply()
            synchronized(artistsMemo) { artistsMemo.remove(id) }
        }
        return songs.values.toList()
    }

    /** The artists of a style (from what's cached). */
    fun styleArtists(ctx: Context, id: Long): Set<String> = synchronized(artistsMemo) {
        artistsMemo.getOrPut(id) { styleSongs(ctx, id, fetch = false).map { norm(lead(it.second)) }.toSet() }
    }

    /** Whether a song's main artist is one of a style's. */
    fun inStyle(ctx: Context, t: DjSet.Track, id: Long) = norm(lead(t.artist)) in styleArtists(ctx, id)

    /** The style a song is in (by its main artist), or null; fetch (worker thread) fills the style lists first. */
    fun styleOf(ctx: Context, t: DjSet.Track, fetch: Boolean = false): Long? {
        if (fetch) STYLES.forEach { styleSongs(ctx, it.first, fetch = true) }
        val a = norm(lead(t.artist))
        return STYLES.firstOrNull { a in styleArtists(ctx, it.first) }?.first
    }

    @Volatile private var warmedAt = 0L

    /** Fill the style lists in the background (looked at every 6 hours; each refreshed once a week). */
    fun warm(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - warmedAt < 6 * 3600_000L) return
        warmedAt = now
        val app = ctx.applicationContext
        Thread { try { STYLES.forEach { styleSongs(app, it.first, fetch = true) } } catch (_: Exception) {} }.start()
    }

    /** Songs to start a set in a genre or style with: Deezer's chart for a genre, the style's songs for a style. */
    fun starters(ctx: Context, id: Long): List<Pair<String, String>> =
        if (id < 0) styleSongs(ctx, id, fetch = true)
        else DjRiddim.items(DjRiddim.deezer("/chart/$id/tracks?limit=50")).mapNotNull { t ->
            val title = t.optString("title"); val artist = t.optJSONObject("artist")?.optString("name") ?: ""
            if (title.isBlank() || artist.isBlank()) null else title to artist
        }

    /** Artists Deezer relates to this one, most related first (cached a week). Worker thread only. */
    fun related(ctx: Context, artist: String): List<String> {
        val p = ctx.getSharedPreferences("dj_source", Context.MODE_PRIVATE)
        val key = "rel:${norm(artist)}"
        p.getString(key, null)?.split("\n", limit = 2)?.let { v ->
            val at = v[0].toLongOrNull()
            if (at != null && System.currentTimeMillis() - at < WEEK) return v.getOrElse(1) { "" }.split("\t").filter { it.isNotBlank() }
        }
        val id = artistId(artist) ?: return emptyList()
        val names = DjRiddim.items(DjRiddim.deezer("/artist/$id/related?limit=20")).map { it.optString("name") }.filter { it.isNotBlank() }
        p.edit().putString(key, "${System.currentTimeMillis()}\n${names.joinToString("\t")}").apply()
        return names
    }

    private fun artistId(artist: String): Long? {
        val found = DjRiddim.items(DjRiddim.deezer("/search/artist?q=${DjRiddim.enc(artist)}&limit=5"))
        return (found.firstOrNull { norm(it.optString("name")) == norm(artist) } ?: found.firstOrNull())?.optLong("id")
    }

    /** A song as Deezer knows it. bpm 0: Deezer has no tempo for it. */
    class Found(val title: String, val bpm: Double, val gain: Double, val rank: Long, val artistId: Long, val albumId: Long)

    /** An artist's top songs on Deezer with their tempos, most popular first. Worker thread only. */
    fun topSongs(artist: String): List<Found> {
        val id = artistId(artist) ?: return emptyList()
        return DjRiddim.items(DjRiddim.deezer("/artist/$id/top?limit=15")).mapNotNull { t ->
            val tr = DjRiddim.deezer("/track/${t.optLong("id")}") ?: return@mapNotNull null
            Found(t.optString("title"), tr.optDouble("bpm", 0.0), tr.optDouble("gain", 0.0), t.optLong("rank"), id,
                t.optJSONObject("album")?.optLong("id") ?: 0)
        }.filter { it.title.isNotBlank() }
    }

    fun genreOfAlbum(id: Long): Long = if (id > 0) DjRiddim.deezer("/album/$id")?.optLong("genre_id") ?: 0 else 0
}

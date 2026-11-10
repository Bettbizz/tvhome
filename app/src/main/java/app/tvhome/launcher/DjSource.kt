package app.tvhome.launcher

import android.content.Context

/**
 * Where a set's songs come from (there are no playlists): the song it starts from and its artist, then, as it plays,
 * the artists Deezer relates to the artist playing (its "fans also like" suggestions). Deezer's data comes first: each
 * artist's top songs and their tempos are scanned there, and only the songs that fit are looked up on Spotify (DjSet.grow).
 */
internal object DjSource {
    private const val WEEK = 7 * 24 * 3600_000L

    // accents off ("Koffi Olomidé" is "Koffi Olomide"), then letters and digits only
    fun norm(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "").replace(Regex("[^\\p{L}0-9]"), "")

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
        Triple(-7L, "Soca", listOf("soca")),
        Triple(-8L, "Old rhumba", emptyList()),
        Triple(-9L, "Contemporary rhumba", emptyList()),
        Triple(-10L, "Kalenjin", emptyList())
    )
    const val AMAPIANO = -1L
    const val GENGE = -2L
    /** Genge is old-school Kenyan music, which no Deezer playlist names reliably: these artists' own top songs. */
    val GENGE_ARTISTS = listOf("Jua Cali", "Nonini", "Nameless", "E-Sir", "Pilipili", "Wahu", "Mejja", "Longombas",
        "Kleptomaniax", "Big Pin", "Deux Vultures", "Circuit & Jay A")
    /** Congolese rumba, by era: the classic bands and voices, then today's stars (Koffi Olomide counts as today's). */
    val RUMBA_OLD_ARTISTS = listOf("Franco Luambo", "Franco Et Le TP OK Jazz", "Tabu Ley Rochereau", "Papa Wemba", "Madilu System", "Sam Mangwana", "Pepe Kalle", "M'bilia Bel", "Simaro Lutumba", "Les Wanyika", "Orchestra Super Mazembe", "Samba Mapangala", "Dr. Nico", "Le Grand Kalle", "Josky Kiambukuta", "Zaiko Langa-Langa", "Awilo Longomba")
    val RUMBA_NEW_ARTISTS = listOf("Koffi Olomide", "Fally Ipupa", "Ferre Gola", "Heritier Wata", "Werrason", "JB Mpiana", "Fabregas le Metis Noir", "Gaz Mawete", "Robinio Mundibu")
    /**
     * Amapiano's own artists, beside the "amapiano" playlists: Deezer files many of their songs as Dance, and a set
     * started from one (Ngishutheni, Goon Flavour x Master KG) turned into a Dance set of pop remixes.
     */
    val AMAPIANO_ARTISTS = listOf("Kabza De Small", "DJ Maphorisa", "Master KG", "Focalistic", "Young Stunna", "Uncle Waffles",
        "Tyler ICU", "DBN Gogo", "Major League DJz", "Kelvin Momo", "Mellow & Sleazy", "Vigro Deep", "Busta 929", "Mr JazziQ",
        "Lady Du", "Daliwonga", "Sir Trill", "Mawhoo", "Nkosazana Daughter", "De Mthuda", "Musa Keys", "Felo Le Tee", "TitoM",
        "Yuppe", "Goon Flavour", "Eemoh", "Naledi Aphiwe", "Sha Sha", "Babalwa M", "Mpura", "Aymos", "Murumba Pitch",
        "Scorpion Kings", "Djy Vino", "LeeMcKrazy", "Kamo Mphela", "Ch'cco", "Xduppy", "Njelic", "Pcee", "Tyla", "Shasha")
    /**
     * Kalenjin secular music (your ask, from Kechwo Alex's Tur Nafas): its artists, as Spotify names them. Deezer barely
     * has them ("kalenjin" playlists there are mostly Kalenji running gear), so their songs come from Spotify.
     */
    val KALENJIN_ARTISTS = listOf("Kechwo Alex", "Hasira44", "Man Tariba", "Kilel Jazz", "Kakuu De Stranger", "Mogondo Sharks",
        "Junior Kotestes", "Faith Therui", "Fleva Alkee", "Pkorio Bazuu", "Kipchamba Arap Tapotuk")
    /** Styles that are exactly their artists' songs (no Deezer playlist names them reliably), or named by them first. */
    val ARTIST_STYLES = mapOf(GENGE to GENGE_ARTISTS, -8L to RUMBA_OLD_ARTISTS, -9L to RUMBA_NEW_ARTISTS, AMAPIANO to AMAPIANO_ARTISTS, -10L to KALENJIN_ARTISTS)
    private val artistsMemo = HashMap<Long, Set<String>>()

    /** A style's songs (title to artist), from the top Deezer playlists named after it (cached a week). */
    fun styleSongs(ctx: Context, id: Long, fetch: Boolean): List<Pair<String, String>> {
        val p = ctx.getSharedPreferences("dj_source", Context.MODE_PRIVATE)
        val key = "style4:$id"                              // 4: Genge and rumba from their artists, the rest from playlists
        p.getString(key, null)?.split("\n")?.let { lines ->
            val at = lines[0].toLongOrNull()
            if (at != null && (System.currentTimeMillis() - at < WEEK || !fetch))
                return lines.drop(1).mapNotNull { l -> l.split("\t").takeIf { it.size == 2 }?.let { it[0] to it[1] } }
        }
        if (!fetch) return emptyList()
        val words = STYLES.firstOrNull { it.first == id }?.third ?: return emptyList()
        val songs = LinkedHashMap<String, Pair<String, String>>()
        for (artist in ARTIST_STYLES[id] ?: emptyList()) {
            val before = songs.size
            artistId(artist)?.let { aid ->
                for (t in DjRiddim.items(DjRiddim.deezer("/artist/$aid/top?limit=25"))) {
                    val title = t.optString("title")
                    if (title.isNotBlank()) songs.putIfAbsent(norm(title) + "|" + norm(artist), title to artist)
                }
            }
            // not on Deezer (Kalenjin artists mostly aren't): their songs from Spotify's search
            if (songs.size == before) for (t in SpotifyApi.searchTracks(ctx, artist, 20).filter { norm(lead(it.artist)) == norm(artist) })
                songs.putIfAbsent(norm(t.title) + "|" + norm(artist), t.title to artist)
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
        artistsMemo.getOrPut(id) { styleSongs(ctx, id, fetch = false).map { norm(lead(it.second)) }.toSet() + (ARTIST_STYLES[id] ?: emptyList()).map { norm(it) } }
    }

    /** Whether a song's main artist is one of a style's. */
    fun inStyle(ctx: Context, t: DjSet.Track, id: Long) = norm(lead(t.artist)) in styleArtists(ctx, id)

    /** The style a song is in (by its main artist), or null; fetch (worker thread) fills the style lists first. */
    fun styleOf(ctx: Context, t: DjSet.Track, fetch: Boolean = false): Long? {
        if (fetch) STYLES.forEach { styleSongs(ctx, it.first, fetch = true) }
        // every artist on the song, lead first ("Goon Flavour, Master KG, Eemoh": Master KG makes it Amapiano)
        val all = t.artist.split(", ", " & ", " feat", " ft.", " x ").map { norm(it.trim()) }.filter { it.isNotEmpty() }
        // the styles named by their artists first: Les Wanyika is on Bongo Flava playlists too, but it's old rhumba
        for (a in all) ARTIST_STYLES.entries.firstOrNull { (_, names) -> names.any { norm(it) == a } }?.let { return it.key }
        return all.firstNotNullOfOrNull { a -> STYLES.firstOrNull { a in styleArtists(ctx, it.first) }?.first }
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

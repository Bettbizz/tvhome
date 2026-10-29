package app.tvhome.launcher

import android.content.Context
import android.util.Log

/**
 * Riddim juggling for the AI DJ: when a reggae / dancehall song is on a riddim (a shared instrumental, e.g. Seasons
 * Riddim), the DJ plays 3-5 of that riddim's most popular songs back to back, the way DJs juggle a riddim, before
 * moving on. Riddim songs are released on albums named after the riddim, so: the song's album name says it, or a
 * Spotify search for "<song> riddim" finds the same song on a riddim album; then that album's tracks, most popular
 * first (Spotify popularity). Looked up once per song / riddim.
 */
internal object DjRiddim {
    private const val TAG = "TvDj"
    private val nameRe = Regex("""(?i)([\p{L}\p{N}'’&.\- ]{2,40}?\s(?:riddim|rhythm))\b""")
    private val songRiddim = HashMap<String, String?>()

    fun nameFrom(album: String): String? =
        nameRe.find(album)?.groupValues?.get(1)?.trim()?.replace(Regex("""\s+"""), " ")?.takeIf { it.length > 6 }

    private fun norm(s: String) = s.lowercase().substringBefore(" - ").substringBefore(" (").replace(Regex("[^a-z0-9]"), "")

    /** The riddim a song is on, or null. Worker thread only. */
    fun riddimOf(ctx: Context, t: DjSet.Track): String? {
        if (songRiddim.containsKey(t.uri)) return songRiddim[t.uri]
        var name = SpotifyApi.track(ctx, t.uri)?.album?.let { nameFrom(it) }
        if (name == null) {
            val key = norm(t.title)
            name = SpotifyApi.searchTracks(ctx, "${t.title.substringBefore(" - ")} riddim", 20)
                .firstOrNull { norm(it.title) == key && nameFrom(it.album) != null }?.album?.let { nameFrom(it) }
        }
        songRiddim[t.uri] = name
        Log.i(TAG, "riddim of ${t.title}: $name")
        return name
    }

    /** Up to `count` popular songs on the riddim, not counting `skip` (by title). Worker thread only. */
    fun mates(ctx: Context, riddim: String, skip: Set<String>, count: Int): List<DjSet.Track> {
        val want = norm(riddim)
        val albums = SpotifyApi.searchAlbums(ctx, riddim, 10).filter { norm(it.name).contains(want) }.take(2)
        val seen = HashSet(skip.map { norm(it) })
        val songs = albums.flatMap { SpotifyApi.albumTracks(ctx, it) }
            .sortedByDescending { it.popularity }
            .filter { seen.add(norm(it.title)) }
        Log.i(TAG, "riddim $riddim: ${albums.map { it.name }} -> ${songs.take(count).map { it.title }}")
        return songs.take(count).map { DjSet.Track(it.uri, it.title, it.artist).also { tr -> tr.riddim = riddim } }
    }
}

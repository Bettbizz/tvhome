package app.tvhome.launcher

import android.content.Context
import android.util.Log

/**
 * Riddim juggling for the AI DJ: when a reggae / dancehall song is on a riddim (a shared instrumental, e.g. Seasons
 * Riddim), the DJ plays 3-5 of that riddim's most popular songs back to back, the way DJs juggle a riddim, before
 * moving on. Riddim songs are released on albums named after the riddim, so: the song's album name says it, or a
 * Spotify search for "<song> riddim" finds the same song on a riddim album; then that album's tracks, most popular
 * first. Looked up once per song / riddim and remembered for a week.
 */
internal object DjRiddim {
    /**
     * Songs on one riddim share its instrumental, so they share its tempo: the one most of them were measured at wins,
     * and a song read at 4:3 or 3:4 of it (the offbeat skank taken for the beat) is corrected to it. A tie goes to the
     * reading nearer 95 BPM (where dancehall riddims sit). Writes the corrected BPMs into prefs "dj_music".
     */
    fun agreeTempo(ctx: Context, songs: List<DjSet.Track>) {
        val p = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)
        val read = songs.distinctBy { it.uri }.mapNotNull { t ->
            p.getString(t.uri, null)?.let { org.json.JSONObject(it) }?.let { o -> o.optDouble("bpm", 0.0).takeIf { it > 0 }?.let { Triple(t, o, DjMusic.fold(it)) } }
        }
        if (read.size < 3) return
        fun near(a: Double, b: Double) = Math.abs(a / b - 1) < 0.02
        val best = read.map { it.third }.maxWithOrNull(compareBy<Double> { c -> read.count { near(it.third, c) } }.thenBy { -Math.abs(it - 95) }) ?: return
        val e = p.edit()
        for ((t, o, b) in read) {
            if (near(b, best)) continue
            val fix = listOf(b * 0.75, b * 4 / 3, b * 1.5, b / 1.5).map { DjMusic.fold(it) }.firstOrNull { near(it, best) } ?: continue
            e.putString(t.uri, o.put("bpm", fix).toString())
            Log.i("TvDj", "riddim tempo: ${t.title} ${"%.1f".format(b)} -> ${"%.1f".format(fix)} (the riddim's ${"%.1f".format(best)})")
        }
        e.apply()
    }

    private const val TAG = "TvDj"
    private const val KEEP_MS = 7L * 24 * 3600 * 1000

    // riddim look-ups are remembered for a week (prefs "dj_riddim_cache"), so a set doesn't search Spotify for the
    // same riddims again at every mix: "<kind>:<key>" -> {"at": ms, "v": [...]}
    private fun cache(ctx: Context) = ctx.getSharedPreferences("dj_riddim_cache", Context.MODE_PRIVATE)

    private fun cached(ctx: Context, key: String): org.json.JSONArray? {
        val o = cache(ctx).getString(key, null)?.let { org.json.JSONObject(it) } ?: return null
        return if (System.currentTimeMillis() - o.optLong("at") < KEEP_MS) o.optJSONArray("v") else null
    }

    private fun keep(ctx: Context, key: String, v: org.json.JSONArray) =
        cache(ctx).edit().putString(key, org.json.JSONObject().put("at", System.currentTimeMillis()).put("v", v).toString()).apply()
    private val nameRe = Regex("""(?i)([\p{L}\p{N}'’&.\- ]{2,40}?\s(?:riddim|rhythm))\b""")
    private val songRiddim = HashMap<String, String?>()

    fun nameFrom(album: String): String? =
        nameRe.find(album)?.groupValues?.get(1)?.trim()?.replace(Regex("""\s+"""), " ")?.takeIf { it.length > 6 }

    private fun norm(s: String) = s.lowercase().substringBefore(" - ").substringBefore(" (").replace(Regex("[^a-z0-9]"), "")

    /** The riddim a song is on, or null. Worker thread only. */
    fun riddimOf(ctx: Context, t: DjSet.Track): String? = riddimsOf(ctx, t).firstOrNull()

    private val songRiddims = HashMap<String, List<String>>()

    /**
     * Every riddim name a song is released under, best first. Riddim songs are often repackaged: the exact version
     * picked may sit on one riddim album (e.g. "Conquest Paradise Riddim") while the riddim is better known, with
     * more songs, under another ("Tweety Bird Riddim"). So: the song's own album, plus the same song by the same artist
     * on other riddim albums found by searching. The caller tries them in order until one has enough songs.
     */
    fun riddimsOf(ctx: Context, t: DjSet.Track): List<String> {
        songRiddims[t.uri]?.let { return it }
        cached(ctx, "of:${t.uri}")?.let { a -> return (0 until a.length()).map { a.getString(it) }.also { songRiddims[t.uri] = it } }
        val names = LinkedHashSet<String>()
        val own = SpotifyApi.track(ctx, t.uri)
        own?.album?.let { nameFrom(it) }?.let { names.add(it) }
        val key = norm(t.title)
        val artist = norm(t.artist.split(", ").first())
        val title = t.title.substringBefore(" - ").substringBefore(" (")
        val hits = SpotifyApi.searchTracks(ctx, "$title ${t.artist.split(", ").first()} riddim", 10) +
            SpotifyApi.searchTracks(ctx, "$title riddim", 10)
        for (h in hits) {
            if (norm(h.title) != key) continue
            val sameArtist = artist.isNotEmpty() && norm(h.artist).contains(artist)
            val n = nameFrom(h.album) ?: continue
            if (sameArtist || names.isEmpty()) names.add(n)
        }
        // the same riddim under slightly different spellings counts once
        val list = names.distinctBy { norm(it) }
        songRiddims[t.uri] = list
        if (own != null && SpotifyApi.lastSearchOk) keep(ctx, "of:${t.uri}", org.json.JSONArray(list))
        Log.i(TAG, "riddims of ${t.title}: $list")
        return list
    }

    /**
     * The next riddim for a riddim mix: other riddims the artists of this one have voiced (same scene and era), each
     * judged by its most popular song's energy (measured, DjEnergy) and tempo against what's playing; the closest
     * one not played yet, with its `count` most popular songs. Null when none is found. Worker thread only.
     */
    fun nextRiddim(ctx: Context, artists: List<String>, done: Set<String>, energy: Double?, bpm: Double?, count: Int): Pair<String, List<DjSet.Track>>? {
        val doneN = done.map { norm(it) }.toSet()
        val names = LinkedHashSet<String>()
        for (a in artists.map { it.split(", ").first() }.distinct().take(4)) {
            val voiced = cached(ctx, "artist:${norm(a)}")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                ?: SpotifyApi.searchTracks(ctx, "artist:\"$a\" riddim", 10).mapNotNull { nameFrom(it.album) }.distinct()
                    .also { if (SpotifyApi.lastSearchOk) keep(ctx, "artist:${norm(a)}", org.json.JSONArray(it)) }
            voiced.filter { norm(it) !in doneN }.forEach { names.add(it) }
            if (names.size >= 6) break
        }
        if (names.isEmpty()) SpotifyApi.searchAlbums(ctx, "riddim", 10).mapNotNull { nameFrom(it.name) }.filter { norm(it) !in doneN }.forEach { names.add(it) }
        var best: Pair<String, List<DjSet.Track>>? = null; var bestScore = Double.MAX_VALUE
        for (name in names.take(5)) {
            val songs = mates(ctx, name, emptySet(), count)
            if (songs.size < 3) continue
            val top = songs.first()
            val brain = DjBrain.useBrain(ctx)
            if (brain) DjBrain.prefill(ctx, songs.take(5))    // measured tempo / energy from the analysis service
            agreeTempo(ctx, songs.take(5))
            val e = if (brain) DjEnergy.of(ctx, top.uri) else DjEnergy.measure(ctx, top)
            val b = DjMusic.info(ctx, top, fetch = !brain)?.bpm?.takeIf { it > 0 }
            var score = 0.0
            score += if (energy != null && e != null) 3.0 * Math.abs(e - energy) else 0.5
            // tempo first: a riddim more than 2 BPM away from what's playing is a poor follow-up
            score += if (bpm != null && b != null) {
                val d = DjMusic.fold(b) - DjMusic.fold(bpm)
                // up to 2 BPM faster, or a little slower (sped up): fine; else a poor follow-up (tempo only goes up)
                if (d <= 2.0 && DjMusic.fold(b) >= DjMusic.fold(bpm) / 1.03) Math.abs(d) * 0.15 else 1.5 + Math.abs(d) * 0.2
            } else 0.8
            Log.i(TAG, "next riddim candidate $name: energy ${e?.let { "%.2f".format(it) }}, ${b?.toInt()} BPM, score ${"%.2f".format(score)}")
            if (score < bestScore) { bestScore = score; best = name to songs }
        }
        return best
    }

    /** Up to `count` popular songs on the riddim, not counting `skip` (by title). Worker thread only. */
    fun mates(ctx: Context, riddim: String, skip: Set<String>, count: Int): List<DjSet.Track> {
        val want = norm(riddim)
        // the riddim's songs: from its albums on Spotify (remembered for a week once found)
        val all: List<DjSet.Track> = cached(ctx, "mates:$want")?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map { DjSet.Track(it.getString("u"), it.getString("t"), it.getString("a")) }
        } ?: run {
            val albums = SpotifyApi.searchAlbums(ctx, riddim, 10).filter { norm(it.name).contains(want) }.take(2)
            val found = albums.flatMap { SpotifyApi.albumTracks(ctx, it) }.map { DjSet.Track(it.uri, it.title, it.artist) }
            Log.i(TAG, "riddim $riddim: ${albums.map { it.name }} -> ${found.size} songs")
            if (found.isNotEmpty()) keep(ctx, "mates:$want", org.json.JSONArray(found.map { org.json.JSONObject().put("u", it.uri).put("t", it.title).put("a", it.artist) }))
            found
        }
        val seen = HashSet(skip.map { norm(it) })
        val songs = all.filter { seen.add(norm(it.title)) }.take(count)
        songs.forEach { it.riddim = riddim }
        return songs
    }
}

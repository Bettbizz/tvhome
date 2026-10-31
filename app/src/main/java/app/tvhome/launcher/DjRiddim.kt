package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder

/**
 * Riddim juggling for the AI DJ: when a reggae / dancehall song is on a riddim (a shared instrumental, e.g. Seasons
 * Riddim), the DJ plays 3-5 of that riddim's most popular songs back to back, the way DJs juggle a riddim, before
 * moving on. Riddim songs are released on albums named after the riddim, so the riddim is found from album names.
 * The searching is done on Deezer (its public catalogue has the same riddim albums, with popularity, and no tight
 * request allowance); Spotify is only asked for each song that will actually play (to get its Spotify id), or as a
 * fallback when Deezer has nothing. Everything is remembered for a week (prefs "dj_riddim_cache").
 */
internal object DjRiddim {
    private const val TAG = "TvDj"
    private const val KEEP_MS = 7L * 24 * 3600 * 1000

    /**
     * Songs on one riddim share its instrumental, so they share its tempo: the one most of them were measured at wins,
     * and a song read at 4:3 or 3:4 of it (the offbeat skank taken for the beat) is corrected to it. A tie goes to the
     * reading nearer 95 BPM (where dancehall riddims sit). Writes the corrected BPMs into prefs "dj_music".
     */
    fun agreeTempo(ctx: Context, songs: List<DjSet.Track>) {
        val p = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)
        val read = songs.distinctBy { it.uri }.mapNotNull { t ->
            p.getString(t.uri, null)?.let { JSONObject(it) }?.let { o -> o.optDouble("bpm", 0.0).takeIf { it > 0 }?.let { Triple(t, o, DjMusic.fold(it)) } }
        }
        if (read.size < 3) return
        fun near(a: Double, b: Double) = Math.abs(a / b - 1) < 0.02
        val best = read.map { it.third }.maxWithOrNull(compareBy<Double> { c -> read.count { near(it.third, c) } }.thenBy { -Math.abs(it - 95) }) ?: return
        // all of them reading 105-150 together is the same false pulse in every song: 4/3 of the riddim's real tempo
        val truth = if (best in 105.0..150.0) best * 0.75 else best
        val e = p.edit()
        // one instrumental, one tempo: a song read otherwise (or not at all) takes the riddim's
        for ((t, o, b) in read) {
            if (near(b, truth)) continue
            e.putString(t.uri, o.put("bpm", truth).toString())
            t.bpm = truth
            Log.i(TAG, "riddim tempo: ${t.title} ${"%.1f".format(b)} -> ${"%.1f".format(truth)} (the riddim's)")
        }
        e.apply()
    }

    // ---------------- remembered look-ups: "<kind>:<key>" -> {"at": ms, "v": [...]} ----------------

    private fun cache(ctx: Context) = ctx.getSharedPreferences("dj_riddim_cache", Context.MODE_PRIVATE)

    private fun cached(ctx: Context, key: String): JSONArray? {
        val o = cache(ctx).getString(key, null)?.let { JSONObject(it) } ?: return null
        return if (System.currentTimeMillis() - o.optLong("at") < KEEP_MS) o.optJSONArray("v") else null
    }

    private fun keep(ctx: Context, key: String, v: JSONArray) =
        cache(ctx).edit().putString(key, JSONObject().put("at", System.currentTimeMillis()).put("v", v).toString()).apply()

    private val nameRe = Regex("""(?i)([\p{L}\p{N}'’&.\- ]{2,40}?\s(?:riddim|rhythm))\b""")

    fun nameFrom(album: String): String? =
        nameRe.find(album)?.groupValues?.get(1)?.trim()?.replace(Regex("""\s+"""), " ")?.takeIf { it.length > 6 }

    private fun norm(s: String) = s.lowercase().substringBefore(" - ").substringBefore(" (").substringBefore(" [").replace(Regex("[^a-z0-9]"), "")

    /**
     * The names a song goes by: its title, and the other one in its brackets. The catalogues differ: Spotify's
     * "Come Over [Missing You]" is "Missing You" on Deezer's Heart and Soul Riddim album. Versions and features aren't names.
     */
    private fun titlesOf(title: String): List<String> {
        val main = title.substringBefore(" - ").substringBefore(" (").substringBefore(" [").trim()
        val other = Regex("""[\[(]([^\])]+)[\])]""").findAll(title).map { it.groupValues[1].trim() }
            .filter { !Regex("""(?i)\b(feat|ft|with|remix|mix|version|edit|remaster|live|dub|instrumental|riddim|radio)\b|^\d""").containsMatchIn(it) }
        return (listOf(main) + other).filter { it.isNotBlank() }.distinct().take(2)
    }

    internal fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** A Deezer API call (JSON, or null). */
    internal fun deezer(path: String): JSONObject? = try {
        JSONObject(URL("https://api.deezer.com$path").readText()).takeIf { !it.has("error") }
    } catch (e: Exception) { Log.w(TAG, "deezer $path: $e"); null }

    internal fun items(o: JSONObject?): List<JSONObject> = o?.optJSONArray("data")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()

    // ---------------- which riddim a song is on ----------------

    private val songRiddims = HashMap<String, List<String>>()

    /** The riddim a song is on, or null. Worker thread only. */
    fun riddimOf(ctx: Context, t: DjSet.Track): String? = riddimsOf(ctx, t).firstOrNull()

    /** The riddim a song is known to be on (from look-ups already made; no network), for the decks' display. */
    fun known(uri: String): String? = songRiddims[uri]?.firstOrNull()

    /**
     * Every riddim name a song is released under, best first. Riddim songs are often repackaged: the exact version
     * picked may sit on one riddim album (e.g. "Conquest Paradise Riddim") while the riddim is better known, with
     * more songs, under another ("Tweety Bird Riddim"). So: every riddim album the same song by the same artist is on
     * (on Deezer and on Spotify). The caller takes the one with the most songs.
     */
    fun riddimsOf(ctx: Context, t: DjSet.Track): List<String> {
        songRiddims[t.uri]?.let { return it }
        cached(ctx, "of4:${t.uri}")?.let { a -> return (0 until a.length()).map { a.getString(it) }.also { songRiddims[t.uri] = it } }
        val titles = titlesOf(t.title)
        val keys = titles.map { norm(it) }.toSet()
        val artist = t.artist.split(", ").first()
        val names = LinkedHashSet<String>()
        var ok = false
        for (q in titles.flatMap { listOf("artist:\"$artist\" track:\"$it\"", "$artist $it riddim", "$it riddim") }) {
            val r = deezer("/search?q=${enc(q)}&limit=25") ?: continue
            ok = true
            for (h in items(r)) {
                if (norm(h.optString("title")) !in keys) continue
                val sameArtist = norm(h.optJSONObject("artist")?.optString("name") ?: "").contains(norm(artist))
                val n = nameFrom(h.optJSONObject("album")?.optString("title") ?: "") ?: continue
                if (sameArtist) names.add(n)                    // another artist's song of that name is another song
            }
        }
        run {
            // and on Spotify: the song's own album, and the same song on riddim albums (the two catalogues file
            // riddim songs differently: on Deezer "Prayer" is on Soul Food Riddim, on Spotify on Tweety Bird Riddim)
            val own = SpotifyApi.track(ctx, t.uri)
            own?.album?.let { nameFrom(it) }?.let { names.add(it) }
            for (h in titles.flatMap { SpotifyApi.searchTracks(ctx, "$it $artist riddim", 10) }) {
                if (norm(h.title) !in keys) continue
                val n = nameFrom(h.album) ?: continue
                if (norm(h.artist).contains(norm(artist))) names.add(n)
            }
            ok = ok || own != null
        }
        val list = names.distinctBy { norm(it) }      // the same riddim under slightly different spellings counts once
        songRiddims[t.uri] = list
        if (ok) keep(ctx, "of4:${t.uri}", JSONArray(list))
        Log.i(TAG, "riddims of ${t.title}: $list")
        return list
    }

    // ---------------- the next riddim ----------------

    /**
     * The next riddim for a riddim mix: other riddims the artists of this one have voiced (same scene and era), each
     * judged by its most popular song's energy (measured, DjEnergy) and tempo against what's playing; the closest
     * one not played yet, with its `count` most popular songs. Null when none is found. Worker thread only.
     */
    fun nextRiddim(ctx: Context, artists: List<String>, done: Set<String>, energy: Double?, bpm: Double?, count: Int, style: String? = null): Pair<String, List<DjSet.Track>>? {
        val doneN = done.map { norm(it) }.toSet()
        val names = LinkedHashSet<String>()
        for (a in artists.map { it.split(", ").first() }.distinct().take(4)) {
            val voiced = cached(ctx, "artist:${norm(a)}")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                ?: deezer("/search?q=${enc("artist:\"$a\" riddim")}&limit=50")?.let { r ->
                    items(r).mapNotNull { nameFrom(it.optJSONObject("album")?.optString("title") ?: "") }.distinctBy { norm(it) }
                        .also { keep(ctx, "artist:${norm(a)}", JSONArray(it)) }
                } ?: emptyList()
            voiced.filter { norm(it) !in doneN }.forEach { names.add(it) }
            if (names.size >= 6) break
        }
        if (names.isEmpty()) deezer("/search/album?q=riddim&limit=25")?.let { r ->
            items(r).mapNotNull { nameFrom(it.optString("title")) }.filter { norm(it) !in doneN }.forEach { names.add(it) }
        }
        var best: Pair<String, List<DjSet.Track>>? = null; var bestScore = Double.MAX_VALUE
        // each candidate is judged by its most popular song only (one Spotify look-up, not one per song: Spotify's
        // request allowance is small); the winner's songs are fetched at the end
        for (name in names.take(5)) {
            if (songCount(ctx, name) < 3) continue
            val top = mates(ctx, name, emptySet(), 1).firstOrNull() ?: continue
            val brain = DjBrain.useBrain(ctx)
            if (brain) DjBrain.prefill(ctx, listOf(top))      // measured tempo / energy from the analysis service
            val e = if (brain) DjEnergy.of(ctx, top.uri) else DjEnergy.measure(ctx, top)
            val b = DjMusic.info(ctx, top, fetch = !brain)?.bpm?.takeIf { it > 0 }
            // the next riddim stays in the set's style and tempo, the same rule as any next song: rather no riddim at all
            val kind = DjStyle.of(ctx, top, fetch = true)?.kind
            val chosen = DjMusic.chosenGenres(ctx)
            val clash = when {
                kind == null -> true                         // an unknown style is no proof it fits: Hands Up took Pleasure to Diesel
                DjMusic.SOFT_RIDDIM in chosen || DjMusic.ROOTS in chosen -> kind == "dancehall"
                DjMusic.DANCEHALL in chosen -> kind == "roots"
                else -> style != null && kind != style
            }
            val gap = if (bpm != null && b != null) DjMusic.fold(b) - DjMusic.fold(bpm) else null
            if (clash || (bpm != null && (gap == null || gap > 0.7 || gap < -4.0))) {
                Log.i(TAG, "next riddim $name skipped: ${kind ?: "style unknown"}, ${b?.toInt()} BPM")
                continue
            }
            var score = 0.0
            score += if (energy != null && e != null) 3.0 * Math.abs(e - energy) else 0.5
            // tempo first: a riddim more than 2 BPM away from what's playing is a poor follow-up
            score += if (bpm != null && b != null) {
                val d = DjMusic.fold(b) - DjMusic.fold(bpm)
                // up to 2 BPM faster, or a little slower (sped up): fine; else a poor follow-up (tempo only goes up)
                if (d <= 2.0 && DjMusic.fold(b) >= DjMusic.fold(bpm) / 1.03) Math.abs(d) * 0.15 else 1.5 + Math.abs(d) * 0.2
            } else 0.8
            Log.i(TAG, "next riddim candidate $name: energy ${e?.let { "%.2f".format(it) }}, ${b?.toInt()} BPM, score ${"%.2f".format(score)}")
            if (score < bestScore) { bestScore = score; best = name to listOf(top) }
        }
        val name = best?.first ?: return null
        val songs = mates(ctx, name, emptySet(), count)
        if (songs.size < 3) return null
        if (DjBrain.useBrain(ctx)) DjBrain.prefill(ctx, songs)
        agreeTempo(ctx, songs)
        return name to songs
    }

    // ---------------- a riddim's songs ----------------

    /** The riddim's songs, most popular first, as (title, artist): from its albums on Deezer, else on Spotify. */
    private fun riddimSongs(ctx: Context, riddim: String): List<Pair<String, String>> {
        val want = norm(riddim)
        cached(ctx, "songs:$want")?.let { a -> return (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("t") to it.getString("a") } }
        val albums = items(deezer("/search/album?q=${enc(riddim)}&limit=10")).filter { norm(it.optString("title")).contains(want) }.take(2)
        var songs = albums.flatMap { al -> items(deezer("/album/${al.optLong("id")}/tracks?limit=50")) }
            .sortedByDescending { it.optLong("rank") }
            .map { it.optString("title") to (it.optJSONObject("artist")?.optString("name") ?: "") }
        var from = "Deezer"
        if (songs.isEmpty()) {
            val sp = SpotifyApi.searchAlbums(ctx, riddim, 10).filter { norm(it.name).contains(want) }.take(2)
            songs = sp.flatMap { SpotifyApi.albumTracks(ctx, it) }.map { it.title to it.artist }
            from = "Spotify"
        }
        Log.i(TAG, "riddim $riddim: ${songs.size} songs ($from)")
        if (songs.isNotEmpty()) keep(ctx, "songs:$want", JSONArray(songs.map { JSONObject().put("t", it.first).put("a", it.second) }))
        return songs
    }

    /** How many songs the riddim has (Deezer / remembered; no Spotify ids needed). */
    fun songCount(ctx: Context, riddim: String) = riddimSongs(ctx, riddim).size

    /** The song's Spotify id (one search, remembered); null when Spotify doesn't have it or can't be asked now. */
    private fun onSpotify(ctx: Context, title: String, artist: String): DjSet.Track? {
        val key = "sp:${norm(title)}|${norm(artist)}"
        cached(ctx, key)?.let { a -> return if (a.length() == 3) DjSet.Track(a.getString(0), a.getString(1), a.getString(2)) else null }
        val main = artist.split(", ", " & ", " feat").first()
        val hits = SpotifyApi.searchTracks(ctx, "track:\"${title.substringBefore(" (")}\" artist:\"$main\"", 5)
        if (!SpotifyApi.lastSearchOk) return null                     // Spotify couldn't be asked: try again later
        val hit = hits.firstOrNull { norm(it.title) == norm(title) } ?: hits.firstOrNull()
        keep(ctx, key, if (hit != null) JSONArray(listOf(hit.uri, hit.title, hit.artist)) else JSONArray())
        return hit?.let { DjSet.Track(it.uri, it.title, it.artist) }
    }

    /** Up to `count` popular songs on the riddim, not counting `skip` (by title), ready to play. Worker thread only. */
    fun mates(ctx: Context, riddim: String, skip: Set<String>, count: Int): List<DjSet.Track> {
        val seen = HashSet(skip.map { norm(it) })
        val out = ArrayList<DjSet.Track>()
        for ((title, artist) in riddimSongs(ctx, riddim)) {
            if (out.size >= count) break
            if (!seen.add(norm(title))) continue
            onSpotify(ctx, title, artist)?.let { it.riddim = riddim; out.add(it); songRiddims.putIfAbsent(it.uri, listOf(riddim)) }
        }
        Log.i(TAG, "riddim $riddim: ${out.map { it.title }}")
        return out
    }
}

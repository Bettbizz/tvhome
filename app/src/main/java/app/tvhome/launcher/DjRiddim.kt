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
 *
 * The Space's catalogue comes first (brain/riddims.py, from Riddim World): a riddim there has its own tracklist and tempo, so
 * no album title can pull in another riddim's songs. Album names are only for riddims it doesn't have yet.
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
        val told = songs.firstNotNullOfOrNull { it.riddim }?.let { inCatalogue(ctx, it) }?.optDouble("bpm", 0.0)?.takeIf { it > 0 }
        if (told != null) {
            // the catalogue's figure stands: no reading of ours replaces it, then or later
            val truth = DjMusic.fold(told)
            for (t in songs.distinctBy { it.uri }) {
                if (p.getString(t.uri, null) == null) DjBrain.storePool(ctx, t.uri, JSONObject().put("bpm", truth), DjMusic.chosenGenres(ctx).firstOrNull() ?: DjMusic.REGGAE)
                val o = p.getString(t.uri, null)?.let { JSONObject(it) } ?: continue
                p.edit().putString(t.uri, o.put("bpm", truth).put("measured", truth).put("dz", 0.0).put("src", DjBrain.bpmSource(ctx)).put("v", 4).put("brain", "catalogue").toString()).apply()
                t.bpm = truth
            }
            Log.i(TAG, "riddim tempo: ${songs.size} songs at ${"%.0f".format(truth)} BPM (the catalogue's)")
            return
        }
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

    // VP's "Riddim Driven: Just Friends" series names the riddim after the colon (Admiral Tibet's Informer is on it)
    private val drivenRe = Regex("""(?i)^riddim driven\s*[:\-–]\s*(.+?)\s*(?:\(.*)?$""")

    fun nameFrom(album: String): String? =
        drivenRe.find(album.trim())?.groupValues?.get(1)?.takeIf { it.length >= 3 }?.let { "$it Riddim" } ?: nameRe.find(album)?.groupValues?.get(1)?.trim()?.replace(Regex("""\s+"""), " ")?.takeIf { it.length > 6 }

    private fun norm(s: String) = s.lowercase().replace("&", "and").substringBefore(" - ").substringBefore(" (").substringBefore(" [").replace(Regex("[^a-z0-9]"), "")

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

    // ---------------- the catalogue ----------------

    private val catalogued = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    private val notASong = Regex("""(?i)instrumental|\bversion\b|\bdub\b|riddim""")

    private fun matchedCuts(r: JSONObject): Int {
        val cuts = r.optJSONArray("cuts") ?: return 0
        return (0 until cuts.length()).count { cuts.optJSONObject(it)?.optString("isrc")?.isNotBlank() == true }
    }

    /** A catalogue riddim kept for the set, with only what the TV needs: name, tempo, style and its songs. */
    private fun remember(ctx: Context, r: JSONObject): JSONObject {
        val cuts = JSONArray()
        r.optJSONArray("cuts")?.let { a ->
            for (i in 0 until a.length()) {
                val c = a.optJSONObject(i) ?: continue
                val isrc = c.optString("isrc")
                if (notASong.containsMatchIn(c.optString("title")) || (isrc.isBlank() && c.optString("artist").isBlank())) continue
                cuts.put(JSONObject().put("t", c.optString("title")).put("a", c.optString("artist")).put("i", isrc))
            }
        }
        val o = JSONObject().put("name", r.optString("name")).put("bpm", r.optDouble("bpm", 0.0)).put("style", r.optString("style")).put("year", r.optInt("year")).put("cuts", cuts)
        catalogued[norm(r.optString("name"))] = o
        keep(ctx, "cat:${norm(r.optString("name"))}", JSONArray().put(o))
        return o
    }

    /** Catalogue riddims whose name has `q`: name, year, BPM, style and how many songs can play. Worker thread. */
    fun search(ctx: Context, q: String): List<JSONObject> {
        val a = DjBrain.catalogue(ctx, JSONObject().put("name", q).put("limit", 20)) ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { r ->
            remember(ctx, r)
            JSONObject().put("name", r.optString("name")).put("year", r.optInt("year")).put("bpm", r.optDouble("bpm", 0.0))
                .put("style", r.optString("style")).put("songs", matchedCuts(r))
        }
    }

    private fun inCatalogue(ctx: Context, riddim: String): JSONObject? =
        catalogued[norm(riddim)] ?: cached(ctx, "cat:${norm(riddim)}")?.optJSONObject(0)?.also { catalogued[norm(riddim)] = it }

    /** The catalogue's riddims with this song, most playable songs first; empty when it has none, null when it couldn't be asked. */
    private fun catalogueOf(ctx: Context, t: DjSet.Track): List<String>? {
        cached(ctx, "catof2:${t.uri}")?.let { a -> return (0 until a.length()).map { a.getString(it) } }
        val found = ArrayList<JSONObject>()
        for (title in titlesOf(t.title)) {
            val a = DjBrain.catalogue(ctx, JSONObject().put("title", title).put("artist", t.artist)) ?: return null
            found += (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        }
        val names = found.distinctBy { it.optString("slug") }.sortedByDescending { matchedCuts(it) }.map { remember(ctx, it).getString("name") }
        keep(ctx, "catof2:${t.uri}", JSONArray(names))
        Log.i(TAG, "catalogue has ${t.title} on: $names")
        return names
    }

    /**
     * Whether a riddim's songs share one recorded instrumental, so one speed. Not one from before 2000 or of no known year:
     * those were replayed for decades (Diseases, the Mad Mad riddim of the 80s, has 121 cuts) and their songs really do differ.
     */
    fun oneInstrumental(ctx: Context, riddim: String): Boolean {
        val c = inCatalogue(ctx, riddim) ?: return true
        return !c.has("year") || c.optInt("year") >= 2000
    }

    /** The song is on a catalogue riddim. Worker thread only. */
    fun onCatalogue(ctx: Context, t: DjSet.Track) = catalogueOf(ctx, t)?.isNotEmpty() == true

    /** The menu genre of a catalogue riddim, or null when it isn't one. */
    fun genreOf(ctx: Context, riddim: String): Long? = when (inCatalogue(ctx, riddim)?.optString("style")) {
        "dancehall" -> DjMusic.DANCEHALL; "reggae" -> DjMusic.SOFT_RIDDIM; "soca" -> -7L; else -> null
    }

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
        catalogueOf(ctx, t)?.takeIf { it.isNotEmpty() }?.let { songRiddims[t.uri] = it; return it }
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
     * The catalogue answers first, with riddims of the set's style inside the tempo rule; only when it can't be asked
     * do the artists' other riddims count.
     */
    fun nextRiddim(ctx: Context, artists: List<String>, done: Set<String>, energy: Double?, bpm: Double?, count: Int, style: String? = null): Pair<String, List<DjSet.Track>>? {
        val doneN = done.map { norm(it) }.toSet()
        val names = LinkedHashSet<String>()
        val chosenNow = DjMusic.chosenGenres(ctx)
        // the riddim playing decides when the catalogue knows it: a genre taken from one song can say dancehall on a reggae riddim
        val wanted = done.toList().asReversed().firstNotNullOfOrNull { inCatalogue(ctx, it)?.optString("style")?.takeIf { s -> s.isNotBlank() } } ?: when {
            -7L in chosenNow -> "soca"
            DjMusic.SOFT_RIDDIM in chosenNow || DjMusic.ROOTS in chosenNow -> "reggae"
            DjMusic.DANCEHALL in chosenNow || style == "dancehall" -> "dancehall"
            else -> "reggae"
        }
        val held = bpm?.let { DjMusic.fold(it) } ?: 0.0
        val query = JSONObject().put("style", wanted).put("lo", if (held > 0) held - 4.0 else 0.0).put("hi", if (held > 0) held + 0.7 else 0.0).put("limit", 60)
        val listed = DjBrain.catalogue(ctx, query)
        if (listed != null) {
            val fits = (0 until listed.length()).mapNotNull { listed.optJSONObject(it) }.filter { norm(it.optString("name")) !in doneN && matchedCuts(it) >= 3 }
            fits.take(12).shuffled().take(5).forEach { names.add(remember(ctx, it).getString("name")) }
            Log.i(TAG, "catalogue: ${fits.size} $wanted riddims at ${"%.1f".format(held)} BPM")
        } else for (a in artists.map { it.split(", ").first() }.distinct().take(4)) {
            val voiced = cached(ctx, "artist:${norm(a)}")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                ?: deezer("/search?q=${enc("artist:\"$a\" riddim")}&limit=50")?.let { r ->
                    items(r).mapNotNull { nameFrom(it.optJSONObject("album")?.optString("title") ?: "") }.distinctBy { norm(it) }
                        .also { keep(ctx, "artist:${norm(a)}", JSONArray(it)) }
                } ?: emptyList()
            voiced.filter { norm(it) !in doneN }.forEach { names.add(it) }
            if (names.size >= 6) break
        }
        if (listed == null && names.isEmpty()) deezer("/search/album?q=riddim&limit=25")?.let { r ->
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
            val cat = inCatalogue(ctx, name)
            val b = cat?.optDouble("bpm", 0.0)?.takeIf { it > 0 } ?: DjMusic.info(ctx, top, fetch = !brain)?.bpm?.takeIf { it > 0 }
            // the next riddim stays in the set's style and tempo, the same rule as any next song: rather no riddim at all
            val kind = if (cat != null) wanted else DjStyle.of(ctx, top, fetch = true)?.kind
            val chosen = DjMusic.chosenGenres(ctx)
            val clash = when {
                cat != null -> false                         // asked for in that style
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
        inCatalogue(ctx, riddim)?.optJSONArray("cuts")?.let { a ->
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.sortedBy { it.optString("i").isBlank() }.map { it.getString("t") to it.getString("a") }
        }
        cached(ctx, "songs:$want")?.let { a -> return (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("t") to it.getString("a") } }
        // its albums by name, and VP's "Riddim Driven: <name>" for it (that one has no "riddim" after the name)
        val driven = "Riddim Driven " + riddim.replace(Regex("""(?i)\s+riddim$"""), "")
        val albums = (items(deezer("/search/album?q=${enc(riddim)}&limit=10")) + items(deezer("/search/album?q=${enc(driven)}&limit=10")))
            .filter { a -> val t = a.optString("title"); norm(t).contains(want) || nameFrom(t)?.let { norm(it) == want } == true }
            .distinctBy { it.optLong("id") }.take(2)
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
    private fun onSpotify(ctx: Context, title: String, artist: String, isrc: String = "", exact: Boolean = false): DjSet.Track? {
        val key = "sp:${norm(title)}|${norm(artist)}"
        // an ISRC can be another song ("Call Me" matched "Call Me Maybe (Speed Up)"): for a tracklist, the title has to be the title
        cached(ctx, key)?.let { a -> if ((a.length() == 3 && (!exact || norm(a.getString(1)) == norm(title))) || !exact) return if (a.length() == 3) DjSet.Track(a.getString(0), a.getString(1), a.getString(2)) else null }
        val main = artist.split(", ", " & ", " feat").first()
        // the exact recording when the catalogue knows it; else that title by that artist, never just the nearest hit
        if (isrc.isNotBlank()) SpotifyApi.searchTracks(ctx, "isrc:$isrc", 1).firstOrNull()?.takeIf { norm(it.title) == norm(title) }?.let { hit ->
            keep(ctx, key, JSONArray(listOf(hit.uri, hit.title, hit.artist)))
            return DjSet.Track(hit.uri, hit.title, hit.artist)
        }
        val hits = SpotifyApi.searchTracks(ctx, "track:\"${title.substringBefore(" (")}\" artist:\"$main\"", 5)
        if (!SpotifyApi.lastSearchOk) return null                     // Spotify couldn't be asked: try again later
        val hit = if (exact) hits.firstOrNull { norm(it.title) == norm(title) && norm(it.artist).contains(norm(main)) }
            else hits.firstOrNull { norm(it.title) == norm(title) } ?: hits.firstOrNull()
        keep(ctx, key, if (hit != null) JSONArray(listOf(hit.uri, hit.title, hit.artist)) else JSONArray())
        return hit?.let { DjSet.Track(it.uri, it.title, it.artist) }
    }

    /** Up to `count` popular songs on the riddim, not counting `skip` (by title), ready to play. Worker thread only. */
    fun mates(ctx: Context, riddim: String, skip: Set<String>, count: Int): List<DjSet.Track> {
        val seen = HashSet(skip.map { norm(it) })
        val out = ArrayList<DjSet.Track>()
        val cuts = inCatalogue(ctx, riddim)?.optJSONArray("cuts")
        val isrcs = cuts?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.associate { (norm(it.optString("t")) + "|" + norm(it.optString("a"))) to it.optString("i") } } ?: emptyMap()
        for ((title, artist) in riddimSongs(ctx, riddim)) {
            if (out.size >= count) break
            if (!seen.add(norm(title))) continue
            onSpotify(ctx, title, artist, isrcs[norm(title) + "|" + norm(artist)] ?: "", exact = cuts != null)?.let { it.riddim = riddim; out.add(it); songRiddims.putIfAbsent(it.uri, listOf(riddim)) }
        }
        Log.i(TAG, "riddim $riddim: ${out.map { it.title }}")
        return out
    }
}

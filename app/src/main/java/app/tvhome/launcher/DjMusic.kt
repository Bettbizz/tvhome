package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin

/**
 * How the AI DJ picks the next song: tempo first (close BPM, half / double time counts as the same groove, so the
 * beatmatch needs only a small speed nudge), then energy (the set follows a curve that builds and breathes), then
 * relevance (same genre, related artists, never the same artist twice running). Spotify no longer gives new apps
 * tempo, energy or related-artist data, so it comes from Deezer's public catalogue: BPM, loudness (gain), popularity
 * (rank), genre and related artists. Looked up once per song and kept in prefs "dj_music".
 */
internal object DjMusic {
    private const val TAG = "TvDj"
    private val related = HashMap<Long, Set<Long>>()

    class Info(val bpm: Double, val gain: Double, val rank: Long, val artistId: Long, val genreId: Long) {
        /** 0..1: faster and louder songs count as more energetic. */
        val energy: Double get() {
            val b = if (bpm > 0) fold(bpm) else 110.0
            val tempo = ((b - 75) / 70).coerceIn(0.0, 1.0)
            val loud = if (gain != 0.0) ((gain + 16) / 12).coerceIn(0.0, 1.0) else 0.5
            return 0.55 * tempo + 0.45 * loud
        }
    }

    /** Tempo in the 75-150 BPM range (Deezer often reports half or double time). */
    fun fold(bpm: Double): Double { var b = bpm; while (b > 150) b /= 2; while (b < 75) b *= 2; return b }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)

    private fun get(url: String): JSONObject = JSONObject(URL(url).readText())

    /** Deezer data for a song (cached); null when not cached and fetch is false, or the network failed. */
    fun info(ctx: Context, t: DjSet.Track, fetch: Boolean = true): Info? {
        prefs(ctx).getString(t.uri, null)?.let { s ->
            val o = JSONObject(s)
            return Info(o.optDouble("bpm"), o.optDouble("gain"), o.optLong("rank"), o.optLong("artist"), o.optLong("genre"))
        }
        if (!fetch) return null
        return try {
            val a = t.artist.split(", ", " & ", " feat").first()
            val q = URLEncoder.encode("$a ${t.title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
            val hits = get("https://api.deezer.com/search?q=$q&limit=1").getJSONArray("data")
            val info = if (hits.length() == 0) Info(0.0, 0.0, 0, 0, 0) else {
                val hit = hits.getJSONObject(0)
                val tr = get("https://api.deezer.com/track/${hit.getLong("id")}")
                val albumId = hit.optJSONObject("album")?.optLong("id") ?: 0
                val genre = if (albumId > 0) try { get("https://api.deezer.com/album/$albumId").optLong("genre_id") } catch (_: Exception) { 0L } else 0L
                Info(tr.optDouble("bpm", 0.0), tr.optDouble("gain", 0.0), hit.optLong("rank"), hit.optJSONObject("artist")?.optLong("id") ?: 0, genre)
            }
            prefs(ctx).edit().putString(t.uri, JSONObject().put("bpm", info.bpm).put("gain", info.gain).put("rank", info.rank)
                .put("artist", info.artistId).put("genre", info.genreId).toString()).apply()
            info
        } catch (e: Exception) {
            Log.w(TAG, "deezer ${t.title}: $e"); null
        }
    }

    /** What Deezer said about a song found there first: nothing to look up when it's picked. */
    fun note(ctx: Context, uri: String, f: DjSource.Found, genre: Long) {
        prefs(ctx).edit().putString(uri, JSONObject().put("bpm", f.bpm).put("gain", f.gain).put("rank", f.rank)
            .put("artist", f.artistId).put("genre", genre).toString()).apply()
    }

    private fun drums(ctx: Context, uri: String): DoubleArray? = ctx.getSharedPreferences("dj_drums", Context.MODE_PRIVATE)
        .getString(uri, null)?.split(",")?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 48 }?.toDoubleArray()

    /**
     * How far apart two songs' drums are (about 0.3 alike, 0.8 very different), from their one-bar patterns (DjBrain):
     * kick, snare and hats on 16 steps, whichever beat their bars happen to start on. null: not analysed yet.
     */
    fun drumGap(ctx: Context, a: DjSet.Track, b: DjSet.Track): Double? {
        val p = drums(ctx, a.uri) ?: return null
        val q = drums(ctx, b.uri) ?: return null
        val weight = doubleArrayOf(1.2, 1.0, 0.5)
        return listOf(0, 4, 8, 12).minOf { r ->
            var sum = 0.0
            for (band in 0 until 3) for (s in 0 until 16) {
                val d = p[band * 16 + s] - q[band * 16 + (s + r) % 16]
                sum += weight[band] * d * d
            }
            Math.sqrt(sum / 48)
        }
    }

    /**
     * How busy a song's groove is, 0-1: the share of its 16 steps that carry a hit, kick and snare counted most. Its
     * shape (drumGap) doesn't say it: the patterns are scaled per band, so a sebene's running guitar and a slow rumba's
     * sparse one-drop can share a shape and a tempo and still move a floor very differently.
     */
    fun busyness(ctx: Context, t: DjSet.Track): Double? {
        val p = drums(ctx, t.uri) ?: return null
        val w = doubleArrayOf(1.2, 1.0, 0.6)
        var sum = 0.0
        for (band in 0 until 3) sum += w[band] * (0 until 16).count { p[band * 16 + it] >= 0.6 } / 16.0
        return sum / w.sum()
    }

    /** The last pick's best few, best first: the AI DJ chooses among them (DjSet.askAi). */
    @Volatile var shortlist: List<DjSet.Track> = emptyList()

    /** What the AI DJ is told about a song: only what we've measured. */
    fun describe(ctx: Context, t: DjSet.Track, cur: DjSet.Track?): JSONObject {
        val i = info(ctx, t, fetch = false)
        val o = JSONObject().put("title", t.title).put("artist", t.artist)
        i?.bpm?.takeIf { it > 0 }?.let { o.put("bpm", Math.round(fold(it) * 10) / 10.0) }
        energyOf(ctx, t, i).let { (e, measured) -> if (measured) o.put("energy", Math.round(e * 100) / 100.0) }
        DjEnergy.keyOf(ctx, t.uri)?.let { o.put("key", it) }
        busyness(ctx, t)?.let { o.put("busy", Math.round(it * 100) / 100.0) }
        if (cur != null) drumGap(ctx, cur, t)?.let { o.put("drums_unlike_now", Math.round(it * 100) / 100.0) }
        DjStyle.of(ctx, t, fetch = false)?.let { s -> s.kind?.let { o.put("style", it) }; if (s.year > 0) o.put("year", s.year) }
        t.riddim?.let { o.put("riddim", it) }
        return o
    }

    /** Whether the last pick found a song at the tempo (false: only the closest ones were left). */
    @Volatile var inReach = true

    private fun relatedTo(artistId: Long): Set<Long> {
        if (artistId <= 0) return emptySet()
        related[artistId]?.let { return it }
        val set = try {
            val arr = get("https://api.deezer.com/artist/$artistId/related?limit=40").getJSONArray("data")
            (0 until arr.length()).map { arr.getJSONObject(it).getLong("id") }.toSet()
        } catch (_: Exception) { emptySet() }
        related[artistId] = set
        return set
    }

    /** Tempo distance, half and double time counting as the same groove. */
    fun tempoGap(a: Double, b: Double): Double = listOf(0.5, 1.0, 2.0).minOf { abs(ln(b * it / a)) }

    /**
     * The energy the set aims for at song n, shaped like a Kenyan mixtape: a steady warm-up over the first six songs,
     * then a high plateau that breathes a little, and a short breather (two calmer songs) about every eleven songs
     * before climbing back.
     */
    fun energyTarget(n: Int): Double {
        val warm = 0.45 + 0.3 * (1 - Math.exp(-n / 3.0))
        val waves = 0.05 * sin(n / 2.5)
        val breather = if (n >= 9 && n % 11 in listOf(9, 10)) -0.17 else 0.0
        return (warm + waves + breather).coerceIn(0.35, 0.85)
    }

    /**
     * Steps between two keys on the Camelot wheel: 0 same key, 1 a neighbour (number +-1) or the relative
     * major / minor (same number), 2 a two-step "energy boost", 3 or more anything further.
     */
    fun keySteps(a: String, b: String): Int {
        val na = a.dropLast(1).toIntOrNull() ?: return 3; val nb = b.dropLast(1).toIntOrNull() ?: return 3
        val d = Math.abs(na - nb).let { minOf(it, 12 - it) }
        return if (a.last() == b.last()) d else d + 1
    }

    /** Measured energy (DjEnergy, from the song's sound) or, failing that, the old guess from BPM and loudness. */
    private fun energyOf(ctx: Context, t: DjSet.Track, i: Info?): Pair<Double, Boolean> =
        DjEnergy.of(ctx, t.uri)?.let { it to true } ?: ((i?.energy ?: 0.5) to false)

    // ---------------- genres ----------------

    /** Deezer's genres (ids from api.deezer.com/genre). Dancehall is filed under Reggae, most Kenyan music under African. */
    val genres = listOf(
        2L to "African music", 116L to "Rap / Hip hop", 165L to "R&B", 132L to "Pop",
        169L to "Soul & funk", 113L to "Dance", 106L to "Electro", 197L to "Latin", 75L to "Brazilian", 152L to "Rock",
        85L to "Alternative", 466L to "Folk", 84L to "Country", 153L to "Blues", 129L to "Jazz", 98L to "Classical",
        464L to "Metal"
    ) + DjSource.STYLES.map { it.first to it.second }      // Amapiano, Genge, Bongo (no Deezer genre: see DjSource)
    const val REGGAE = 144L                                // Deezer's one genre for all of it, split below
    const val DANCEHALL = -4L
    const val ROOTS = -5L
    const val SOFT_RIDDIM = -6L
    private val REGGAES = setOf(REGGAE, DANCEHALL, ROOTS, SOFT_RIDDIM)

    /** Reggae of any kind is among the chosen genres. */
    fun reggaeChosen(ctx: Context) = chosenGenres(ctx).any { it in REGGAES }

    /**
     * The genre a set takes from the song that starts it (worker thread): Amapiano, Genge or Bongo first; reggae
     * split by the artist's tags (dancehall / roots), anything else of it soft riddim; else Deezer's genre.
     */
    fun startGenre(ctx: Context, t: DjSet.Track): Long? {
        val style = DjSource.styleOf(ctx, t, fetch = true)
        if (style != null && style > DANCEHALL) return style
        val id = info(ctx, t, fetch = true)?.genreId ?: 0L
        val kind = DjStyle.of(ctx, t, fetch = true)?.kind
        // the reggae styles' artist lists only count for songs Deezer files as reggae, or not at all: a hip-hop artist
        // can be on a dancehall playlist
        if (id == REGGAE || kind != null || (style != null && id == 0L))
            return when (kind) { "dancehall" -> DANCEHALL; "roots" -> ROOTS; else -> style ?: SOFT_RIDDIM }
        return id.takeIf { g -> g > 0 && genres.any { it.first == g } }
    }

    /** The song itself is reggae of some kind (worker thread: it may look the style up). */
    fun isReggae(ctx: Context, t: DjSet.Track) = t.riddim != null || info(ctx, t, fetch = false)?.genreId == REGGAE ||
        DjStyle.of(ctx, t, fetch = true)?.kind != null

    /** The reggae genre a song on a riddim belongs to. */
    fun reggaeGenreOf(ctx: Context, t: DjSet.Track) = when (DjStyle.of(ctx, t, fetch = false)?.kind) {
        "dancehall" -> DANCEHALL; "roots" -> ROOTS; else -> SOFT_RIDDIM
    }

    /** A song in one of the styles: dancehall and roots go by the artist's tags when known, soft riddim by being on a riddim. */
    private fun inStyle(ctx: Context, t: DjSet.Track, id: Long): Boolean {
        val kind = DjStyle.of(ctx, t, fetch = false)?.kind
        val g = info(ctx, t, fetch = false)?.genreId ?: 0L
        if (id in REGGAES && g != 0L && g != REGGAE && kind == null) return false
        return when (id) {
            DANCEHALL -> kind == "dancehall" || (kind == null && DjSource.inStyle(ctx, t, id))
            ROOTS -> kind == "roots" || (kind == null && DjSource.inStyle(ctx, t, id))
            SOFT_RIDDIM -> (kind != "roots" && t.riddim != null) || DjSource.inStyle(ctx, t, id)
            else -> DjSource.inStyle(ctx, t, id)
        }
    }

    /** The genres you chose for DJ sets; empty means Auto (stay in the genre that's playing). */
    fun chosenGenres(ctx: Context): Set<Long> =
        prefs(ctx).getString("_genres", "")!!.split(",").mapNotNull { it.toLongOrNull() }.toSet()

    fun setGenres(ctx: Context, ids: Set<Long>) = prefs(ctx).edit().putString("_genres", ids.joinToString(",")).apply()

    fun genresLabel(ctx: Context): String {
        val ids = chosenGenres(ctx)
        return if (ids.isEmpty()) "Auto · stays in the genre that's playing"
        else genres.filter { it.first in ids }.joinToString(", ") { it.second }
    }

    /**
     * Best next song after `cur` from `left` (with Deezer data where it is already cached), for song number n of the
     * set. Genre first: only your chosen genres, or in Auto the genre now playing; the set leaves it only when no song
     * of it is left (songs not looked up yet stay in, at a cost). Then tempo, energy and relevance; lower is better,
     * with a little randomness among the best three so sets don't repeat.
     */
    fun pick(ctx: Context, cur: DjSet.Track?, left: List<DjSet.Track>, n: Int, recentKeys: List<String> = emptyList(),
             tempoNow: Double = 0.0, maxUp: Double = 2.0): DjSet.Track? {
        if (left.isEmpty()) return null
        // genres you chose are a rule, applied before anything else: only songs in them (a song Deezer has no genre
        // for counts as reggae when its artist is tagged dancehall / roots); the tempo window then works within them.
        // Only if none of your genres is left at all does the set play on with what there is
        val chosen0 = chosenGenres(ctx)
        val inChosen = if (chosen0.isEmpty()) left else left.filter { inGenres(ctx, it) }
        if (chosen0.isNotEmpty()) Log.i(TAG, "genres: ${inChosen.size} of ${left.size} songs left are in your genres")
        // none of them left (or Auto): stay near, before tempo is even looked at: genres related to the ones you chose
        // (soul -> R&B, pop), then the family of the genre playing, and only then anything
        fun genreOf(t: DjSet.Track) = info(ctx, t, fetch = false)?.genreId ?: 0L
        val curG = cur?.let { genreOf(it) }?.takeIf { it > 0 }
        @Suppress("NAME_SHADOWING") val left = inChosen.takeIf { chosen0.isNotEmpty() && it.isNotEmpty() }
            ?: left.filter { genreOf(it) in family(chosen0) }.takeIf { chosen0.isNotEmpty() && it.isNotEmpty() }
                ?.also { Log.i(TAG, "genres: ${it.size} songs left in genres related to yours") }
            ?: curG?.let { g -> left.filter { genreOf(it) in family(setOf(g)) || genreOf(it) == 0L } }?.takeIf { it.isNotEmpty() }
                ?.also { if (chosen0.isNotEmpty()) Log.i(TAG, "genres: ${it.size} songs left near the genre playing") }
            ?: left
        // tempo first, strictly: the next song is at the tempo playing or at most 4 BPM below it (it's then sped up to
        // it), never above; closest first, a wider window only when no song that close is left
        val tempoPool = if (tempoNow <= 0) left else {
            val withBpm = left.mapNotNull { t -> info(ctx, t, fetch = false)?.bpm?.takeIf { it > 0 }?.let { t to fold(it) } }
            val now = fold(tempoNow)
            listOf(1.0, 2.0, 3.0, 4.0).asSequence()
                .map { tol -> withBpm.filter { val d = it.second - now; d <= maxUp && d >= -tol }.map { it.first } }
                .firstOrNull { it.isNotEmpty() }?.also { p -> inReach = true; Log.i(TAG, "tempo ${"%.1f".format(now)}: ${p.size} songs within reach") }
                // none: songs whose listed tempo looks a 4:3 or 3:4 misread of one in reach (Genge listed at 133-136 plays
                // near 100; the beat tracker caught it on the songs that played), taken at that tempo; the tracker checks
                // each again once it plays
                ?: withBpm.mapNotNull { (t, b) -> listOf(b * 0.75, b * 4.0 / 3).map { fold(it) }.firstOrNull { val d = it - now; d <= maxUp && d >= -4.0 }?.let { t to it } }
                    .takeIf { it.isNotEmpty() }?.also { p ->
                        inReach = true; p.forEach { (t, b) -> t.bpm = b }
                        Log.i(TAG, "tempo ${"%.1f".format(now)}: ${p.size} songs within reach if their listed tempo is a 4:3 misread")
                    }?.map { it.first }
                // none within reach: the closest ones, not any song (a faster one costs more: it can't be matched)
                ?: withBpm.sortedBy { (_, b) -> if (b <= now) now - b else (b - now) * 3 }.take(3).map { it.first }
                    .also { p -> inReach = false; Log.i(TAG, "tempo ${"%.1f".format(now)}: none within reach, the ${p.size} closest") }.ifEmpty { left }
        }
        val ci = cur?.let { info(ctx, it) }
        val chosen = chosenGenres(ctx)
        val wanted: Set<Long> = if (chosen.isNotEmpty()) chosen else ci?.genreId?.takeIf { it > 0 }?.let { setOf(it) } ?: emptySet()
        val infos = tempoPool.associateWith { info(ctx, it, fetch = false) }   // not looked up yet: neutral (filled in the background)
        val pool = if (wanted.isEmpty()) tempoPool else {
            val inGenre = tempoPool.filter { (infos[it]?.genreId ?: 0) in wanted }
            val unknown = tempoPool.filter { (infos[it]?.genreId ?: 0) == 0L }
            (inGenre + unknown).ifEmpty { tempoPool }
        }
        val rel = ci?.let { relatedTo(it.artistId) } ?: emptySet()
        val curStyle = cur?.let { DjStyle.of(ctx, it, fetch = true) }
        // energy moves in small steps (as a DJ builds a set): from the current song toward the arc, at most 0.08
        val arc = energyTarget(n)
        val curE = cur?.let { energyOf(ctx, it, ci).first } ?: arc
        val target = curE + (arc - curE).coerceIn(-0.08, 0.08)
        val scored = pool.map { t ->
            val i = infos[t]
            var s = 0.0
            // genre: songs whose genre isn't known yet only when nothing better is there
            if (wanted.isNotEmpty() && (i?.genreId ?: 0) !in wanted) s += 1.5
            // style and era within the genre: dancehall into roots reggae (or a 1979 song after a 2020 riddim) kills
            // the mood even though both are "reggae"
            s += DjStyle.distance(curStyle, DjStyle.of(ctx, t, fetch = false))
            // tempo first: a gap the beatmatch can absorb (under ~6 %) costs little, beyond that a lot
            s += if (ci != null && ci.bpm > 0 && i != null && i.bpm > 0) {
                val g = tempoGap(ci.bpm, i.bpm); if (g < 0.06) g * 10 else 0.8 + g * 12
            } else 0.6
            // energy next: measured songs close to the target step win; songs not measured yet only by the guess
            val (e, measured) = energyOf(ctx, t, i)
            s += if (measured) 3.0 * abs(e - target) + (if (abs(e - target) > 0.15) 0.6 else 0.0) else 0.35 + 1.0 * abs(e - target)
            // key: neighbours on the Camelot wheel mix in harmony; the same key a fourth time running is avoided so
            // the set keeps moving
            val ck = cur?.let { DjEnergy.keyOf(ctx, it.uri) }; val tk = DjEnergy.keyOf(ctx, t.uri)
            if (ck != null && tk != null) {
                val steps = keySteps(ck, tk)
                s += when (steps) { 0 -> 0.0; 1 -> 0.12; 2 -> 0.45; else -> 1.0 }
                if (steps == 0 && recentKeys.size >= 3 && recentKeys.takeLast(3).all { it == ck }) s += 0.35
            } else s += 0.3
            // drums: songs at one tempo can still have very different grooves; alike drums blend, a gentle preference
            // until it's been judged on real mixes
            s += cur?.let { drumGap(ctx, it, t) }?.let { (it - 0.3).coerceAtLeast(0.0) * 2.0 } ?: 0.2
            // and how busy: a half-time groove after a running one (or the reverse) drops or lifts the mood at one tempo
            val bc = cur?.let { busyness(ctx, it) }; val bt = busyness(ctx, t)
            s += if (bc != null && bt != null) (abs(bc - bt) - 0.12).coerceAtLeast(0.0) * 6.0 else 0.15
            // relevance: related artist; same artist twice running is avoided
            if (ci != null && i != null) {
                if (i.artistId in rel) s -= 0.3
                if (ci.artistId > 0 && ci.artistId == i.artistId) s += 0.6
            }
            t to s
        }.sortedBy { it.second }
        val best = scored.first().second
        shortlist = scored.take(8).map { it.first }
        return scored.take(3).filter { it.second <= best + 0.15 }.random().first
    }

    /** Whether a riddim run fits the genres you chose (riddims are reggae / dancehall). */
    /** Deezer genres that sit well together: a set leaving its genre moves within its family first. */
    private val FAMILIES = listOf(setOf(169L, 165L, 132L), REGGAES, setOf(2L), setOf(116L), setOf(113L, 106L),
        setOf(197L, 75L), setOf(152L, 85L, 464L), setOf(129L, 153L), setOf(466L, 84L),
        setOf(DjSource.AMAPIANO, 113L, 2L), setOf(-2L, -3L, 2L), setOf(-8L, -9L))

    /** The genres given plus the rest of their families. */
    fun family(ids: Set<Long>): Set<Long> = ids + FAMILIES.filter { f -> f.any { it in ids } }.flatten()

    /** Whether a song is in the genres you chose (one Deezer has no genre for counts as reggae when its artist is
     *  tagged dancehall / roots); with none chosen (Auto), every song is. */
    fun inGenres(ctx: Context, t: DjSet.Track): Boolean {
        val chosen = chosenGenres(ctx)
        if (chosen.isEmpty()) return true
        val g = info(ctx, t, fetch = false)?.genreId ?: 0
        return g in chosen || (g == 0L && REGGAE in chosen && DjStyle.of(ctx, t, fetch = false)?.kind != null) ||
            chosen.any { it < 0 && inStyle(ctx, t, it) }
    }

    fun riddimsAllowed(ctx: Context) = chosenGenres(ctx).isEmpty() || reggaeChosen(ctx)

    /** Whether a song fits the chosen genres (Auto: anything; not looked up yet: yes). */
    fun fits(ctx: Context, t: DjSet.Track): Boolean {
        val chosen = chosenGenres(ctx)
        if (chosen.isEmpty()) return true
        val g = info(ctx, t, fetch = false)?.genreId ?: 0
        return g == 0L || g in chosen
    }
}

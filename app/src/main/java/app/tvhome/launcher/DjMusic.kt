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

    /** The energy the set aims for at song n: warms up over the first songs, then rises and falls gently. */
    fun energyTarget(n: Int): Double = (0.45 + 0.3 * (1 - Math.exp(-n / 4.0)) + 0.12 * sin(n / 3.0)).coerceIn(0.3, 0.9)

    /**
     * Best next song after `cur` from `left` (all with info looked up where possible), for song number n of the set.
     * Lower score is better; a little randomness among the best three keeps sets from repeating.
     */
    fun pick(ctx: Context, cur: DjSet.Track?, left: List<DjSet.Track>, n: Int): DjSet.Track? {
        if (left.isEmpty()) return null
        val ci = cur?.let { info(ctx, it) }
        val rel = ci?.let { relatedTo(it.artistId) } ?: emptySet()
        val target = energyTarget(n)
        val scored = left.map { t ->
            val i = info(ctx, t, fetch = false)      // songs not looked up yet just score neutral (filled in the background)
            var s = 0.0
            // tempo: a gap the beatmatch can absorb (under ~6 %) costs little, beyond that a lot
            s += if (ci != null && ci.bpm > 0 && i != null && i.bpm > 0) {
                val g = tempoGap(ci.bpm, i.bpm); if (g < 0.06) g * 8 else 0.5 + g * 10
            } else 0.6
            // energy: close to where the set should be now
            s += 1.2 * abs((i?.energy ?: 0.5) - target)
            // relevance: same genre, related artist; same artist twice running is avoided
            if (ci != null && i != null) {
                if (ci.genreId > 0 && ci.genreId == i.genreId) s -= 0.25
                if (i.artistId in rel) s -= 0.3
                if (ci.artistId > 0 && ci.artistId == i.artistId) s += 0.6
            }
            t to s
        }.sortedBy { it.second }
        // variety: any of the best three that score nearly as well as the best
        val best = scored.first().second
        return scored.take(3).filter { it.second <= best + 0.15 }.random().first
    }
}

package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Where a song's choruses are, so the AI DJ can bring the next song in over one (DJs love fading out in a chorus).
 * From time-synced lyrics on LRCLIB (lrclib.net, free and open): the chorus is the block of lines that comes back in
 * the same order most often (8-45 s long), and each time it comes back is a chorus with its start and end. Only a
 * lyrics version whose length matches Spotify's (within 3 s) is used, so the timestamps fit. Kept in prefs
 * "dj_lyrics" per song; songs without synced lyrics have none.
 */
internal object DjLyrics {
    private const val TAG = "TvDj"

    class Chorus(val startMs: Long, val endMs: Long)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_lyrics", Context.MODE_PRIVATE)

    /** Choruses of a song (empty when none are known). Network on first use: worker thread only. */
    fun choruses(ctx: Context, t: DjSet.Track, durationMs: Long): List<Chorus> {
        prefs(ctx).getString(t.uri, null)?.let { return decode(it) }
        if (DjBrain.useBrain(ctx)) return emptyList()           // the analysis service fills these in
        val found = try { lookup(t, durationMs) } catch (e: Exception) { Log.w(TAG, "lyrics ${t.title}: $e"); return emptyList() }
        prefs(ctx).edit().putString(t.uri, encode(found)).apply()
        Log.i(TAG, "choruses of ${t.title}: ${found.map { "${it.startMs / 1000}-${it.endMs / 1000}" }}")
        return found
    }

    /**
     * When a song's singing ends (its last synced lyric line, plus a few seconds for it to be sung), or null when
     * unknown; for Amapiano, whose tracks hand over after their vocals. Kept as "v:<uri>". Worker thread only.
     */
    fun vocalsEnd(ctx: Context, t: DjSet.Track, durationMs: Long): Long? {
        prefs(ctx).getString("v:${t.uri}", null)?.toLongOrNull()?.let { return it.takeIf { v -> v > 0 } }
        val lines = try { lines(t, durationMs) } catch (e: Exception) { Log.w(TAG, "lyrics ${t.title}: $e"); return null }
        val end = lines.takeIf { it.size >= 4 }?.last()?.ms?.plus(5_000)
        prefs(ctx).edit().putString("v:${t.uri}", "${end ?: -1}").apply()
        Log.i(TAG, "vocals of ${t.title}: ${end?.let { "end at ${it / 1000} s" } ?: "not known"}")
        return end
    }

    private fun get(url: String): String? {
        for (attempt in 0..2) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10000; c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "BizzfyTV-DJ/1.0 (personal TV launcher)")
            when (c.responseCode) {
                200 -> return c.inputStream.bufferedReader().readText()
                429, 503 -> Thread.sleep(2000L + attempt * 3000)     // busy: try again shortly
                else -> return null
            }
        }
        return null
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun lookup(t: DjSet.Track, durationMs: Long): List<Chorus> = find(lines(t, durationMs))

    /** The song's synced lyric lines (a version whose length matches Spotify's within 3 s), or none. */
    private fun lines(t: DjSet.Track, durationMs: Long): List<Line> {
        val artist = t.artist.split(", ", " & ", " feat").first()
        val title = t.title.substringBefore(" - ").substringBefore(" (")
        val body = get("https://lrclib.net/api/search?artist_name=${enc(artist)}&track_name=${enc(title)}") ?: return emptyList()
        val arr = JSONArray(body)
        val sec = durationMs / 1000.0
        val hit = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("syncedLyrics").isNotBlank() }
            .filter { durationMs <= 0 || Math.abs(it.optDouble("duration", 0.0) - sec) <= 3.0 }
            .minByOrNull { Math.abs(it.optDouble("duration", 0.0) - sec) } ?: return emptyList()
        return parse(hit.getString("syncedLyrics"))
    }

    private class Line(val ms: Long, val text: String)

    /** A song's synced lyrics as written (for karaoke on screen): start ms and line; empty when none. Worker thread. */
    fun synced(t: DjSet.Track, durationMs: Long): List<Pair<Long, String>> {
        val artist = t.artist.split(", ", " & ", " feat").first()
        val title = t.title.substringBefore(" - ").substringBefore(" (")
        val body = try { get("https://lrclib.net/api/search?artist_name=${enc(artist)}&track_name=${enc(title)}") } catch (e: Exception) { null } ?: return emptyList()
        val arr = JSONArray(body)
        val sec = durationMs / 1000.0
        // the version whose length is Spotify's (its timestamps fit); with the length unknown, the first synced one
        val hit = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("syncedLyrics").isNotBlank() }
            .filter { durationMs <= 0 || Math.abs(it.optDouble("duration", 0.0) - sec) <= 4.0 }
            .minByOrNull { if (durationMs > 0) Math.abs(it.optDouble("duration", 0.0) - sec) else 0.0 } ?: return emptyList()
        val re = Regex("""\[(\d+):(\d+(?:\.\d+)?)\](.*)""")
        return hit.getString("syncedLyrics").lines().mapNotNull { re.find(it) }.map { m ->
            (m.groupValues[1].toLong() * 60_000 + (m.groupValues[2].toDouble() * 1000).toLong()) to m.groupValues[3].trim()
        }
    }

    private fun parse(lrc: String): List<Line> {
        val re = Regex("""\[(\d+):(\d+(?:\.\d+)?)\](.*)""")
        return lrc.lines().mapNotNull { re.find(it) }.map { m ->
            Line((m.groupValues[1].toLong() * 60_000 + (m.groupValues[2].toDouble() * 1000).toLong()),
                m.groupValues[3].lowercase().replace(Regex("[^a-z0-9 ]"), "").trim())
        }.filter { it.text.isNotEmpty() }
    }

    /** The block of 2-12 lines that recurs (in order, not overlapping) the most, weighted by its length. */
    private fun find(lines: List<Line>): List<Chorus> {
        val n = lines.size
        val txt = lines.map { it.text }
        fun end(p: Int, k: Int) = if (p + k < n) lines[p + k].ms else lines[p + k - 1].ms + 4000
        var best: Triple<Int, List<Int>, Int>? = null           // score, occurrences, length
        for (i in 0 until n - 1) for (k in 2..12) {
            if (i + k > n) break
            val pat = txt.subList(i, i + k)
            val occ = ArrayList<Int>(); var last = -99
            for (p in 0..n - k) if (p >= last + k && txt.subList(p, p + k) == pat) { occ.add(p); last = p }
            if (occ.size < 2) continue
            val dur = end(i, k) - lines[i].ms
            if (dur !in 8_000..45_000) continue
            val score = occ.size * k
            val b = best
            if (b == null || score > b.first || (score == b.first && k > b.third)) best = Triple(score, occ, k)
        }
        val b = best ?: return emptyList()
        return b.second.map { p -> Chorus(lines[p].ms, end(p, b.third)) }
    }

    private fun encode(list: List<Chorus>) = JSONArray().also { a -> list.forEach { a.put(JSONObject().put("s", it.startMs).put("e", it.endMs)) } }.toString()

    private fun decode(s: String): List<Chorus> = try {
        val a = JSONArray(s); (0 until a.length()).map { a.getJSONObject(it) }.map { Chorus(it.getLong("s"), it.getLong("e")) }
    } catch (_: Exception) { emptyList() }
}

package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The AI DJ's song analysis, done off the TV by the "brain" service (brain/ in this repo, running as a free Hugging
 * Face Space): tempo measured from the audio, key, energy, genre and choruses for each song, so the TV's processor
 * only mixes. Its answers are written into the same stores the TV's own analysis uses (prefs dj_music, dj_energy,
 * dj_key, dj_lyrics), so everything else just finds them; whatever the brain can't answer (offline, asleep) the TV
 * still works out itself. Set up with MusicCmdReceiver --es brainUrl https://<space>.hf.space --es brainKey <key>.
 * The service is a Gradio app (free Spaces only host Gradio apps), called through Gradio's HTTP API: POST
 * /gradio_api/call/<function> starts a call, GET /gradio_api/call/<function>/<id> streams its result.
 */
internal object DjBrain {
    private const val TAG = "TvDj"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_brain", Context.MODE_PRIVATE)

    fun set(ctx: Context, url: String?, key: String?) {
        val e = prefs(ctx).edit()
        url?.let { e.putString("url", it.trim().trimEnd('/')) }
        key?.let { e.putString("key", it.trim()) }
        e.apply()
    }

    fun configured(ctx: Context) = !prefs(ctx).getString("url", null).isNullOrBlank() && !prefs(ctx).getString("key", null).isNullOrBlank()

    /**
     * Where songs are analysed: "brain" (the service, the default once it's set up: the TV then only mixes) or "tv"
     * (the TV works everything out itself). Chosen in Menu > AI DJ > Analysis and on the phone remote.
     */
    fun useBrain(ctx: Context) = configured(ctx) && prefs(ctx).getString("mode", "brain") == "brain"
    fun setMode(ctx: Context, brain: Boolean) = prefs(ctx).edit().putString("mode", if (brain) "brain" else "tv").apply()
    fun modeLabel(ctx: Context) = if (!configured(ctx)) "On the TV (no service set up)" else if (useBrain(ctx)) "Hugging Face (the TV only mixes)" else "On the TV"

    /** When the service last failed to answer (0: it hasn't), for the "switch to the TV?" suggestion. */
    @Volatile var unreachableAt = 0L

    /** Wake the service (a free Space sleeps after two idle days; the first call takes up to a minute). */
    fun wake(ctx: Context) {
        val url = prefs(ctx).getString("url", null) ?: return
        Thread {
            try { Log.i(TAG, "brain: ${call(url, "health", JSONArray())?.take(80)}") } catch (e: Exception) { Log.w(TAG, "brain wake: $e") }
        }.start()
    }

    /** One Gradio API call: the function's (single, text) result, or null. Worker thread. */
    private fun call(url: String, fn: String, data: JSONArray): String? {
        val c = URL("$url/gradio_api/call/$fn").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 90000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("data", data).toString().toByteArray()) }
        if (c.responseCode != 200) { Log.w(TAG, "brain $fn: HTTP ${c.responseCode}"); return null }
        val id = JSONObject(c.inputStream.bufferedReader().readText()).getString("event_id")
        val r = URL("$url/gradio_api/call/$fn/$id").openConnection() as HttpURLConnection
        r.connectTimeout = 15000; r.readTimeout = 240000
        var event = ""
        r.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.startsWith("event:")) event = line.substringAfter(":").trim()
                else if (line.startsWith("data:") && event == "complete") return JSONArray(line.substringAfter(":").trim()).getString(0)
                else if (line.startsWith("data:") && event == "error") { Log.w(TAG, "brain $fn error: ${line.take(200)}"); return null }
            }
        }
        return null
    }

    private fun analyzed(ctx: Context, uri: String) =
        ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE).getString(uri, null)?.contains("\"brain\"") == true

    /**
     * Have the brain analyse these songs (those it hasn't yet), 10 at a time, and store the answers. Worker thread.
     * Returns false when the brain couldn't be reached, so the caller can fall back to the TV's own analysis.
     */
    fun prefill(ctx: Context, tracks: List<DjSet.Track>, durations: Map<String, Long> = emptyMap()): Boolean {
        val url = prefs(ctx).getString("url", null) ?: return false
        val key = prefs(ctx).getString("key", null) ?: return false
        val todo = tracks.filter { it.uri.startsWith("spotify:track:") && !analyzed(ctx, it.uri) }.distinctBy { it.uri }
        for (chunk in todo.chunked(10)) {
            try {
                val body = JSONArray(chunk.map {
                    JSONObject().put("uri", it.uri).put("title", it.title).put("artist", it.artist).put("duration_ms", durations[it.uri] ?: 0)
                })
                val text = call(url, "analyze", JSONArray().put(key).put(body.toString())) ?: run { unreachableAt = System.currentTimeMillis(); return false }
                val res = JSONObject(text)
                if (res.has("error")) { Log.w(TAG, "brain: ${res.getString("error")}"); return false }
                store(ctx, res)
                Log.i(TAG, "brain: analysed ${res.length()} songs")
            } catch (e: Exception) {
                Log.w(TAG, "brain: $e"); unreachableAt = System.currentTimeMillis(); return false
            }
        }
        tracks.distinctBy { it.uri }.forEach { checkBpm(ctx, it) }     // once per song (kept as "dz")
        return true
    }

    /**
     * Deezer's BPM as a reference for the measured one: when they agree (same groove, half / double time aside) the
     * measured one stays (it's the more precise); when the measurement is off by a typical tracking slip (3:2 or 4:3,
     * e.g. reading the skank as the beat) it's corrected to match Deezer; when they have nothing in common (Deezer's
     * figure is sometimes plain wrong) the measured one stays and both are logged. Kept as "dz" in dj_music.
     */
    private fun checkBpm(ctx: Context, t: DjSet.Track) {
        val p = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)
        val o = p.getString(t.uri, null)?.let { JSONObject(it) } ?: return
        if (o.has("dz")) return
        val measured = o.optDouble("bpm", 0.0)
        val dz = try {
            val a = t.artist.split(", ", " & ", " feat").first()
            val q = java.net.URLEncoder.encode("$a ${t.title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
            val hits = JSONObject(URL("https://api.deezer.com/search?q=$q&limit=1").readText()).getJSONArray("data")
            if (hits.length() == 0) 0.0
            else JSONObject(URL("https://api.deezer.com/track/${hits.getJSONObject(0).getLong("id")}").readText()).optDouble("bpm", 0.0)
        } catch (e: Exception) { Log.w(TAG, "deezer bpm ${t.title}: $e"); return }
        o.put("dz", dz)
        if (dz > 0 && measured > 0) {
            val ref = DjMusic.fold(dz)
            fun off(b: Double) = Math.abs(DjMusic.fold(b) / ref - 1)
            if (off(measured) > 0.04) {
                val fix = listOf(1.5, 2.0 / 3, 4.0 / 3, 0.75).map { measured * it }.filter { off(it) <= 0.03 }.minByOrNull { off(it) }
                if (fix != null) {
                    o.put("bpm", DjMusic.fold(fix))
                    Log.i(TAG, "bpm check ${t.title}: measured ${"%.1f".format(measured)}, Deezer ${"%.1f".format(dz)} -> ${"%.1f".format(DjMusic.fold(fix))}")
                } else Log.i(TAG, "bpm check ${t.title}: measured ${"%.1f".format(measured)}, Deezer ${"%.1f".format(dz)}: no match, measured kept")
            } else Log.i(TAG, "bpm check ${t.title}: measured ${"%.1f".format(measured)} agrees with Deezer ${"%.1f".format(dz)}")
        }
        p.edit().putString(t.uri, o.toString()).apply()
    }

    private fun store(ctx: Context, res: JSONObject) {
        val music = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE).edit()
        val energy = ctx.getSharedPreferences("dj_energy", Context.MODE_PRIVATE).edit()
        val keys = ctx.getSharedPreferences("dj_key", Context.MODE_PRIVATE).edit()
        val lyrics = ctx.getSharedPreferences("dj_lyrics", Context.MODE_PRIVATE).edit()
        for (uri in res.keys()) {
            val o = res.getJSONObject(uri)
            if (o.has("error") && o.optDouble("bpm", 0.0) <= 0) continue        // try again another time
            music.putString(uri, JSONObject().put("bpm", o.optDouble("bpm", 0.0)).put("gain", 0.0).put("rank", o.optLong("rank"))
                .put("artist", o.optLong("artist")).put("genre", o.optLong("genre")).put("brain", true).toString())
            val e = o.optDouble("energy", -1.0).takeIf { !it.isNaN() } ?: -1.0
            energy.putFloat(uri, e.toFloat())
            keys.putString(uri, o.optString("key").takeIf { it.isNotEmpty() && it != "null" } ?: "")
            val ch = o.optJSONArray("choruses") ?: JSONArray()
            lyrics.putString(uri, JSONArray((0 until ch.length()).map { i ->
                val p = ch.getJSONArray(i); JSONObject().put("s", p.getLong(0)).put("e", p.getLong(1))
            }).toString())
        }
        music.apply(); energy.apply(); keys.apply(); lyrics.apply()
    }
}

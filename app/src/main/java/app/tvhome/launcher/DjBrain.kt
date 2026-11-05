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

    /** One spoken line (MP3) from the service's free voice (Kokoro: e.g. "am_michael", "bm_george"); null if it can't. Worker thread. */
    fun speak(ctx: Context, text: String, voice: String): ByteArray? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        return try {
            val o = JSONObject(call(url, "speak", JSONArray().put(key).put(text).put(voice)) ?: return null)
            o.optString("mp3").takeIf { it.isNotEmpty() }?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
                ?: run { Log.w(TAG, "brain speak: ${o.optString("error")}"); null }
        } catch (e: Exception) {
            Log.w(TAG, "brain speak: $e"); null
        }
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

    /** The Space's song pool (brain/songpool.py): each genre's name there. */
    private val POOL_STYLES = mapOf(-1L to "amapiano", -2L to "genge", -3L to "bongo", -4L to "dancehall", -5L to "roots",
        -6L to "soft", -7L to "soca", -8L to "rumba_old", -9L to "rumba_new", 2L to "afro", 116L to "rap", 165L to "rnb", 132L to "pop", 169L to "soul", 113L to "dance")

    fun inPool(id: Long) = id in POOL_STYLES

    /** Songs of a genre from the pool, between two tempos (0: any). Worker thread. */
    fun poolSongs(ctx: Context, id: Long, lo: Double, hi: Double, limit: Int): List<JSONObject> {
        val url = prefs(ctx).getString("url", null) ?: return emptyList()
        val key = prefs(ctx).getString("key", null) ?: return emptyList()
        val style = POOL_STYLES[id] ?: return emptyList()
        val query = JSONObject().put("style", style).put("lo", lo).put("hi", hi).put("limit", limit)
        return try {
            val a = JSONArray(call(url, "pool", JSONArray().put(key).put(query.toString())) ?: return emptyList())
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        } catch (e: Exception) {
            Log.w(TAG, "pool: $e"); emptyList()
        }
    }

    /** The AI DJ's choice among candidates (brain/aidj.py): {"pick", "why"} or {"error"}; null when it couldn't be asked. */
    fun choose(ctx: Context, payload: JSONObject): JSONObject? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        return try { JSONObject(call(url, "choose", JSONArray().put(key).put(payload.toString())) ?: return null) } catch (e: Exception) { Log.w(TAG, "ai: $e"); null }
    }

    /**
     * A note from you for the AI DJ: kept on the Space for every pick, or, when it asks for another genre (one of
     * `genres`, the menu's names), answered with {"genre": name}. Null when it couldn't be sent. Worker thread.
     */
    fun note(ctx: Context, text: String, context: String, genres: List<String>): JSONObject? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        val body = JSONObject().put("text", text).put("context", context).put("genres", JSONArray(genres))
        return try { JSONObject(call(url, "note", JSONArray().put(key).put(body.toString())) ?: return null) } catch (e: Exception) { null }
    }

    /** The Space's riddim catalogue (brain/riddims.py): {"style", "lo", "hi", "limit"} or {"title", "artist"}. Null: it couldn't be asked. */
    fun catalogue(ctx: Context, query: JSONObject): JSONArray? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        return try {
            JSONArray(call(url, "riddims", JSONArray().put(key).put(query.toString())) ?: return null)
        } catch (e: Exception) {
            Log.w(TAG, "catalogue: $e"); null
        }
    }

    /** Beats and downbeats of a clip (16-bit mono PCM) by the Space's beat tracker (brain/beats.py). Worker thread. */
    /** One fact the DJ can say about a song (from Wikipedia, in a DJ's words by the Space's AI), "" for none, null on failure. */
    fun fact(ctx: Context, title: String, artist: String): String? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        val body = JSONObject().put("title", title).put("artist", artist)
        return try {
            val o = JSONObject(call(url, "fact", JSONArray().put(key).put(body.toString())) ?: return null)
            if (o.has("error")) { Log.w(TAG, "brain fact: ${o.optString("error")}"); null } else o.optString("line")
        } catch (e: Exception) { Log.w(TAG, "brain fact: $e"); null }
    }

    /** A typed or spoken command understood (brain/command.py): {"action", "args", "reply"}, null on failure. */
    fun command(ctx: Context, c: JSONObject): JSONObject? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        return try {
            val o = JSONObject(call(url, "command", JSONArray().put(key).put(c.toString())) ?: return null)
            if (o.has("error")) { Log.w(TAG, "brain command: ${o.optString("error")}"); null } else o
        } catch (e: Exception) { Log.w(TAG, "brain command: $e"); null }
    }

    /** The morning brief (brain/morning.py): {"script", "weather", "headlines"}, null on failure. Worker thread. */
    fun morning(ctx: Context, city: String, name: String): JSONObject? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        return try {
            val o = JSONObject(call(url, "morning", JSONArray().put(key).put(JSONObject().put("city", city).put("name", name).toString())) ?: return null)
            if (o.has("error")) { Log.w(TAG, "brain morning: ${o.optString("error")}"); null } else o
        } catch (e: Exception) { Log.w(TAG, "brain morning: $e"); null }
    }

    fun beats(ctx: Context, pcm: ByteArray, sr: Int): JSONObject? {
        val url = prefs(ctx).getString("url", null) ?: return null
        val key = prefs(ctx).getString("key", null) ?: return null
        val body = JSONObject().put("sr", sr).put("pcm", android.util.Base64.encodeToString(pcm, android.util.Base64.NO_WRAP))
        return try {
            val o = JSONObject(call(url, "beats", JSONArray().put(key).put(body.toString())) ?: return null)
            if (o.has("error")) { Log.w(TAG, "beat tracker: ${o.optString("error")}"); null } else o
        } catch (e: Exception) { Log.w(TAG, "beat tracker: $e"); null }
    }

    /** A pool song found on Spotify: everything about it is already measured, nothing to analyse or look up. */
    fun storePool(ctx: Context, uri: String, s: JSONObject, id: Long) {
        val song = JSONObject().put("bpm", s.optDouble("bpm", 0.0)).put("key", s.optString("key")).put("energy", s.optDouble("energy", -1.0))
            .put("genre", id).put("artist", 0).put("rank", s.optLong("rank")).put("choruses", JSONArray())
        s.optJSONArray("drums")?.let { song.put("drums", it) }
        store(ctx, JSONObject().put(uri, song))
        val p = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)
        p.getString(uri, null)?.let { JSONObject(it) }?.let { o ->
            p.edit().putString(uri, o.put("dz", 0.0).put("measured", s.optDouble("bpm", 0.0)).put("src", bpmSource(ctx)).put("v", 4).toString()).apply()
        }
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

    /** Which BPM leads: "deezer" (the default) or "measured" (the analysis service's); the other one is the fallback. */
    fun bpmSource(ctx: Context) = prefs(ctx).getString("bpm_source", "deezer")!!
    fun setBpmSource(ctx: Context, s: String) = prefs(ctx).edit().putString("bpm_source", s).apply()

    /**
     * A song's BPM (in the 75-150 range): Deezer's or the measured one, whichever bpmSource says, the other when it
     * has none. Deezer's figure is kept as "dz" in dj_music (looked up once per song), the measured one as "measured".
     */
    fun checkBpmNow(ctx: Context, t: DjSet.Track) {
        val o = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE).getString(t.uri, null)?.let { JSONObject(it) } ?: return
        if (o.has("dz")) checkBpm(ctx, t)                     // nothing to look up: a saved tempo is corrected at once
    }

    private fun checkBpm(ctx: Context, t: DjSet.Track) {
        val p = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE)
        val o = p.getString(t.uri, null)?.let { JSONObject(it) } ?: return
        val src = bpmSource(ctx)
        if (o.optString("src") == src && o.optInt("v") == 4) return
        val measured = if (o.has("measured")) o.optDouble("measured", 0.0) else o.optDouble("bpm", 0.0)
        val dz = if (o.has("dz")) o.optDouble("dz", 0.0) else try {
            val a = t.artist.split(", ", " & ", " feat").first()
            val q = java.net.URLEncoder.encode("$a ${t.title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
            val hits = JSONObject(URL("https://api.deezer.com/search?q=$q&limit=1").readText()).getJSONArray("data")
            if (hits.length() == 0) 0.0
            else JSONObject(URL("https://api.deezer.com/track/${hits.getJSONObject(0).getLong("id")}").readText()).optDouble("bpm", 0.0)
        } catch (e: Exception) { Log.w(TAG, "deezer bpm ${t.title}: $e"); return }
        o.put("dz", dz).put("measured", measured).put("src", src).put("v", 4)
        // reggae measured at 105-150 BPM is the offbeat skank or dancehall's 3-3-2 taken for the beat: 4/3 of the real
        // tempo (a riddim at 84 reads 112)
        val g = DjMusic.info(ctx, t, fetch = false)?.genreId ?: 0L
        val reggae = t.riddim != null || g == DjMusic.REGGAE || DjStyle.of(ctx, t, fetch = false)?.kind != null ||
            (g == 0L && DjMusic.reggaeChosen(ctx))
        val heard = if (reggae && measured in 105.0..150.0) measured * 0.75 else measured
        val bpm = if (src == "measured" && measured > 0 || dz <= 0) heard else DjMusic.fold(dz)
        o.put("bpm", bpm)
        Log.i(TAG, "bpm ${t.title}: ${"%.1f".format(bpm)} (Deezer ${"%.1f".format(dz)}, measured ${"%.1f".format(measured)})")
        p.edit().putString(t.uri, o.toString()).apply()
    }

    private fun store(ctx: Context, res: JSONObject) {
        val music = ctx.getSharedPreferences("dj_music", Context.MODE_PRIVATE).edit()
        val energy = ctx.getSharedPreferences("dj_energy", Context.MODE_PRIVATE).edit()
        val keys = ctx.getSharedPreferences("dj_key", Context.MODE_PRIVATE).edit()
        val lyrics = ctx.getSharedPreferences("dj_lyrics", Context.MODE_PRIVATE).edit()
        val drums = ctx.getSharedPreferences("dj_drums", Context.MODE_PRIVATE).edit()
        for (uri in res.keys()) {
            val o = res.getJSONObject(uri)
            if (o.has("error") && o.optDouble("bpm", 0.0) <= 0) continue        // try again another time
            music.putString(uri, JSONObject().put("bpm", o.optDouble("bpm", 0.0)).put("gain", 0.0).put("rank", o.optLong("rank"))
                .put("artist", o.optLong("artist")).put("genre", o.optLong("genre")).put("brain", true).toString())
            val e = o.optDouble("energy", -1.0).takeIf { !it.isNaN() } ?: -1.0
            energy.putFloat(uri, e.toFloat())
            o.optJSONArray("drums")?.takeIf { it.length() == 48 }?.let { d -> drums.putString(uri, (0 until 48).joinToString(",") { "${d.optDouble(it)}" }) }
            keys.putString(uri, o.optString("key").takeIf { it.isNotEmpty() && it != "null" } ?: "")
            val ch = o.optJSONArray("choruses") ?: JSONArray()
            lyrics.putString(uri, JSONArray((0 until ch.length()).map { i ->
                val p = ch.getJSONArray(i); JSONObject().put("s", p.getLong(0)).put("e", p.getLong(1))
            }).toString())
        }
        music.apply(); energy.apply(); keys.apply(); lyrics.apply(); drums.apply()
    }
}

package app.tvhome.launcher

import android.content.Context
import android.media.MediaMetadata
import android.media.audiofx.Visualizer
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder

/**
 * Two-song DJ transition test (first step of the AI DJ). While a Spotify song plays, it listens to the TV's output
 * mix for ~10 s to find the beat, waits for a bar line, fades the bass and then the volume out over two beats on the
 * shared sound stage (SoundPresets.dj*), starts the next song in Spotify at its cue point while silent, and fades it
 * back in. Spotify plays one song at a time, so this is a quick DJ-style cut, not an overlap; the log line
 * "TvDj: result" says how long the silence lasted. Started from adb:
 * am broadcast -n app.tvhome.launcher/.MusicCmdReceiver --es djTest spotify:track:<id> [--ei djCue <ms>]
 * Without djCue the next song starts 16 bars in (from its BPM on Deezer), or at 0 when its BPM isn't known.
 */
internal object DjTest {
    private const val TAG = "TvDj"
    private const val SPOTIFY = "com.spotify.tv.android"
    private var running = false

    fun run(ctx: Context, nextUri: String, cueMs: Int?) {
        val app = ctx.applicationContext
        if (running) return
        running = true
        val t = HandlerThread("dj").apply { start() }
        val h = Handler(t.looper)
        h.post {
            try {
                mix(app, h, nextUri, cueMs)
            } catch (e: Exception) {
                Log.w(TAG, "test failed: $e")
                say(app, "DJ test failed: ${e.message}")
            } finally {
                SoundPresets.djEnd(app)
                running = false
                t.quitSafely()
            }
        }
    }

    private fun say(app: Context, s: String) = Handler(app.mainLooper).post { Toast.makeText(app, s, Toast.LENGTH_LONG).show() }

    private fun mix(app: Context, h: Handler, nextUri: String, cueMs: Int?) {
        val c = MusicSessions.controller(app, SPOTIFY) ?: throw IllegalStateException("Spotify isn't playing")
        val meta = c.metadata
        val titleA = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val artistA = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val bpmA = bpm(artistA, titleA)
        val idB = nextUri.substringAfterLast(":")
        val b = spotifyTrackInfo(idB)
        val bpmB = if (b != null) bpm(b.second, b.first) else null
        Log.i(TAG, "A: $artistA - $titleA bpm=$bpmA | B: ${b?.second} - ${b?.first} bpm=$bpmB")

        // ---- listen: onset times from the kick band of the output mix ----
        val onsets = ArrayList<Pair<Long, Float>>()
        val energies = ArrayList<Pair<Long, Float>>()
        var last = 0f
        // The Visualizer delivers its captures on the looper of the thread that creates it, and this thread sleeps
        // through the timing below, so it gets a thread of its own
        val visThread = HandlerThread("djvis").apply { start() }
        val visReady = java.util.concurrent.ArrayBlockingQueue<Any>(1)
        Handler(visThread.looper).post { visReady.put(try { Visualizer(0) } catch (e: Exception) { e }) }
        val vis = visReady.take() as? Visualizer ?: throw IllegalStateException("no Visualizer on the output mix")
        vis.captureSize = Visualizer.getCaptureSizeRange()[1]
        vis.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
        vis.enabled = true
        // Polled rather than through a capture listener: on this TV the listener never fires for an app (a root probe
        // polling the same Visualizer gets data). ~40 reads a second; repeated captures give zero flux and are skipped.
        val fft = ByteArray(vis.captureSize)
        var polling = true
        val poller = Thread {
            while (polling) {
                if (vis.getFft(fft) == Visualizer.SUCCESS) {
                    val now = SystemClock.uptimeMillis()
                    var e = 0f
                    for (k in 1..3) {
                        val re = fft[2 * k].toFloat(); val im = fft[2 * k + 1].toFloat()
                        e += re * re + im * im
                    }
                    if (e != last) {
                        synchronized(energies) { energies.add(now to e) }
                        val flux = e - last
                        last = e
                        if (flux > 0) synchronized(onsets) { onsets.add(now to flux) }
                    }
                }
                SystemClock.sleep(25)
            }
        }.apply { start() }
        try {
            val rateHz = 40.0
            say(app, "DJ test: finding the beat…")
            SystemClock.sleep(10_000)

            val period: Double
            val phase: Double
            synchronized(onsets) {
                if (onsets.size < 20) throw IllegalStateException("no beat heard (captures: ${energies.size})")
                // keep the strongest third of onsets (kicks)
                val strong = onsets.sortedByDescending { it.second }.take(onsets.size / 3).map { it.first }.sorted()
                period = (bpmA?.takeIf { it in 60.0..200.0 } ?: estimateBpm(strong)).let { 60000.0 / it }
                // circular mean of onset times modulo the beat gives the beat phase despite the ~50 ms capture steps
                var sx = 0.0; var sy = 0.0
                for (t in strong) {
                    val a = 2 * Math.PI * (t % period) / period
                    sx += Math.cos(a); sy += Math.sin(a)
                }
                phase = ((Math.atan2(sy, sx) / (2 * Math.PI)) * period + period) % period
                Log.i(TAG, "captures=${energies.size} (${"%.1f".format(rateHz)}/s) onsets=${onsets.size} beat=${"%.1f".format(60000 / period)} bpm phase=${phase.toInt()} ms")
            }

            // ---- wait for the next bar line (every 4 beats from the first strong beat seen) ----
            val now = SystemClock.uptimeMillis()
            val firstBeat = now - ((now - phase) % period)
            var beat = firstBeat
            val bar = 4 * period
            while (beat < now + 300) beat += period
            val beatsFromFirst = Math.round((beat - firstBeat) / period)
            beat += ((4 - beatsFromFirst % 4) % 4) * period
            val fadeStart = beat.toLong()
            val beatMs = period.toLong()
            if (!SoundPresets.djBegin(app)) throw IllegalStateException("sound stage not available")
            SystemClock.sleep(maxOf(0, fadeStart - SystemClock.uptimeMillis()))

            // ---- fade out: bass away over beat 1, volume away over beat 2 ----
            val tFade = SystemClock.uptimeMillis()
            ramp(beatMs) { f -> SoundPresets.djLevels(0f, -24f * f) }
            ramp(beatMs) { f -> SoundPresets.djLevels(-60f * f * f, -24f) }
            SoundPresets.djLevels(-96f, -24f)
            val tSilent = SystemClock.uptimeMillis()

            // ---- next song, started silent, then moved to its cue ----
            val cue = cueMs ?: bpmB?.takeIf { it in 60.0..200.0 }?.let { (16 * 4 * 60000.0 / it).toInt() } ?: 0
            // This TV's Spotify ignores playFromUri for single songs; opening the song's link starts it (as the launcher's
            // playlist buttons do). It brings Spotify to the front, which a DJ screen would cover later.
            TvSystem.rootShell(app, "am start -a android.intent.action.VIEW -d $nextUri") ?: throw IllegalStateException("shell not available")
            val tPlay = SystemClock.uptimeMillis()
            var tStarted = 0L
            var tSeek = 0L
            var tCued = 0L
            val deadline = tPlay + 8000
            while (SystemClock.uptimeMillis() < deadline) {
                val cc = MusicSessions.controller(app, SPOTIFY)
                val st = cc?.playbackState
                val nowTitle = cc?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                val isB = b == null || nowTitle == b.first
                if (tStarted == 0L && st?.state == PlaybackState.STATE_PLAYING && isB) {
                    tStarted = SystemClock.uptimeMillis()
                    if (cue > 0) { cc.transportControls.seekTo(cue.toLong()); tSeek = tStarted } else { tCued = tStarted; break }
                } else if (tSeek > 0 && st != null && st.position >= cue - 500 && SystemClock.uptimeMillis() - tSeek > 150) {
                    tCued = SystemClock.uptimeMillis(); break
                }
                SystemClock.sleep(20)
            }
            if (tCued == 0L) tCued = SystemClock.uptimeMillis()
            // Spotify's reported position runs ahead of the speakers a little; let the cued audio reach the mix first
            SystemClock.sleep(120)

            // ---- fade in: volume back over one beat, bass back on the next beat ----
            val tIn = SystemClock.uptimeMillis()
            ramp(beatMs) { f -> SoundPresets.djLevels(-60f * (1 - f) * (1 - f), -24f) }
            SoundPresets.djLevels(0f, -24f)
            SystemClock.sleep(beatMs / 2)
            ramp(beatMs / 2) { f -> SoundPresets.djLevels(0f, -24f * (1 - f)) }

            // first loud capture after the fade-in started = when sound was really back
            val tHeard = synchronized(energies) {
                val base = energies.filter { it.first in (tFade - 2000)..tFade }.map { it.second }.average().toFloat()
                energies.firstOrNull { it.first > tIn && it.second > base * 0.3f }?.first
            }
            val silence = tIn - tSilent
            Log.i(
                TAG, "result: fade=${tSilent - tFade} ms, play->started=${if (tStarted > 0) tStarted - tPlay else -1} ms, " +
                    "seek->cued=${if (tSeek > 0) tCued - tSeek else 0} ms, silence=$silence ms, heard=${tHeard?.minus(tIn) ?: -1} ms after fade-in, cue=$cue ms"
            )
            say(app, "DJ test: silent for ${silence} ms between songs (cue ${cue / 1000} s)")
        } finally {
            polling = false
            poller.join(500)
            vis.release()
            visThread.quitSafely()
        }
    }

    /** Calls step(0..1) every ~15 ms for ms milliseconds. */
    private fun ramp(ms: Long, step: (Float) -> Unit) {
        val start = SystemClock.uptimeMillis()
        while (true) {
            val f = ((SystemClock.uptimeMillis() - start).toFloat() / ms).coerceIn(0f, 1f)
            step(f)
            if (f >= 1f) break
            SystemClock.sleep(15)
        }
    }

    /** Tempo from inter-onset intervals when Deezer doesn't know the song: the 70-180 BPM lag most onsets agree on. */
    private fun estimateBpm(times: List<Long>): Double {
        var best = 120.0
        var bestScore = -1.0
        var bpm = 70.0
        while (bpm <= 180.0) {
            val p = 60000.0 / bpm
            var sx = 0.0; var sy = 0.0
            for (t in times) {
                val a = 2 * Math.PI * (t % p) / p
                sx += Math.cos(a); sy += Math.sin(a)
            }
            val score = Math.hypot(sx, sy)
            if (score > bestScore) { bestScore = score; best = bpm }
            bpm += 0.5
        }
        return best
    }

    /** BPM from Deezer's public catalogue (Spotify no longer gives it to new apps); null when unknown. */
    fun bpm(artist: String?, title: String?): Double? = try {
        if (artist == null || title == null) null else {
            // first artist only ("Shaggy, Brian Thompson", "Bob Marley & The Wailers"), title without " - Remaster" etc.
            val a = artist.split(", ", " & ", " feat").first()
            // a plain search: Deezer's strict artist:"" track:"" form misses many songs
            val q = URLEncoder.encode("$a ${title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
            val hit = JSONObject(URL("https://api.deezer.com/search?q=$q&limit=1").readText()).getJSONArray("data")
            if (hit.length() == 0) null
            else JSONObject(URL("https://api.deezer.com/track/${hit.getJSONObject(0).getLong("id")}").readText())
                .optDouble("bpm", 0.0).takeIf { it > 0 }
        }
    } catch (e: Exception) {
        Log.w(TAG, "bpm lookup: $e"); null
    }

    /** Title and artist of a Spotify track from its public oEmbed / embed page; null if not found. */
    private fun spotifyTrackInfo(id: String): Pair<String, String>? = try {
        val html = URL("https://open.spotify.com/embed/track/$id").readText()
        val title = Regex("\"name\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(html)?.groupValues?.get(1)
        val artist = Regex("\"artists\":\\[\\{[^}]*?\"name\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(html)?.groupValues?.get(1)
        // the values are JSON strings (& for &)
        fun unescape(v: String) = org.json.JSONArray("[\"$v\"]").getString(0)
        if (title != null && artist != null) unescape(title) to unescape(artist) else null
    } catch (e: Exception) {
        Log.w(TAG, "track info: $e"); null
    }
}

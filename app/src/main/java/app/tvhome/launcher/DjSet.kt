package app.tvhome.launcher

import android.content.Context
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import dadb.AdbShellPacket
import dadb.AdbShellStream
import dadb.Dadb
import kotlin.math.abs
import kotlin.math.ln

/**
 * AI DJ (Menu > AI DJ): plays a set from your Spotify playlists and mixes song into song like a DJ. The songs are
 * put in an order where the tempo flows (BPMs from Deezer, see DjTest.bpm), never sped up or slowed down for long.
 * Near the end of each song DjEngine loops its last bar on the beat while Spotify loads the next song, then mixes
 * the new song in: a blend with a bass swap when the tempos are close, otherwise an echo-out, and now and then a
 * scratch. Spotify stays the player; DjEngine takes its sound off the speakers for the set and gives it back after.
 */
internal object DjSet {
    private const val TAG = "TvDj"
    private const val SPOTIFY = "com.spotify.tv.android"
    private const val MIX_BEFORE_END_MS = 40_000L

    class Track(val uri: String, val title: String, val artist: String) {
        var bpm: Double? = null      // null: not looked up yet; 0: unknown
    }

    private enum class State { IDLE, LOOP_ASKED, LOADING_NEXT, MIXING }

    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null

    @Volatile var running = false; private set
    @Volatile var status = ""; private set
    private var setName = ""
    private var returnPkg: String? = null
    private val pool = ArrayList<Track>()
    private val played = HashSet<String>()
    var current: Track? = null; private set
    var next: Track? = null; private set
    private var nextStyle = "blend"
    private var state = State.IDLE
    private var stateSince = 0L
    private var songStartedAt = 0L
    private var mixNow = false

    // engine session
    private var dadb: Dadb? = null
    private var stream: AdbShellStream? = null

    fun start(ctx: Context, name: String, tracks: List<Track>, backTo: String?) {
        if (running || tracks.isEmpty()) return
        val a = ctx.applicationContext
        app = a
        running = true
        setName = name
        returnPkg = backTo
        pool.clear(); pool.addAll(tracks.distinctBy { it.uri }.shuffled())
        played.clear()
        current = null; next = null; state = State.IDLE; mixNow = false
        val t = HandlerThread("djset").apply { start() }
        thread = t
        h = Handler(t.looper)
        say("AI DJ: starting $name…")
        h?.post { startSet() }
    }

    fun stop() {
        if (!running) return
        running = false
        h?.post {
            try { stream?.write("stop\n") } catch (_: Throwable) {}
            SystemClock.sleep(300)
            closeEngine()
            thread?.quitSafely()
            thread = null
        }
        status = ""
        say("AI DJ stopped. Spotify plays on as normal.")
    }

    /** Mix into the next song now instead of near the end of this one. */
    fun mixNow() { h?.post { if (state == State.IDLE) { mixNow = true; tick() } } }

    /** Choose a different next song (before the mix has started). */
    fun skipNext() {
        h?.post {
            if (state != State.IDLE) return@post
            next?.let { played.add(it.uri) }
            next = null
            pickNext()
            next?.let { say("Next: ${it.title}") }
        }
    }

    private fun say(s: String) = main.post { app?.let { Toast.makeText(it, s, Toast.LENGTH_SHORT).show() } }

    // ---------------- engine process ----------------

    private fun openEngine(a: Context): Boolean {
        val uid = try { a.packageManager.getApplicationInfo(SPOTIFY, 0).uid } catch (_: Exception) { return false }
        val apk = a.applicationInfo.sourceDir
        return try {
            val d = TvSystem.openDadb(a)
            val s = d.openShell("su 0 sh -c 'CLASSPATH=$apk exec app_process /system/bin app.tvhome.launcher.DjEngine $uid'")
            dadb = d; stream = s
            val ready = java.util.concurrent.ArrayBlockingQueue<String>(1)
            Thread {
                val buf = StringBuilder()
                try {
                    while (true) {
                        when (val p = s.read()) {
                            is AdbShellPacket.StdOut -> {
                                buf.append(String(p.payload))
                                while (true) {
                                    val nl = buf.indexOf("\n"); if (nl < 0) break
                                    val line = buf.substring(0, nl).trim(); buf.delete(0, nl + 1)
                                    Log.i(TAG, "engine: $line")
                                    if (line.startsWith("ready") || line.startsWith("error")) ready.offer(line.substringBefore(" @"))
                                    h?.post { onEvent(line) }
                                }
                            }
                            is AdbShellPacket.StdError -> Log.w(TAG, "engine err: ${String(p.payload).take(300)}")
                            is AdbShellPacket.Exit -> break
                        }
                    }
                } catch (_: Throwable) {
                }
                ready.offer("error engine ended")
                h?.post { if (running) { say("AI DJ stopped (engine ended)"); running = false; status = "" } }
            }.start()
            val first = ready.poll(20, java.util.concurrent.TimeUnit.SECONDS)
            if (first != "ready") { Log.w(TAG, "engine start: $first"); closeEngine(); false } else true
        } catch (e: Exception) {
            Log.w(TAG, "engine: $e"); closeEngine(); false
        }
    }

    private fun closeEngine() {
        try { stream?.close() } catch (_: Throwable) {}
        try { dadb?.close() } catch (_: Throwable) {}
        stream = null; dadb = null
    }

    private fun send(cmd: String) {
        try { stream?.write("$cmd\n") } catch (e: Exception) { Log.w(TAG, "send $cmd: $e") }
    }

    // ---------------- the set ----------------

    private fun startSet() {
        val a = app ?: return
        if (!openEngine(a)) {
            running = false
            say("AI DJ couldn't take over the sound")
            return
        }
        // BPMs for the first few now, the rest in the background
        val first = pool.first()
        lookup(first)
        current = first
        played.add(first.uri)
        playOnSpotify(first)
        send("bpm ${first.bpm ?: 0.0}")
        songStartedAt = SystemClock.uptimeMillis()
        status = "Now: ${first.title}"
        Thread { for (t in pool.toList()) { if (!running) break; lookup(t) } }.start()
        h?.postDelayed(::tick, 1000)
    }

    private fun lookup(t: Track) {
        if (t.bpm != null) return
        val a = app ?: return
        val p = a.getSharedPreferences("dj_bpm", Context.MODE_PRIVATE)
        if (p.contains(t.uri)) { t.bpm = p.getFloat(t.uri, 0f).toDouble(); return }
        val b = DjTest.bpm(t.artist, t.title) ?: 0.0
        t.bpm = b
        p.edit().putFloat(t.uri, b.toFloat()).apply()
    }

    private fun playOnSpotify(t: Track) {
        val a = app ?: return
        if (returnPkg != null && returnPkg != SPOTIFY) SpotifyPlay.play(a, t.uri, returnPkg)
        else TvSystem.rootShell(a, "am start -a android.intent.action.VIEW -d ${t.uri}")
    }

    /** Distance between tempos, counting half and double time as the same groove. */
    private fun tempoGap(a: Double, b: Double): Double =
        listOf(0.5, 1.0, 2.0).minOf { abs(ln(b * it / a)) }

    private fun pickNext() {
        val cur = current
        var left = pool.filter { it.uri !in played && it.uri != cur?.uri }
        if (left.isEmpty()) { played.clear(); cur?.let { played.add(it.uri) }; left = pool.filter { it.uri != cur?.uri } }
        if (left.isEmpty()) { next = null; return }
        val curBpm = cur?.bpm ?: 0.0
        val known = left.filter { (it.bpm ?: 0.0) > 0 }
        val pick = if (curBpm > 0 && known.isNotEmpty()) {
            // closest tempos first; a little randomness among the best three; not the same artist twice running
            val ranked = known.sortedBy { tempoGap(curBpm, it.bpm!!) + if (it.artist == cur?.artist) 0.05 else 0.0 }
            ranked.take(3).random()
        } else left.random()
        next = pick
        val gap = if (curBpm > 0 && (pick.bpm ?: 0.0) > 0) tempoGap(curBpm, pick.bpm!!) else 1.0
        val r = Math.random()
        nextStyle = if (gap < 0.06) when { r < 0.7 -> "blend"; r < 0.85 -> "scratch"; else -> "echo" }
        else if (r < 0.4) "scratch" else "echo"
    }

    private fun spotifyNow(): Triple<String?, Long, Long>? {
        val a = app ?: return null
        val c = MusicSessions.controller(a, SPOTIFY) ?: return null
        val st = c.playbackState ?: return null
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        var pos = st.position
        if (st.state == PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        return Triple(if (st.state == PlaybackState.STATE_PLAYING) title else null, pos, dur)
    }

    private fun same(a: String?, b: String?) = a != null && b != null &&
        (a.equals(b, true) || a.startsWith(b, true) || b.startsWith(a, true))

    private fun tick() {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        val sp = spotifyNow()
        when (state) {
            State.IDLE -> {
                if (next == null) pickNext()
                val cur = current
                // Spotify moved on by itself (song ended before the mix): follow it
                if (sp?.first != null && cur != null && !same(sp.first, cur.title) && now - songStartedAt > 15_000) {
                    current = pool.firstOrNull { same(it.title, sp.first) } ?: Track("", sp.first!!, "").also { it.bpm = 0.0 }
                    songStartedAt = now
                    send("bpm ${current?.bpm ?: 0.0}")
                }
                val remaining = if (sp != null && sp.third > 0) sp.third - sp.second else Long.MAX_VALUE
                if (next != null && sp?.first != null && now - songStartedAt > 25_000 && (mixNow || remaining < MIX_BEFORE_END_MS)) {
                    mixNow = false
                    send("bpm ${current?.bpm ?: 0.0}")
                    send("loop")
                    setState(State.LOOP_ASKED)
                }
                status = "Now: ${current?.title} · ${bpmText(current)}  →  Next: ${next?.title} · ${bpmText(next)}"
            }
            State.LOOP_ASKED -> if (now - stateSince > 15_000) setState(State.IDLE)
            State.LOADING_NEXT -> {
                val n = next
                if (n != null && sp?.first != null && same(sp.first, n.title)) {
                    send("arrived ${n.bpm ?: 0.0} $nextStyle")
                    setState(State.MIXING)
                } else if (now - stateSince > 20_000) setState(State.IDLE)
            }
            State.MIXING -> if (now - stateSince > 40_000) setState(State.IDLE)
        }
        h?.postDelayed(::tick, if (state == State.LOADING_NEXT) 150 else 1000)
    }

    private fun bpmText(t: Track?) = t?.bpm?.takeIf { it > 0 }?.let { "${it.toInt()} BPM" } ?: "? BPM"

    private fun setState(s: State) { state = s; stateSince = SystemClock.uptimeMillis() }

    private fun onEvent(line: String) {
        if (!running) return
        val w = line.split(" ")
        when (w[0]) {
            "looping" -> if (state == State.LOOP_ASKED) {
                next?.let { lookup(it); played.add(it.uri); playOnSpotify(it) }
                setState(State.LOADING_NEXT)
                h?.removeCallbacksAndMessages(null)
                h?.post(::tick)
            }
            "mixing" -> next?.let { n ->
                val how = when (w.getOrNull(1)) { "scratch" -> "Scratching"; "echo" -> "Echo out"; else -> "Blending" }
                say("$how into ${n.title}")
            }
            "mixed", "timeout" -> {
                if (w[0] == "mixed" || state == State.MIXING) {
                    next?.let { current = it }
                }
                next = null
                songStartedAt = SystemClock.uptimeMillis()
                send("bpm ${current?.bpm ?: 0.0}")
                setState(State.IDLE)
            }
            "error" -> Log.w(TAG, line)
        }
    }

    /** Tracks of the saved playlists (all of them, or one). */
    fun tracksFrom(ctx: Context, ids: List<String>): List<Track> =
        ids.mapNotNull { Playlists.cached(ctx, it) }.flatMap { pl -> pl.songs.map { Track(it.uri, it.title, it.artist) } }
            .filter { it.uri.startsWith("spotify:track:") }
}

package app.tvhome.launcher

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import dadb.AdbShellPacket
import dadb.AdbShellStream
import dadb.Dadb

/**
 * AI DJ (Menu > AI DJ): plays a set from your Spotify playlists on two decks and fades each song into the next.
 * Deck A is the normal Spotify (main account), deck B the hidden copy (DjDeck, second account); both are driven
 * through Spotify Connect (SpotifyApi). Near the end of a song the next one starts on the free deck, silently; after a
 * few seconds DjEngine beatmatches it to the playing song and fades it in over 16 s (see DjEngine). The next song is
 * chosen by tempo, energy and relevance (DjMusic). When the set stops, a song playing on deck B moves to deck A at the
 * same point, so the music simply carries on.
 */
internal object DjSet {
    private const val TAG = "TvDj"
    private const val SPOTIFY = "com.spotify.tv.android"
    private const val FADE_MS = 16_000L
    private const val PREROLL_MS = 6_000L                    // the next song plays silently this long so its beat can be found
    private const val START_NEXT_BEFORE_END_MS = FADE_MS + PREROLL_MS + 8_000L

    class Track(val uri: String, val title: String, val artist: String) {
        var bpm: Double? = null      // null: not looked up yet; 0: unknown
    }

    /** What the DJ screensaver draws for each deck. */
    class DeckView(
        val title: String?, val artist: String?, val bpm: Double?, val progressMs: Long, val durationMs: Long,
        val playing: Boolean, val gain: Float, val level: Float
    )

    private class Deck(val name: String, val api: String) {
        var device: String? = null
        var track: Track? = null
        var progressMs = 0L
        var durationMs = 0L
        var progressAt = 0L          // uptime when progressMs was read
        var playing = false
        var gain = 0f
        var level = 0f
    }

    private enum class State { IDLE, STARTING_NEXT, MATCHING, FADING }

    private val decks = arrayOf(Deck("a", "main"), Deck("b", "hidden"))
    private var live = 0                                        // index of the deck you hear
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null

    @Volatile var running = false; private set
    @Volatile var status = ""; private set
    private val pool = ArrayList<Track>()
    private val played = HashSet<String>()
    var next: Track? = null; private set
    val current: Track? get() = decks[live].track
    private var state = State.IDLE
    private var stateSince = 0L
    private var mixNow = false
    private var songNo = 0                                      // songs played in this set (for the energy curve)

    private var dadb: Dadb? = null
    private var stream: AdbShellStream? = null

    fun start(ctx: Context, name: String, tracks: List<Track>, @Suppress("UNUSED_PARAMETER") backTo: String?) {
        if (running || tracks.size < 2) return
        app = ctx.applicationContext
        running = true
        pool.clear(); pool.addAll(tracks.distinctBy { it.uri }.shuffled())
        played.clear()
        decks.forEach { it.track = null; it.device = null; it.playing = false }
        decks[0].gain = 1f; decks[1].gain = 0f
        live = 0; next = null; state = State.IDLE; mixNow = false; songNo = 0
        val t = HandlerThread("djset").apply { start() }
        thread = t
        h = Handler(t.looper)
        say("AI DJ: getting both decks ready…")
        status = "Getting the decks ready…"
        h?.post { startSet() }
    }

    fun stop() {
        if (!running) return
        running = false
        status = ""
        h?.post {
            val a = app
            if (a != null) {
                // music carries on: a song on deck B moves to deck A at the same point
                val b = decks[1]; val dA = decks[0]
                if (live == 1 && b.track != null && dA.device != null && b.device != null) {
                    val pos = b.progressMs + (SystemClock.uptimeMillis() - b.progressAt)
                    SpotifyApi.play(a, "main", dA.device!!, b.track!!.uri, pos)
                    SystemClock.sleep(1500)
                }
                b.device?.let { SpotifyApi.pause(a, "hidden", it) }
            }
            send("gain a 1 400")
            SystemClock.sleep(500)
            send("stop")
            SystemClock.sleep(400)
            closeEngine()
            app?.let { DjDeck.sleep(it) }
            thread?.quitSafely()
            thread = null
        }
        say("AI DJ stopped. Spotify plays on as normal.")
    }

    /** Fade into the next song now instead of near the end of this one. */
    fun mixNow() { h?.post { if (state == State.IDLE) { mixNow = true; tick() } } }

    /** Choose a different next song (before it has started). */
    fun skipNext() {
        h?.post {
            if (state != State.IDLE) return@post
            next?.let { played.add(it.uri) }
            next = null
            pickNext()
            next?.let { say("Next: ${it.title}") }
        }
    }

    /** Both decks for the screensaver: deck A, deck B, and the crossfader (0 = A, 1 = B). */
    fun decksForScreen(): Triple<DeckView, DeckView, Float> {
        val now = SystemClock.uptimeMillis()
        fun view(d: Deck) = DeckView(
            d.track?.title, d.track?.artist, d.track?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) },
            if (d.playing) d.progressMs + (now - d.progressAt) else d.progressMs, d.durationMs, d.playing, d.gain, d.level
        )
        val a = decks[0].gain; val b = decks[1].gain
        return Triple(view(decks[0]), view(decks[1]), if (a + b > 0) b / (a + b) else 0f)
    }

    private fun say(s: String) = main.post { app?.let { Toast.makeText(it, s, Toast.LENGTH_SHORT).show() } }

    // ---------------- engine ----------------

    private fun openEngine(a: Context, uidA: Int, uidB: Int): Boolean {
        val apk = a.applicationInfo.sourceDir
        return try {
            val d = TvSystem.openDadb(a)
            val s = d.openShell("su 0 sh -c 'CLASSPATH=$apk exec app_process /system/bin app.tvhome.launcher.DjEngine $uidA $uidB'")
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
                                    val line = buf.substring(0, nl).trim().substringBefore(" @"); buf.delete(0, nl + 1)
                                    if (line.startsWith("lv ")) { levels(line); continue }
                                    Log.i(TAG, "engine: $line")
                                    if (line == "ready" || line.startsWith("error")) ready.offer(line)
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
                if (running) { running = false; status = ""; say("AI DJ stopped (sound engine ended)") }
            }.start()
            val first = ready.poll(20, java.util.concurrent.TimeUnit.SECONDS)
            if (first != "ready") { Log.w(TAG, "engine start: $first"); closeEngine(); false } else true
        } catch (e: Exception) {
            Log.w(TAG, "engine: $e"); closeEngine(); false
        }
    }

    private fun levels(line: String) {
        val w = line.split(" ")
        decks[0].level = w.getOrNull(1)?.toFloatOrNull() ?: 0f
        decks[1].level = w.getOrNull(2)?.toFloatOrNull() ?: 0f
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

    private fun fail(why: String) {
        Log.w(TAG, why)
        say("AI DJ: $why")
        running = false; status = ""
        closeEngine()
        app?.let { DjDeck.sleep(it) }
        thread?.quitSafely(); thread = null
    }

    private fun startSet() {
        val a = app ?: return
        if (!SpotifyApi.approved(a, "main") || !SpotifyApi.approved(a, "hidden")) return fail("both Spotify accounts need approving first")
        val uidA = try { a.packageManager.getApplicationInfo(SPOTIFY, 0).uid } catch (_: Exception) { return fail("Spotify isn't installed") }
        val uidB = DjDeck.spotifyUid(a) ?: return fail("the hidden deck isn't set up")
        // Both Spotifys running in the background, then the engine (so the second one starting doesn't pause the first)
        DjDeck.wakeMain(a)
        if (!DjDeck.wake(a)) return fail("the hidden deck didn't start")
        if (!openEngine(a, uidA, uidB)) return fail("couldn't take over the sound")
        // Each Spotify shows up for Connect a little after it starts
        val until = SystemClock.uptimeMillis() + 90_000
        while (running && SystemClock.uptimeMillis() < until && (decks[0].device == null || decks[1].device == null)) {
            for (d in decks) if (d.device == null) d.device = SpotifyApi.tvDevice(a, d.api)?.id
            if (decks[0].device == null || decks[1].device == null) SystemClock.sleep(4000)
        }
        if (!running) return
        if (decks[0].device == null || decks[1].device == null) return fail("a deck didn't come online")
        val first = pool.first()
        lookup(first)
        played.add(first.uri)
        if (!startOn(decks[0], first)) return fail("Spotify didn't start the first song")
        live = 0
        status = "Now: ${first.title}"
        say("AI DJ: ${first.title}")
        // Deezer data for the whole pool in the background, so picking the next song never waits on the network
        Thread { for (t in pool.toList()) { if (!running) break; lookup(t) } }.start()
        h?.postDelayed(::tick, 2000)
    }

    private fun startOn(d: Deck, t: Track): Boolean {
        val a = app ?: return false
        val ok = SpotifyApi.play(a, d.api, d.device ?: return false, t.uri, 0)
        if (ok) { d.track = t; d.progressMs = 0; d.durationMs = 0; d.progressAt = SystemClock.uptimeMillis(); d.playing = true }
        return ok
    }

    private fun lookup(t: Track) {
        if (t.bpm != null) return
        val a = app ?: return
        DjMusic.info(a, t)?.let { t.bpm = it.bpm }
    }

    private fun pickNext() {
        val a = app ?: return
        val cur = current
        var left = pool.filter { it.uri !in played && it.uri != cur?.uri }
        if (left.isEmpty()) { played.clear(); cur?.let { played.add(it.uri) }; left = pool.filter { it.uri != cur?.uri } }
        next = DjMusic.pick(a, cur, left, songNo + 1)
    }

    /** Refresh a deck's song position from Spotify (it reports progress; we count on between reads). */
    private fun refresh(d: Deck) {
        val a = app ?: return
        val st = SpotifyApi.state(a, d.api) ?: return
        d.playing = st.first
        d.progressMs = st.third.first; d.durationMs = st.third.second; d.progressAt = SystemClock.uptimeMillis()
        // Spotify moved on by itself (the song ended without a mix): follow it
        val uri = st.second
        if (uri != null && uri != d.track?.uri) d.track = pool.firstOrNull { it.uri == uri } ?: Track(uri, "", "").also { it.bpm = 0.0 }
    }

    private fun tick() {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        val cur = decks[live]; val other = decks[1 - live]
        refresh(cur)
        when (state) {
            State.IDLE -> {
                if (next == null) pickNext()
                val remaining = if (cur.durationMs > 0) cur.durationMs - cur.progressMs else Long.MAX_VALUE
                if (next != null && cur.playing && cur.progressMs > 20_000 && (mixNow || remaining < START_NEXT_BEFORE_END_MS)) {
                    mixNow = false
                    val n = next!!
                    lookup(n)
                    played.add(n.uri)
                    if (startOn(other, n)) setState(State.STARTING_NEXT) else next = null
                }
                status = "Now: ${cur.track?.title} · ${bpmText(cur.track)}  →  Next: ${next?.title} · ${bpmText(next)}"
            }
            State.STARTING_NEXT -> {
                refresh(other)
                // a few seconds of the new song (silent) so the engine can find its beat, then beatmatch
                if (other.playing && other.track?.uri == next?.uri && other.progressMs > PREROLL_MS) {
                    send("match ${cur.name} ${other.name} ${cur.track?.bpm ?: 0.0} ${other.track?.bpm ?: 0.0}")
                    setState(State.MATCHING)
                } else if (now - stateSince > 25_000) {
                    Log.w(TAG, "next song didn't start on deck ${other.name}")
                    send("gain ${other.name} 0 0")
                    next = null
                    setState(State.IDLE)
                }
            }
            State.MATCHING -> if (now - stateSince > 6000) startFade("no answer")
            State.FADING -> if (now - stateSince > FADE_MS + 4000) finishFade()
        }
        animateGains()
        h?.postDelayed(::tick, if (state == State.STARTING_NEXT) 500 else 1500)
    }

    private fun startFade(how: String) {
        val cur = decks[live]; val other = decks[1 - live]
        send("fade ${cur.name} ${other.name} $FADE_MS")
        setState(State.FADING)
        Log.i(TAG, "fade ${cur.track?.title} -> ${other.track?.title} ($how)")
        say("Mixing into ${other.track?.title}")
    }

    private fun finishFade() {
        val a = app ?: return
        val old = decks[live]
        live = 1 - live
        next = null
        songNo++
        old.device?.let { SpotifyApi.pause(a, old.api, it) }
        old.playing = false
        setState(State.IDLE)
    }

    /** The screensaver's faders follow the engine's fade (approximately: equal-power over FADE_MS). */
    private fun animateGains() {
        val t = if (state == State.FADING) ((SystemClock.uptimeMillis() - stateSince).toFloat() / FADE_MS).coerceIn(0f, 1f) else 0f
        val x = Math.sin(t * Math.PI / 2).toFloat(); val y = Math.cos(t * Math.PI / 2).toFloat()
        decks[live].gain = if (state == State.FADING) y else 1f
        decks[1 - live].gain = if (state == State.FADING) x else 0f
    }

    private fun bpmText(t: Track?) = t?.bpm?.takeIf { it > 0 }?.let { "${it.toInt()} BPM" } ?: "? BPM"

    private fun setState(s: State) { state = s; stateSince = SystemClock.uptimeMillis() }

    private fun onEvent(line: String) {
        if (!running) return
        if (line.startsWith("faded") && state == State.FADING) finishFade()
        // beatmatched (or not: then it still fades, just without the tempo match)
        if ((line.startsWith("matched") || line.startsWith("nomatch")) && state == State.MATCHING) startFade(line)
        if (line.startsWith("error")) Log.w(TAG, line)
    }

    /** Tracks of the saved playlists (all of them, or one). */
    fun tracksFrom(ctx: Context, ids: List<String>): List<Track> =
        ids.mapNotNull { Playlists.cached(ctx, it) }.flatMap { pl -> pl.songs.map { Track(it.uri, it.title, it.artist) } }
            .filter { it.uri.startsWith("spotify:track:") }
}

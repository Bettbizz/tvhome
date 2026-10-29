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
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * AI DJ (Menu > AI DJ): plays a set on two decks and mixes each song into the next, in a riddim-mixtape style.
 * Deck A is the normal Spotify (main account), deck B the hidden copy (DjDeck, second account); both are driven
 * through Spotify Connect (SpotifyApi). The set starts from your playlists or from one song you choose.
 *
 * Each song gets its own changeover point, anywhere from about a minute in to three quarters through; no song plays
 * to its end. Ten seconds before it, the next song starts silently on the free deck, DjEngine beatmatches it, and the
 * changeover is picked at random each time, the way a selector varies it: long or quick blends with a bass swap (some
 * through a flanger or phaser, with a reverb wash on the way out), cuts on the downbeat, echo-outs and rewinds.
 * When a song is on a riddim, the next 3-5 songs are that riddim's most popular ones (DjRiddim), cut and blended into
 * each other; otherwise the next song is picked by tempo, energy and relevance (DjMusic).
 * When the set stops, a song playing on deck B moves to deck A at the same point, so the music simply carries on.
 */
internal object DjSet {
    private const val TAG = "TvDj"
    private const val SPOTIFY = "com.spotify.tv.android"
    private const val PREROLL_MS = 10_000L                   // the next song plays silently this long so its beat can be found

    class Track(val uri: String, val title: String, val artist: String) {
        var bpm: Double? = null      // null: not looked up yet; 0: unknown
        var riddim: String? = null   // the riddim it is on, once known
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
        var mixAtMs = 0L             // when this song hands over to the next (chosen when it starts)
    }

    private enum class State { IDLE, STARTING_NEXT, MATCHING, MIXING }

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
    private var songNo = 0
    // riddim runs
    private val riddimQueue = ArrayDeque<Track>()
    private val riddimsDone = HashSet<String>()
    @Volatile private var riddimChecked: String? = null        // uri of the song whose riddim has been looked up
    private var mixLen = 0L                                     // ms the engine's transition takes (for the faders)

    private var dadb: Dadb? = null
    private var stream: AdbShellStream? = null

    /** A set from these songs (a playlist, or all of them), starting with a random one. */
    fun start(ctx: Context, name: String, tracks: List<Track>, @Suppress("UNUSED_PARAMETER") backTo: String?) =
        begin(ctx, name, tracks.distinctBy { it.uri }.shuffled(), null)

    /** A set that starts with one song you chose and grows from it (its riddim, its artist, your playlists). */
    fun startFrom(ctx: Context, seed: Track) {
        val a = ctx.applicationContext
        val rest = tracksFrom(a, Playlists.ids(a)).filter { it.uri != seed.uri }.shuffled()
        begin(a, seed.title, listOf(seed) + rest, seed)
    }

    private fun begin(ctx: Context, name: String, tracks: List<Track>, seed: Track?) {
        if (running || tracks.isEmpty()) return
        app = ctx.applicationContext
        running = true
        pool.clear(); pool.addAll(tracks)
        played.clear(); riddimQueue.clear(); riddimsDone.clear(); riddimChecked = null
        decks.forEach { it.track = null; it.device = null; it.playing = false; it.mixAtMs = 0 }
        decks[0].gain = 1f; decks[1].gain = 0f
        live = 0; next = null; state = State.IDLE; mixNow = false; songNo = 0
        val t = HandlerThread("djset").apply { start() }
        thread = t
        h = Handler(t.looper)
        say("AI DJ: getting both decks ready…")
        status = "Getting the decks ready for $name…"
        h?.post { startSet(seed) }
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

    /** Mix into the next song now instead of at its planned point. */
    fun mixNow() { h?.post { if (state == State.IDLE) { mixNow = true; tick() } } }

    /** Choose a different next song (before it has started). */
    fun skipNext() {
        h?.post {
            if (state != State.IDLE) return@post
            next?.let { played.add(it.uri) }
            next = null
            riddimQueue.clear()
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

    private fun startSet(seed: Track?) {
        val a = app ?: return
        if (!SpotifyApi.approved(a, "main") || !SpotifyApi.approved(a, "hidden")) return fail("both Spotify accounts need approving first")
        val uidA = try { a.packageManager.getApplicationInfo(SPOTIFY, 0).uid } catch (_: Exception) { return fail("Spotify isn't installed") }
        val uidB = DjDeck.spotifyUid(a) ?: return fail("the hidden deck isn't set up")
        // Both Spotifys running in the background, then the engine (so the second one starting doesn't pause the first)
        DjDeck.wakeMain(a)
        if (!DjDeck.wake(a)) return fail("the hidden deck didn't start")
        if (!openEngine(a, uidA, uidB)) return fail("couldn't take over the sound")
        val until = SystemClock.uptimeMillis() + 90_000
        while (running && SystemClock.uptimeMillis() < until && (decks[0].device == null || decks[1].device == null)) {
            for (d in decks) if (d.device == null) d.device = SpotifyApi.tvDevice(a, d.api)?.id
            if (decks[0].device == null || decks[1].device == null) SystemClock.sleep(4000)
        }
        if (!running) return
        if (decks[0].device == null || decks[1].device == null) return fail("a deck didn't come online")
        // starting from one song: also songs by the same artist, so the set grows from it
        if (seed != null) {
            val artist = seed.artist.split(", ").first()
            SpotifyApi.searchTracks(a, "artist:\"$artist\"", 20).filter { s -> pool.none { it.uri == s.uri } }
                .forEach { pool.add(Track(it.uri, it.title, it.artist)) }
        }
        // a playlist set starts with a song in the chosen genres (when any were chosen and one is known)
        if (seed == null) pool.firstOrNull { DjMusic.info(a, it, fetch = false)?.let { i -> DjMusic.fits(a, it) && i.genreId > 0 } == true }
            ?.let { pool.remove(it); pool.add(0, it) }
        val first = pool.first()
        lookup(first)
        played.add(first.uri)
        if (!startOn(decks[0], first)) return fail("Spotify didn't start the first song")
        live = 0
        status = "Now: ${first.title}"
        say("AI DJ: ${first.title}")
        checkRiddim(first)
        // Deezer data for the whole pool in the background, so picking the next song never waits on the network
        Thread { for (t in pool.toList()) { if (!running) break; lookup(t) } }.start()
        h?.postDelayed(::tick, 2000)
    }

    private fun startOn(d: Deck, t: Track): Boolean {
        val a = app ?: return false
        val ok = SpotifyApi.play(a, d.api, d.device ?: return false, t.uri, 0)
        if (ok) { d.track = t; d.progressMs = 0; d.durationMs = 0; d.progressAt = SystemClock.uptimeMillis(); d.playing = true; d.mixAtMs = 0 }
        return ok
    }

    private fun lookup(t: Track) {
        if (t.bpm != null) return
        val a = app ?: return
        DjMusic.info(a, t)?.let { t.bpm = it.bpm }
    }

    /** In the background: is the song on a riddim we haven't juggled yet? Then queue that riddim's popular songs. */
    private fun checkRiddim(t: Track) {
        val a = app ?: return
        Thread {
            try {
                val known = t.riddim
                val r = known ?: DjRiddim.riddimOf(a, t)
                if (r != null && known == null && r !in riddimsDone && DjMusic.riddimsAllowed(a)) {
                    t.riddim = r
                    riddimsDone.add(r)
                    val mates = DjRiddim.mates(a, r, setOf(t.title), (3..5).random())
                    h?.post {
                        riddimQueue.clear(); riddimQueue.addAll(mates.filter { it.uri !in played })
                        if (state == State.IDLE) { next = null; decks[live].mixAtMs = 0 }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "riddim: $e")
            }
            riddimChecked = t.uri
        }.start()
    }

    private fun pickNext() {
        val a = app ?: return
        if (riddimQueue.isNotEmpty()) { next = riddimQueue.removeFirst(); return }
        val cur = current
        var left = pool.filter { it.uri !in played && it.uri != cur?.uri }
        if (left.isEmpty()) { played.clear(); cur?.let { played.add(it.uri) }; left = pool.filter { it.uri != cur?.uri } }
        next = DjMusic.pick(a, cur, left, songNo + 1)
    }

    /**
     * Where this song hands over: about a minute in (50-80 s inside a riddim run), or 40-75 % through; always at least
     * 35 s before its end, so no song plays out.
     */
    private fun chooseMixPoint(d: Deck) {
        val dur = d.durationMs
        if (dur <= 0) return
        val inRun = next?.riddim != null && next?.riddim == d.track?.riddim
        val r = Math.random()
        var at = when {
            inRun -> (50_000..80_000).random().toLong()
            r < 0.35 -> (60_000..95_000).random().toLong()
            r < 0.7 -> (dur * (0.4 + Math.random() * 0.2)).toLong()
            else -> (dur * (0.6 + Math.random() * 0.15)).toLong()
        }
        at = at.coerceAtMost(dur - 35_000).coerceAtLeast(PREROLL_MS + 20_000)
        d.mixAtMs = at
        Log.i(TAG, "${d.track?.title}: hands over at ${at / 1000} s of ${dur / 1000} s")
    }

    /** Refresh a deck's song position from Spotify (it reports progress; we count on between reads). */
    private fun refresh(d: Deck) {
        val a = app ?: return
        val st = SpotifyApi.state(a, d.api) ?: return
        d.playing = st.first
        d.progressMs = st.third.first; d.durationMs = st.third.second; d.progressAt = SystemClock.uptimeMillis()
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
                // wait (up to 15 s into the song) for its riddim check, so a riddim run can start right after it
                if (next == null && (riddimChecked == cur.track?.uri || cur.progressMs > 15_000)) pickNext()
                if (cur.mixAtMs == 0L && next != null) chooseMixPoint(cur)
                val progress = cur.progressMs + (now - cur.progressAt)
                val due = cur.mixAtMs > 0 && progress >= cur.mixAtMs - PREROLL_MS
                val late = cur.durationMs > 0 && cur.durationMs - progress < 30_000
                if (next != null && cur.playing && (mixNow || due || late) && progress > 15_000) {
                    mixNow = false
                    val n = next!!
                    lookup(n)
                    played.add(n.uri)
                    if (startOn(other, n)) setState(State.STARTING_NEXT) else next = null
                }
                status = "Now: ${cur.track?.title} · ${bpmText(cur.track)}  →  Next: ${next?.title ?: "choosing…"} · ${bpmText(next)}"
            }
            State.STARTING_NEXT -> {
                refresh(other)
                if (other.playing && other.track?.uri == next?.uri && other.progressMs > PREROLL_MS) {
                    send("match ${cur.name} ${other.name} ${cur.track?.bpm ?: 0.0} ${other.track?.bpm ?: 0.0}")
                    setState(State.MATCHING)
                } else if (now - stateSince > 30_000) {
                    Log.w(TAG, "next song didn't start on deck ${other.name}")
                    next = null
                    setState(State.IDLE)
                }
            }
            State.MATCHING -> if (now - stateSince > 6000) startMix(null)
            State.MIXING -> if (now - stateSince > mixLen + 20_000) finishMix()
        }
        animateGains()
        h?.postDelayed(::tick, if (state == State.STARTING_NEXT) 500 else 1000)
    }

    /**
     * The changeover, varied at random like a selector does: songs on the same riddim are mostly cut or quickly
     * blended; close tempos get long or quick blends (some through a flanger or phaser), echo-outs and rewinds;
     * far tempos (no beatmatch possible) an echo-out, a rewind or a cut.
     * matched: the engine's "matched <bpm from> <bpm to> <rate> <delay>" line, or null when it couldn't match.
     */
    private fun startMix(matched: String?) {
        val cur = decks[live]; val other = decks[1 - live]
        val w = matched?.split(" ")
        val bpm = w?.getOrNull(1)?.toDoubleOrNull() ?: DjMusic.fold(cur.track?.bpm?.takeIf { it > 0 } ?: 90.0)
        val bpmTo = w?.getOrNull(2)?.toDoubleOrNull() ?: bpm
        val rate = w?.getOrNull(3)?.toDoubleOrNull() ?: 1.0
        // the engine only varispeeds when the tempos are within reach; rate 1 with different tempos means no match
        val matchedOk = matched != null && (rate != 1.0 || abs(ln(bpmTo / bpm)) < 0.01)
        val sameRiddim = other.track?.riddim != null && other.track?.riddim == cur.track?.riddim
        val r = Math.random()
        val style = when {
            !matchedOk -> if (r < 0.45) "echo" else if (r < 0.85) "rewind" else "cut"
            sameRiddim -> if (r < 0.45) "cut" else if (r < 0.75) "quick" else if (r < 0.9) "rewind" else "blend"
            else -> if (r < 0.4) "blend" else if (r < 0.6) "quick" else if (r < 0.78) "echo" else if (r < 0.93) "rewind" else "cut"
        }
        // blends last 8-20 s: the bar count (4, 8 or 16) closest to ~14 s at this tempo
        val barSec = 240.0 / bpm
        val bars = listOf(4, 8, 16).minByOrNull { abs(it * barSec - 14) } ?: 8
        val fx = if (style == "blend" || style == "quick") listOf("none", "none", "flanger", "phaser").random() else "none"
        send("mix ${cur.name} ${other.name} $style $bars $fx")
        mixLen = when (style) { "blend" -> (bars * barSec * 1000).toLong(); "quick" -> (4 * barSec * 1000).toLong(); else -> 3000L }
        setState(State.MIXING)
        Log.i(TAG, "mix ${cur.track?.title} -> ${other.track?.title}: $style $bars bars $fx (${matched ?: "no match"})")
        say(when (style) { "cut" -> "Cut to"; "echo" -> "Echo out into"; "rewind" -> "Rewind… into"; else -> "Mixing into" } + " ${other.track?.title}")
    }

    private fun finishMix() {
        val a = app ?: return
        val old = decks[live]
        live = 1 - live
        next = null
        songNo++
        old.device?.let { SpotifyApi.pause(a, old.api, it) }
        old.playing = false
        setState(State.IDLE)
        decks[live].track?.let { checkRiddim(it) }
    }

    /** The screensaver's faders follow the engine's transition (approximately). */
    private fun animateGains() {
        val t = if (state == State.MIXING) ((SystemClock.uptimeMillis() - stateSince).toFloat() / mixLen.coerceAtLeast(1)).coerceIn(0f, 1f) else 0f
        decks[live].gain = if (state == State.MIXING) (1f - ((t - 0.75f) * 4).coerceIn(0f, 1f)) else 1f
        decks[1 - live].gain = if (state == State.MIXING) Math.sin((t * 2).coerceAtMost(1f) * Math.PI / 2).toFloat() else 0f
    }

    private fun bpmText(t: Track?) = t?.bpm?.takeIf { it > 0 }?.let { "${DjMusic.fold(it).roundToInt()} BPM" } ?: "? BPM"

    private fun setState(s: State) { state = s; stateSince = SystemClock.uptimeMillis() }

    private fun onEvent(line: String) {
        if (!running) return
        when {
            line.startsWith("matched") || line.startsWith("nomatch") -> if (state == State.MATCHING) startMix(if (line.startsWith("matched")) line else null)
            line.startsWith("faded") -> if (state == State.MIXING) finishMix()
            line.startsWith("error") -> Log.w(TAG, line)
        }
    }

    /** Tracks of the saved playlists (all of them, or one). */
    fun tracksFrom(ctx: Context, ids: List<String>): List<Track> =
        ids.mapNotNull { Playlists.cached(ctx, it) }.flatMap { pl -> pl.songs.map { Track(it.uri, it.title, it.artist) } }
            .filter { it.uri.startsWith("spotify:track:") }
}

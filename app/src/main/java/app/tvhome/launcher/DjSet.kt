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
 * through Spotify Connect (SpotifyApi). The set starts from one song you choose and grows from it (DjSource): no playlists.
 *
 * Each song gets its own changeover point, anywhere from about a minute in to three quarters through; no song plays
 * to its end. Ten seconds before it, the next song starts silently on the free deck, DjEngine beatmatches it, and the
 * changeover is picked at random each time, the way a selector varies it: long or quick blends with a bass swap (some
 * through a flanger or phaser, with a reverb wash on the way out), cuts on the downbeat and echo-outs.
 * When a song is on a riddim, the next 3-5 songs are that riddim's most popular ones (DjRiddim), cut and blended into
 * each other; otherwise the next song is picked by tempo, energy and relevance (DjMusic).
 * When the set stops, a song playing on deck B moves to deck A at the same point, so the music simply carries on.
 */
internal object DjSet {
    private const val TAG = "TvDj"
    private const val SPOTIFY = "com.spotify.tv.android"
    private const val PREROLL_MS = 8_000L
    private const val SPEED_UP_BPM_PER_S = 0.05             // how gently the playing song speeds up to a faster next one                    // the next song plays silently this long so its beat can be found

    class Track(val uri: String, val title: String, val artist: String) {
        var bpm: Double? = null      // null: not looked up yet; 0: unknown
        var riddim: String? = null   // the riddim it is on, once known
        var measured: Double? = null // tempo the engine measured when beatmatching it
        var matchedIn = false        // came in on a beatmatched blend: its tempo is proven against the song before
    }

    /** What the DJ screensaver draws for each deck. */
    class DeckView(
        val title: String?, val artist: String?, val bpm: Double?, val progressMs: Long, val durationMs: Long,
        val playing: Boolean, val gain: Float, val level: Float,
        val beatBpm: Double = 0.0, val downbeatAt: Long = 0L,     // the real beat as the engine hears it (uptime ms)
        val riddim: String? = null,                                // the riddim the song is on, when known
        val outAtMs: Long = 0L                                     // where in the song the next one starts coming in
    )

    private class Deck(val name: String, val api: String) {
        var device: String? = null
        var track: Track? = null
        var progressMs = 0L
        var durationMs = 0L
        var progressAt = 0L          // uptime when progressMs was read
        var readAt = 0L              // uptime of the last read from Spotify (see refresh)
        var playing = false
        var gain = 0f
        var level = 0f
        var mixAtMs = 0L             // when this song hands over to the next (chosen when it starts)
        var vocalsEndMs = 0L         // when its singing ends (Amapiano hands over after it); 0 not looked up, -1 unknown
        @Volatile var beatBpm = 0.0  // tempo as heard (engine "beat" reports)
        var gridFor: String? = null  // uri of the song whose bar one was asked of the beat tracker
        @Volatile var loopAt = 0L    // uptime of its next loop start (engine "beat" reports; 0 not known)
        var mixSnapped = false       // its handover was moved onto a loop start
        var whisperAt = 0L           // song position for a whisper on its own (0 not planned yet, -1 none)
        var nowAt = 0L               // song position for a mid-song "you're listening to" (0 not planned yet, -1 none)
        var factAt = 0L              // song position for a fact about it (0 not planned yet, -1 none)
        @Volatile var fact: String? = null   // the fact, looked up when planned
        @Volatile var lagMs = 0L     // how far behind Spotify's position the deck is heard (the engine's cushion)
        @Volatile var downbeatAt = 0L
        var chorusEndMs = 0L         // > 0: the handover is a blend over the chorus from mixAtMs to here
        @Volatile var choruses: List<DjLyrics.Chorus>? = null   // null: not looked up yet
        var lookingUp = false
    }

    private enum class State { IDLE, SPEEDING_FIRST, STARTING_NEXT, MATCHING, SPEEDING_UP, MIXING }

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
    private val playedNames = HashSet<String>()                 // titles played (the same song on another album has another uri)
    var next: Track? = null; private set
    val current: Track? get() = decks[live].track
    private var state = State.IDLE
    private var stateSince = 0L
    private var mixNow = false
    private var songNo = 0
    private val playedKeys = ArrayList<String>()                // keys of the songs played, for harmonic mixing
    // riddim runs; a riddim mix (set started from a song on a riddim) plays 5 songs per riddim, riddim after riddim
    private const val RIDDIM_SONGS = 5
    /** Riddims played whole (every song of each, your switch) or a riddim's 4-5 best. */
    fun riddimFull(ctx: Context) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getBoolean("riddim_full", false)
    fun setRiddimFull(ctx: Context, on: Boolean) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).edit().putBoolean("riddim_full", on).apply()
    private fun riddimCount(ctx: Context) = if (riddimFull(ctx)) 60 else RIDDIM_SONGS
    @Volatile private var chosenRiddim: String? = null          // the riddim you picked to start a set with
    private const val REPEAT_MS = 3600_000L                     // a song doesn't repeat within this, in one set
    private val playedLog = ArrayDeque<Triple<Long, String, String>>()
    private val LONG_GENRES = setOf(169L, 165L)                 // Deezer's Soul & funk, R&B: two minutes or more each
    @Volatile private var riddimMix = false
    @Volatile private var nextRiddim: Pair<String, List<Track>>? = null
    @Volatile private var findingRiddim = false
    private val riddimQueue = ArrayDeque<Track>()
    private val riddimsDone = HashSet<String>()
    @Volatile private var riddimChecked: String? = null        // uri of the song whose riddim has been looked up
    private var mixLen = 0L                                     // ms the engine's transition takes (for the faders)
    private var lastStyle = ""
    private var mixStartAt = 0L
    private var dropFor: String? = null                         // the song the drop being prepared is for
    @Volatile private var dropId = 0
    @Volatile private var pendingDrop: List<java.io.File>? = null   // voice pieces ready for the coming mix                                 // uptime when it starts (later than the command for a chorus)

    private var seedUri: String? = null
    // tempo is held: every next song is at it or at most 4 BPM below (brought up to it before it's heard), never
    // above; only a song being heard climbs slowly (SPEED_UP_BPM_PER_S): every
    // TEMPO_STEP_SONGS songs the playing song climbs slowly by TEMPO_STEP_BPM and the set holds there
    private var tempoStepSong = 0                               // the song number of the last step (or tempo jump)
    private var heldBpm = 0.0                                   // the tempo the set holds (0: not known yet)
    /** The tempo the next song is chosen against: the held one, else (first song) the one heard now. */
    private fun tempoRef(): Double {
        if (heldBpm <= 0) heldBpm = decks[live].beatBpm.takeIf { it > 0 }?.let { DjMusic.fold(it) }
            ?: current?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: 0.0
        return heldBpm
    }
    private const val TEMPO_STEP_SONGS = 10
    private const val TEMPO_STEP_BPM = 2.0
    private const val TEMPO_DOWN = 4.0                          // how far below the tempo held the next song may be
    private const val TEMPO_SLIP = 0.7                          // a reading this far above it still counts as at it
    private const val TEMPO_RISE = 1.5                          // now and then the next song may be this far above it...
    private fun tempoRise() = (tempoLimit() - heldBpm).coerceAtLeast(TEMPO_SLIP)
    private const val TEMPO_RISE_SONGS = 5                      // ...at most once in this many songs
    private var tempoRiseSong = 0                               // the song number of the last such rise
    private var tempoRisen = 0.0                                // BPM risen that way since the last step (the step is smaller by it)
    /** The fastest the set may go right now (0: not known yet). */
    private fun tempoLimit() = if (heldBpm > 0) heldBpm + (if (songNo - tempoRiseSong >= TEMPO_RISE_SONGS) TEMPO_RISE else TEMPO_SLIP) else 0.0
    private const val VOICE_OVER_DB = 6.0
    private var dadb: Dadb? = null
    private var stream: AdbShellStream? = null

    @Volatile private var genreLocked = false
    @Volatile private var keptGenres = false                     // the set started from a song keeps the genres you chose

    /** An Amapiano changeover: Amapiano chosen as the genre, or both songs Amapiano. */
    private fun amapiano(a: Track?, b: Track): Boolean {
        val ap = app ?: return false
        return DjSource.AMAPIANO in DjMusic.chosenGenres(ap) ||
            (a != null && DjSource.styleOf(ap, a) == DjSource.AMAPIANO && DjSource.styleOf(ap, b) == DjSource.AMAPIANO)
    }

    /** The deck's tempo as heard (measured, else the song's own), 113 if unknown. */
    private fun tempoOf(d: Deck): Double = d.beatBpm.takeIf { it > 0 }?.let { DjMusic.fold(it) }
        ?: d.track?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) }?.let { if (it < 90) it * 2 else it } ?: 113.0

    /**
     * How long a clean blend lasts in each genre, from the overlaps measured in the DJ mixes: about 10 bars everywhere
     * (R&B 31 s, riddims 28-30 s, Genge and Bongo 27 s, a mixed set 23 s); Amapiano has its own (amapianoBars).
     */
    private fun blendSeconds(t: Track?): Double {
        val a = app ?: return 25.0
        val ids = DjMusic.chosenGenres(a).toMutableSet()
        t?.let { DjMusic.info(a, it, fetch = false)?.genreId }?.let { ids.add(it) }
        return when {
            // rhumba is live, without a click: over 12 bars two songs drift apart audibly; 8 bars (~16 s) stay together
            -8L in ids || -9L in ids -> 15.0
            // Kalenjin: short handovers, as in the two Kalenjin mixes you gave (Latest Bangers 2026, Latest Vibes): the
            // changes that could be measured were drops of 0-4 s and blends of 8-25 s; 4 bars at ~74 BPM (13 s)
            -10L in ids -> 12.0
            t?.riddim != null || DjMusic.reggaeChosen(a) || DjMusic.REGGAE in ids || 165L in ids || 169L in ids -> 30.0
            -2L in ids || -3L in ids -> 27.0
            else -> 25.0
        }
    }

    /**
     * An Amapiano blend: whole 8-bar phrases, as close to 100 s as the tempo allows (48 bars at 113 BPM), but at most a
     * third of a short song: My Darling (2:26) handed over after 40 s to make room for a 100 s blend.
     */
    private fun amapianoBars(d: Deck): Int {
        val barS = 240.0 / tempoOf(d)
        val full = (100.0 / barS / 8).roundToInt() * 8
        val fit = d.durationMs.takeIf { it > 0 }?.let { (it / 1000.0 / 3 / barS / 8).toInt() * 8 } ?: full
        return maxOf(16, minOf(full, fit))
    }

    /** A set in one genre (or style) without picking a song: it starts from one of the genre's top songs. */
    /** A set on the riddim you picked (the catalogue's name): from its first playable song, that riddim then the next. */
    fun startRiddim(ctx: Context, name: String) {
        val a = ctx.applicationContext
        if (running) return
        say("AI DJ: getting $name ready…")
        Thread {
            val first = try { DjRiddim.mates(a, name, emptySet(), 1).firstOrNull() } catch (e: Exception) { Log.w(TAG, "riddim start: $e"); null }
            main.post {
                if (first == null) { say("AI DJ: couldn't find $name's songs on Spotify right now"); return@post }
                first.riddim = null                          // looked up again as the set starts, as the riddim you chose
                chosenRiddim = name
                DjRecent.add(a, first)
                startFrom(a, first)
            }
        }.start()
    }

    fun startGenre(ctx: Context, id: Long) {
        val a = ctx.applicationContext
        if (running) return
        DjMusic.setGenres(a, setOf(id))
        say("AI DJ: finding a ${DjMusic.genresLabel(a)} song to start with…")
        Thread {
            val seed = try {
                DjBrain.poolSongs(a, id, 0.0, 0.0, 6).firstNotNullOfOrNull { fromPool(a, it, id) } ?: DjSource.starters(a, id).shuffled().take(6).firstNotNullOfOrNull { (title, artist) ->
                    SpotifyApi.searchTracks(a, "track:\"$title\" artist:\"$artist\"", 1).firstOrNull()?.let { Track(it.uri, it.title, it.artist) }
                }
            } catch (e: Exception) { Log.w(TAG, "genre start: $e"); null }
            Log.i(TAG, "genre set ${DjMusic.genresLabel(a)}: ${seed?.title ?: "no song found"}")
            main.post {
                if (seed == null) say("AI DJ: couldn't find a ${DjMusic.genresLabel(a)} song on Spotify right now")
                else { genreLocked = true; DjRecent.add(a, seed); startFrom(a, seed) }
            }
        }.start()
    }

    /**
     * A set that starts with one song you chose and grows from it (its riddim, its artist, related artists).
     * keepGenres: the genres you chose stay (the song only starts the set: no switch to its genre, no riddim run from it).
     */
    /**
     * What a song you ask for does to the set's genre (your choice, on the phone: AI DJ): "follow" moves the set to
     * that song's genre (a set started from it, or a request once it plays), "keep" stays in the genre you're listening
     * to (the request still plays).
     */
    fun followRequests(ctx: Context) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getBoolean("follow_requests", false)
    fun setFollowRequests(ctx: Context, on: Boolean) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).edit().putBoolean("follow_requests", on).apply()

    fun startFrom(ctx: Context, seed: Track, keepGenres: Boolean = false) {
        val a = ctx.applicationContext
        keptGenres = (keepGenres || !followRequests(a)) && DjMusic.chosenGenres(a).isNotEmpty()
        if (keptGenres) genreLocked = true
        begin(a, seed.title, listOf(seed), seed)
    }

    private fun begin(ctx: Context, name: String, tracks: List<Track>, seed: Track?) {
        if (running || tracks.isEmpty()) return
        app = ctx.applicationContext
        running = true
        DjDeck.holdMain(ctx)
        pool.clear(); pool.addAll(tracks)
        played.clear(); playedNames.clear(); playedLog.clear(); riddimQueue.clear(); riddimsDone.clear(); riddimChecked = null; playedKeys.clear()
        restorePlayed(ctx.applicationContext)
        riddimMix = false; nextRiddim = null; findingRiddim = false
        seedUri = seed?.uri
        decks.forEach { it.track = null; it.device = null; it.playing = false; it.mixAtMs = 0 }
        decks[0].gain = 1f; decks[1].gain = 0f
        live = 0; next = null; state = State.IDLE; mixNow = false; songNo = 0
        tempoStepSong = 0; heldBpm = 0.0; tempoRiseSong = 0; tempoRisen = 0.0; holdUntil = 0
        cueUri = null; cueUntil = 0
        val t = HandlerThread("djset").apply { start() }
        thread = t
        h = Handler(t.looper)
        say("AI DJ: getting both decks ready…")
        status = "Getting the decks ready for $name…"
        h?.post { startSet(seed) }
    }

    /** The song the last set was playing (kept across installs and reboots), for Restart. */
    fun lastSong(ctx: Context): Track? {
        val p = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE)
        val uri = p.getString("last_uri", null) ?: return null
        return Track(uri, p.getString("last_title", "") ?: "", p.getString("last_artist", "") ?: "")
    }

    private fun remember(t: Track) {
        synchronized(recentList) { recentList.add("${t.title} by ${t.artist}"); if (recentList.size > 30) recentList.removeAt(0) }
        app?.getSharedPreferences("dj_set", Context.MODE_PRIVATE)?.edit()
            ?.putString("last_uri", t.uri)?.putString("last_title", t.title)?.putString("last_artist", t.artist)?.apply()
    }

    /**
     * Restart the whole AI DJ: the engine and the hidden deck are shut down and brought up again, and a fresh set
     * starts from the song that was playing (or, with no set running, e.g. after an update, the last set's song).
     */
    fun restart(ctx: Context) {
        val a = ctx.applicationContext
        val seed = current ?: lastSong(a) ?: return say("AI DJ: no song to restart from yet")
        if (!running) return startFrom(a, seed)
        say("AI DJ: restarting from ${seed.title}…")
        stop(quiet = true) { startFrom(a, seed) }
    }

    /** The off switch: the set stopped if there is one, and every process of the AI DJ's closed, Spotify included. */
    fun killAll(ctx: Context) {
        val a = ctx.applicationContext
        val kill: () -> Unit = { Thread { DjDeck.kill(a); say("AI DJ: everything closed") }.start() }
        if (running) stop(quiet = true, then = kill) else kill()
    }

    fun stop(quiet: Boolean = false, then: (() -> Unit)? = null) {
        DjDeck.releaseMain()
        if (!running) return
        running = false
        app?.let { Housekeeping.run(it) }                       // tidy the TV's storage after each set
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
            then?.invoke()
        }
        if (!quiet) say("AI DJ stopped. Spotify plays on as normal.")
    }

    /** Mix into the next song now instead of at its planned point. */
    fun mixNow() { h?.post { if (state == State.IDLE) { mixNow = true; tick() } } }

    /** Choose a different next song (before it has started). */
    fun skipNext() {
        h?.post {
            if (state != State.IDLE) return@post
            next?.let { played.add(it.uri); playedNames.add(nameKey(it)) }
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
            d.track?.title, d.track?.artist,
            d.track?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: d.track?.measured?.let { DjMusic.fold(it) },
            if (d.playing) d.progressMs + (now - d.progressAt) else d.progressMs, d.durationMs, d.playing, d.gain, d.level,
            // the hands as heard: the engine's downbeat plus its output delay
            d.beatBpm, if (d.downbeatAt > 0) d.downbeatAt + outLatencyMs else 0L,
            d.track?.let { it.riddim ?: DjRiddim.known(it.uri) },
            if (d.mixAtMs > 0) d.mixAtMs else d.durationMs
        )
        val a = decks[0].gain; val b = decks[1].gain
        return Triple(view(decks[0]), view(decks[1]), if (a + b > 0) b / (a + b) else 0f)
    }

    /** The song you hear most of now (the louder deck) and how far into it you are, as heard: for karaoke lyrics. */
    fun heard(): Pair<Track, Long>? {
        if (!running) return null
        val d = if (decks[1 - live].gain > decks[live].gain) decks[1 - live] else decks[live]
        val t = d.track ?: return null
        val now = SystemClock.uptimeMillis()
        val pos = (if (d.playing) d.progressMs + (now - d.progressAt) else d.progressMs) - d.lagMs - outLatencyMs
        return t to pos.coerceAtLeast(0)
    }

    /** The length of a song on a deck (0 when not known). */
    fun durationOf(t: Track): Long = decks.firstOrNull { it.track === t }?.durationMs ?: 0L

    /** Karaoke on or off in the engine: the singer taken out of the music. */
    fun setKaraoke(on: Boolean) = send("karaoke ${if (on) 1 else 0}")

    /** The DJ's latest message (also shown on the phone remote) and when it came. */
    @Volatile var lastMessage = ""; private set
    @Volatile var lastMessageAt = 0L; private set

    fun say(s: String) {
        lastMessage = s; lastMessageAt = System.currentTimeMillis()
        main.post { app?.let { Toast.makeText(it, s, Toast.LENGTH_SHORT).show() } }
    }

    // ---------------- engine ----------------

    private fun openEngine(a: Context, uidA: Int, uidB: Int): Boolean {
        val apk = a.applicationInfo.sourceDir
        return try {
            val d = TvSystem.openDadb(a)
            val s = d.openShell("su 0 sh -c 'CLASSPATH=$apk exec app_process /system/bin app.tvhome.launcher.DjEngine $uidA $uidB'")
            dadb = d; stream = s
            // the engine ends itself if it hears nothing from the DJ for 30 s (so it can't outlive a set): a ping
            // every 10 s from its own timer, whatever the set is busy with, for as long as this engine is ours
            Thread {
                while (stream === s) { send("ping"); Thread.sleep(10_000) }
            }.apply { isDaemon = true }.start()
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
                                    if (line.startsWith("beat ")) { beat(line); continue }
                                    if (line.startsWith("latency ")) { outLatencyMs = line.substringAfter(" ").toLongOrNull() ?: 0; continue }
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
                if (running && stream === s) { running = false; status = ""; say("AI DJ stopped (sound engine ended)") }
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

    private fun beat(line: String) {
        val w = line.split(" ")
        val d = decks.firstOrNull { it.name == w.getOrNull(1) } ?: return
        d.beatBpm = w.getOrNull(2)?.toDoubleOrNull() ?: return
        d.downbeatAt = SystemClock.uptimeMillis() + (w.getOrNull(3)?.toLongOrNull() ?: return)
        w.getOrNull(4)?.toLongOrNull()?.let { d.lagMs = it }
        w.getOrNull(5)?.toLongOrNull()?.let { d.loopAt = if (it >= 0) SystemClock.uptimeMillis() + it else 0L }
    }

    private fun closeEngine() {
        try { stream?.close() } catch (_: Throwable) {}
        try { dadb?.close() } catch (_: Throwable) {}
        stream = null; dadb = null
    }

    // commands go to the engine over a local adb connection: written on one thread of their own, in order (never
    // on the main thread, where Android refuses network writes)
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun send(cmd: String) {
        val st = stream ?: return
        sender.execute { try { st.write("$cmd\n") } catch (e: Exception) { Log.w(TAG, "send $cmd: $e") } }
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
        DjBrain.wake(a)                                      // a sleeping Space wakes while the decks get ready
        val uidA = try { a.packageManager.getApplicationInfo(SPOTIFY, 0).uid } catch (_: Exception) { return fail("Spotify isn't installed") }
        val uidB = DjDeck.spotifyUid(a) ?: return fail("the hidden deck isn't set up")
        // Both Spotifys running in the background, then the engine (so the second one starting doesn't pause the first)
        DjDeck.wakeMain(a)
        if (!DjDeck.wake(a)) return fail("the hidden deck didn't start")
        if (!openEngine(a, uidA, uidB)) return fail("couldn't take over the sound")
        if (!tvSpeakers(a)) send("local 0")
        if (Karaoke.on) send("karaoke 1")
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
        val first = pool.first()
        lookup(first)
        markPlayed(first)
        if (!startOn(decks[0], first)) return fail("Spotify didn't start the first song")
        live = 0
        status = "Now: ${first.title}"
        say("AI DJ: ${first.title}")
        // the song that starts the set sets its genre: your genre choice (and the menu showing it) follow it (a set
        // started in a genre keeps that genre); Amapiano, Genge and Bongo before Deezer's broad genres
        if (genreLocked) genreLocked = false
        else DjMusic.startGenre(a, first)?.let { g ->
            if (DjMusic.chosenGenres(a) != setOf(g)) {
                DjMusic.setGenres(a, setOf(g))
                Log.i(TAG, "genre: ${DjMusic.genresLabel(a)}, from ${first.title}")
            }
        }
        checkRiddim(first)
        // In the background: the brain service analyses the whole pool off the TV (tempo, key, energy, choruses);
        // whatever it can't answer, the TV works out itself: Deezer data, then each song's energy from its preview,
        // songs with a tempo close to what's playing first, so picking never waits on the network
        brainWarned = false
        usedArtists.clear(); usedArtists.add(DjSource.norm(DjSource.lead(first.artist))); growing = false
        grow()
        Thread {
            if (DjBrain.useBrain(a)) {
                if (!DjBrain.prefill(a, listOf(first) + pool.toList())) brainUnreachable()
                DjStyle.fill(a, listOf(first) + pool.toList())
                for (t in pool.toList()) { t.bpm = null; lookup(t) }      // take the service's tempos
                return@Thread                                            // the TV analyses nothing itself
            }
            for (t in pool.toList()) { if (!running) break; lookup(t) }
            val a2 = app ?: return@Thread
            while (running) {
                val curBpm = current?.bpm?.takeIf { it > 0 }
                val todo = pool.filter { !DjEnergy.known(a2, it.uri) }
                    .sortedBy { t -> val b = t.bpm?.takeIf { it > 0 }; if (curBpm != null && b != null) DjMusic.tempoGap(curBpm, b) else 1.0 }
                    .take(6)
                if (todo.isEmpty()) break
                current?.let { if (!DjEnergy.known(a2, it.uri)) DjEnergy.measure(a2, it) }
                todo.forEach { if (running) DjEnergy.measure(a2, it) }
            }
        }.start()
        h?.postDelayed(::tick, 2000)
    }

    /** The match command: the two songs' tempos, the cap, one riddim or not, on a loop start or not, and their keys. */
    private fun matchCmd(cur: Deck, other: Deck): String {
        val a = app
        fun key(d: Deck) = d.track?.let { t -> a?.let { DjEnergy.keyOf(it, t.uri) } } ?: "-"
        return "match ${cur.name} ${other.name} ${cur.track?.bpm ?: 0.0} ${other.track?.bpm ?: 0.0} ${tempoLimit()} ${sameRiddim(cur, other)} ${if (loopMix) 1 else 0} ${key(cur)} ${key(other)}"
    }

    /**
     * The playing song's bar one by Beat This! (CPJKU's beat tracker, on the Space): 30 s of the song as the engine
     * captured it go up (16 kHz mono, ~1 MB), its downbeats come back, and the engine moves its bar one onto theirs
     * when it was a beat or two off. Only a clear answer in 4/4 is passed on.
     */
    private fun askGrid(d: Deck, sec: Int = 24) {
        val a = app ?: return
        if (!DjBrain.useBrain(a)) return
        val uri = d.track?.uri ?: return
        val title = d.track?.title
        Thread {
            try {
                val asked = SystemClock.uptimeMillis()
                val (start, pcm) = clip(d.name, sec) ?: return@Thread
                if (pcm.size < 16000 * 2 * 7) return@Thread
                val r = DjBrain.beats(a, pcm, 16000) ?: return@Thread
                Log.i(TAG, "beat tracker: answered in ${SystemClock.uptimeMillis() - asked} ms (${pcm.size / 32000} s clip)")
                val ref = r.optDouble("ref", -1.0); val conf = r.optDouble("conf", 0.0); val bpb = r.optInt("beats_per_bar")
                Log.i(TAG, "beat tracker: $title: ${r.optInt("downbeats")} downbeats, $bpb beats a bar, ${r.optDouble("bpm")} BPM, agreement ${"%.2f".format(conf)}")
                // its tempo has to agree with the engine's (a double-time reading puts its "bars" two beats long)
                val heard = d.beatBpm.takeIf { it > 0 } ?: d.track?.measured ?: 0.0; val tb = r.optDouble("bpm", 0.0)
                val sameTempo = heard > 0 && tb > 0 && abs(ln(tb / heard)) < 0.06
                // a 4:3 or 3:2 gap with the tracker sure of it: the engine's reading was held to a wrong listed tempo (Nonini's
                // We Kamu, listed 136, read 134.8, really 103), so the tracker's tempo wins. Not 2:1: that was its own
                // double-time reading (176 for an 88 BPM one-drop)
                val ratio = if (heard > 0 && tb > 0) tb / heard else 0.0
                // ...and any other clear gap with it sure (8+ downbeats agreeing): Genge read 89-93 near its listed tempo plays
                // near 103; only 2:1 stays ours (its own double time). Its beats count even when it reads 2 beats a bar (Nasinzia II: 86, ours 114.7 from a
                // listed 117)
                // (never for a song that came in on a beatmatched blend: Bless Ma Room blended at 110 with the drums 11 ms
                // apart, then the tracker called it 146)
                val misread = !sameTempo && d.track?.matchedIn != true && conf >= 0.9 && (bpb == 4 || bpb == 2) && r.optInt("downbeats") >= 8 &&
                    // only a metrical misread (4:3, 3:2), ours held by a wrong listed tempo: it read Weka Weka 102.8, sure of
                    // it, while the blend at our 91.6 held 41 ms all through
                    listOf(0.75, 4.0 / 3, 2.0 / 3, 1.5).any { abs(ln(ratio / it)) < 0.04 }
                if (misread) {
                    Log.i(TAG, "beat tracker: $title is ${"%.1f".format(tb)} BPM, the engine heard ${"%.1f".format(heard)}: the tracker's tempo wins")
                    main.post { if (d.track?.uri == uri) {
                        d.track?.bpm = tb
                        // the set's tempo goes with it: picks were still looking for songs at the misread tempo
                        // (as heard: a song sped up to match plays faster than its own tempo; Sinzia, 85 of its own, played at 87.5)
                        val sped = d.track?.measured?.takeIf { it > 0 && heard > 0 }?.let { (heard / it).coerceIn(1.0, 1.06) } ?: 1.0
                        if (d === decks[live]) { heldBpm = DjMusic.fold(tb * sped); if (next?.bpm?.let { abs(DjMusic.fold(it) - heldBpm) > 6 } == true) next = null }
                        send("tempo ${d.name} ${"%.2f".format(java.util.Locale.US, tb)} ${start + (ref * 48000).toLong()}") } }
                } else if (!sameTempo) Log.i(TAG, "beat tracker: $title read at ${"%.1f".format(tb)} BPM, the engine hears ${"%.1f".format(heard)}: not used")
                // (bar one only from a 4-beats-a-bar reading: a 2-beat one can sit on 2 and 4, Kadhaa Mtaani's moved a bar one its
                // 4-beat reading had just confirmed)
                if (ref >= 0 && conf >= 0.7 && bpb == 4 && sameTempo) main.post { if (d.track?.uri == uri) send("grid ${d.name} ${start + (ref * 48000).toLong()} $bpb") }
            } catch (e: Exception) { Log.w(TAG, "beat tracker: $e") }
        }.start()
    }

    /** A clip of a deck's song from the engine (its capture frame, then 16 kHz mono 16-bit PCM). Worker thread. */
    private fun clip(deck: String, sec: Int): Pair<Long, ByteArray>? = java.net.Socket("127.0.0.1", 8767).use { s ->
        s.soTimeout = 8000
        s.getOutputStream().apply { write("$deck $sec\n".toByteArray()); flush() }
        val ins = java.io.DataInputStream(java.io.BufferedInputStream(s.getInputStream()))
        val head = StringBuilder()
        while (true) { val c = ins.read(); if (c < 0) return null; if (c == '\n'.code) break; head.append(c.toChar()) }
        val p = head.split(" ")
        val start = p.getOrNull(0)?.toLongOrNull() ?: return null; val n = p.getOrNull(1)?.toIntOrNull() ?: return null
        val b = ByteArray(n * 2); ins.readFully(b)
        start to b
    }

    private fun startOn(d: Deck, t: Track, cue: Boolean = false): Boolean {
        if (!cue && cueUntil > 0) { cueUntil = 0; send("cue ${d.name} 0") }
        val a = app ?: return false
        val ok = SpotifyApi.play(a, d.api, d.device ?: return false, t.uri, 0)
        if (ok) {
            if (!cue) remember(t)
            send("hint ${d.name} ${t.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: 0.0}")
            d.beatBpm = 0.0; d.downbeatAt = 0L
            d.track = t; d.progressMs = 0; d.durationMs = 0; d.progressAt = SystemClock.uptimeMillis(); d.playing = true; d.lagMs = 0; d.readAt = 0
            d.mixAtMs = 0; d.chorusEndMs = 0; d.choruses = null; d.lookingUp = false; d.vocalsEndMs = 0
            d.loopAt = 0L; d.mixSnapped = false; d.gridFor = null; d.whisperAt = 0L; d.nowAt = 0L; d.factAt = 0L; d.fact = null
        }
        return ok
    }

    // The next song goes on the free deck as soon as the old one has faded out: it plays silently long enough for its
    // tempo to be measured from the sound, then plays on silently until the mix, when it starts again from the top (a
    // paused Spotify gets closed by the TV or drops off Spotify's device list: that deck couldn't take the mix)
    private const val CUE_MS = 25_000L
    private var cueUri: String? = null
    private var cueUntil = 0L
    private var holdUntil = 0L                                  // nothing at the tempo: no new pick before this
    private const val LAST_RESORT_MS = 45_000L                  // only this close to the song's end may a song off the tempo follow

    /** ms left of the song playing, a lot when its length isn't known yet. */
    private fun msLeft(): Long = decks[live].let { d ->
        if (d.durationMs > 0) d.durationMs - (d.progressMs + SystemClock.uptimeMillis() - d.progressAt) else Long.MAX_VALUE
    }

    private fun cue(d: Deck, t: Track) {
        cueUri = t.uri
        lookup(t)                                            // the engine then measures around its tempo, not from nothing
        if (!startOn(d, t, cue = true)) { cueUri = null; reviveDeck(d); return }
        send("cue ${d.name} 1")
        cueUntil = SystemClock.uptimeMillis() + CUE_MS
        Log.i(TAG, "cue ${t.title} on deck ${d.name}")
        prepareDrop(decks[live].track, t)
    }

    // The TV closes a Spotify left idle: an idle deck is looked at every 20 s and started again, and a song it refused
    // waits for it (it isn't thrown away)
    private var reviveAt = 0L

    private fun reviveDeck(d: Deck) {
        val a = app ?: return
        val now = SystemClock.uptimeMillis()
        if (now - reviveAt < 20_000) return
        reviveAt = now
        Thread {
            if (d.api == "main") { DjDeck.wakeMain(a); main.postDelayed({ if (running) DjDeck.holdMain(a) }, 20_000) } else DjDeck.wake(a)
        }.start()
    }

    private fun endCue(d: Deck) {
        val a = app ?: return
        cueUntil = 0
        send("cue ${d.name} 0")
        d.playing = false; d.progressMs = 0
        val t = d.track ?: return
        val listed = t.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) }
        var heard = d.beatBpm
        // reggae read with no tempo to go by: the offbeat skank taken for the beat
        if (listed == null && heard in 105.0..150.0 && (t.riddim != null || DjMusic.reggaeChosen(a))) heard *= 0.75
        if (heard > 0) {
            t.measured = heard
            if (listed == null || abs(heard - listed) <= 2.5) t.bpm = heard
        }
        Log.i(TAG, "cued ${t.title}: heard ${"%.1f".format(heard)} BPM, listed ${listed?.let { "%.1f".format(it) } ?: "none"}")
        val held = heldBpm
        val fits = heard <= 0 || held <= 0 || listOf(heard, heard * 2, heard / 2).any { it - held in -(TEMPO_DOWN + 0.5)..(tempoRise() + 0.2) }
        if (fits || t.riddim != null || next !== t || state != State.IDLE || msLeft() < LAST_RESORT_MS) return
        Log.i(TAG, "${t.title} can't fit ${"%.1f".format(held)} BPM: choosing another")
        played.add(t.uri)
        next = null; cueUri = null
        decks[live].mixAtMs = 0; decks[live].chorusEndMs = 0
    }

    private fun lookup(t: Track) {
        if ((t.bpm ?: 0.0) > 0) return
        val a = app ?: return
        DjBrain.checkBpmNow(a, t)
        // with the analysis service, only what it has already answered (the TV doesn't fetch or analyse)
        DjMusic.info(a, t, fetch = !DjBrain.useBrain(a))?.let { t.bpm = it.bpm }
    }

    /** The analysis service didn't answer: suggest switching analysis to the TV (once per set). */
    private var brainWarned = false
    private fun brainUnreachable() {
        if (brainWarned) return
        brainWarned = true
        say("Analysis service (Hugging Face) unreachable. Switch to TV analysis in Menu › AI DJ › Analysis")
    }

    /** For the log: what the picker chose, with its tempo and energy. */
    private fun describe(t: Track?): String {
        val a = app ?: return ""
        t ?: return "-"
        return "${t.title} (${t.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it).roundToInt() } ?: "?"} BPM, energy ${DjEnergy.of(a, t.uri)?.let { "%.2f".format(it) } ?: "?"}, key ${DjEnergy.keyOf(a, t.uri) ?: "?"})"
    }

    /** In the background: is the song on a riddim we haven't juggled yet? Then queue that riddim's popular songs. */
    private fun checkRiddim(t: Track) {
        val a = app ?: return
        Thread {
            try {
                val known = t.riddim
                // the song may be released under more than one riddim name: the one with the most songs wins (the
                // name the riddim is best known by), checking up to three
                val mix = t.uri == seedUri
                val want = if (mix) riddimCount(a) - 1 else (3..5).random()
                var r: String? = known
                var mates: List<Track> = emptyList()
                // the song decides as well as the genre setting: a reggae song looks for its riddim whatever is selected
                // and the catalogue over both: Deezer can file a riddim song under Pop
                // ...but only the song a set starts from: mid-set, a reggae song let into an R&B set (no Deezer genre) took
                // the whole set into Congo Man Riddim
                val allowed = (mix && chosenRiddim != null) || DjMusic.riddimsAllowed(a) || (mix && !keptGenres && (DjRiddim.onCatalogue(a, t) || DjMusic.isReggae(a, t)))
                if (known == null && allowed) {
                    // the riddim name with the most songs (counted on Deezer), then its songs on Spotify
                    // the riddim you picked, else the name the song is best known under
                    r = chosenRiddim?.takeIf { mix } ?: DjRiddim.riddimsOf(a, t).filter { it !in riddimsDone }.take(3).maxByOrNull { DjRiddim.songCount(a, it) }
                    if (mix) chosenRiddim = null
                    mates = r?.let { DjRiddim.mates(a, it, setOf(t.title), want) } ?: emptyList()
                    Log.i(TAG, "riddim run for ${t.title}: $r (${mates.size} songs)")
                }
                if (r != null && known == null && r !in riddimsDone && allowed) {
                    t.riddim = r
                    riddimsDone.add(r)
                    // on a riddim: the genre follows, so the set, the menu and the picker all agree
                    if (!DjMusic.reggaeChosen(a)) DjMusic.setGenres(a, setOf(DjRiddim.genreOf(a, r) ?: DjMusic.reggaeGenreOf(a, t)))
                    // a set started from a song on a riddim becomes a riddim mix: that riddim (5 songs), then the next
                    if (mix) { riddimMix = true; say("Riddim mix: $r") }
                    mates.forEach { it.riddim = r }
                    if (DjBrain.useBrain(a) && !DjBrain.prefill(a, listOf(t) + mates)) brainUnreachable()
                    DjRiddim.agreeTempo(a, listOf(t) + mates)
                    // the song already playing was started before this tempo was known: the engine measures around it now
                    decks.forEach { d ->
                        (listOf(t) + mates).firstOrNull { it.uri == d.track?.uri }?.bpm?.takeIf { it > 0 }?.let { send("hint ${d.name} ${DjMusic.fold(it)}") }
                    }
                    h?.post {
                        riddimQueue.clear(); riddimQueue.addAll(mates.filter { !wasPlayed(it) })
                        if (state == State.IDLE) { next = null; decks[live].mixAtMs = 0 }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "riddim: $e")
            }
            riddimChecked = t.uri
        }.start()
    }

    /** A song's title without versions and features ("Khadija - Remix", "Fire (feat. X)" -> "khadija", "fire"). */
    private fun nameKey(t: Track) = t.title.lowercase().replace(Regex("\\(.*?\\)|\\[.*?\\]| - .*$"), "").replace(Regex("[^\\p{L}0-9]"), "")

    private fun wasPlayed(t: Track) = t.uri in played || nameKey(t).let { it.isNotEmpty() && it in playedNames }

    /** Marks a song played: it won't come back for an hour of this set. A new set starts with a clean slate. */
    private fun markPlayed(t: Track) {
        // a guest's request starting: with "follow", the set moves to its genre from here on
        if (Party.started(t.uri) != null) app?.let { a ->
            if (followRequests(a)) Thread {
                DjMusic.startGenre(a, t)?.let { g ->
                    if (DjMusic.chosenGenres(a) != setOf(g)) { DjMusic.setGenres(a, setOf(g)); Log.i(TAG, "genre: ${DjMusic.genresLabel(a)}, following the request ${t.title}") }
                }
            }.start()
        }
        played.add(t.uri); playedNames.add(nameKey(t))
        playedLog.addLast(Triple(SystemClock.uptimeMillis(), t.uri, nameKey(t)))
        app?.let { a ->
            val p = a.getSharedPreferences("dj_set", Context.MODE_PRIVATE)
            val arr = try { org.json.JSONArray(p.getString("played_log", "[]")) } catch (_: Exception) { org.json.JSONArray() }
            arr.put(org.json.JSONArray().put(System.currentTimeMillis()).put(t.uri).put(nameKey(t)))
            val keep = org.json.JSONArray(); for (i in maxOf(0, arr.length() - 150) until arr.length()) keep.put(arr.get(i))
            p.edit().putString("played_log", keep.toString()).apply()
        }
    }

    /** The songs played in the last hour, by this set or one stopped since (a restart doesn't bring them back). */
    private fun restorePlayed(a: Context) {
        val arr = try { org.json.JSONArray(a.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getString("played_log", "[]")) } catch (_: Exception) { return }
        val now = System.currentTimeMillis(); val up = SystemClock.uptimeMillis()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONArray(i) ?: continue
            val ago = now - e.optLong(0)
            if (ago < 0 || ago > REPEAT_MS) continue
            val uri = e.optString(1); val name = e.optString(2)
            played.add(uri); if (name.isNotEmpty()) playedNames.add(name)
            playedLog.addLast(Triple(up - ago, uri, name))
        }
        if (played.isNotEmpty()) Log.i(TAG, "set: ${played.size} songs played in the last hour stay out")
    }

    /** Songs played over an hour ago may play again. */
    private fun forgetPlayed() {
        val before = SystemClock.uptimeMillis() - REPEAT_MS
        while (playedLog.isNotEmpty() && playedLog.first().first < before) {
            val (_, uri, name) = playedLog.removeFirst()
            played.remove(uri); playedNames.remove(name)
        }
    }

    private fun pickNext() {
        val a = app ?: return
        if (SystemClock.uptimeMillis() < holdUntil && !mixNow && msLeft() >= LAST_RESORT_MS) return
        forgetPlayed()
        grow()
        // a guest's request (Party, the QR code on the DJ screen) plays next, whatever its tempo: it comes in on a cut
        // when it's out of reach. It stays in the list until it starts, so a pick undone later finds it again
        Party.top()?.takeIf { it.uri != current?.uri }?.let { t ->
            if (next !== t) Log.i(TAG, "next: ${t.title}, requested by ${Party.requestedBy(t.uri)}")
            next = t; return
        }
        if (growing && pool.count { !wasPlayed(it) } < 5 && decks[live].progressMs < 60_000) return
        // riddim mix: when this riddim's songs are used up, the next riddim (found in the background) takes over
        if (riddimQueue.isEmpty() && riddimMix) {
            nextRiddim?.let { (name, songs) ->
                nextRiddim = null
                riddimsDone.add(name)
                riddimQueue.addAll(songs.filter { !wasPlayed(it) })
                Log.i(TAG, "riddim mix: next riddim $name")
            }
        }
        if (riddimMix && riddimQueue.size <= 2) findNextRiddim()
        // a riddim mix stays on riddim albums: while the next riddim is still being found, the song plays on; only
        // with under 75 s of it left does one of the set's other songs step in
        if (riddimMix && riddimQueue.isEmpty()) {
            val d = decks[live]
            val left = if (d.durationMs > 0) d.durationMs - (d.progressMs + SystemClock.uptimeMillis() - d.progressAt) else Long.MAX_VALUE
            if (left > 75_000) {
                if (!waitingForRiddim) Log.i(TAG, "riddim mix: waiting for the next riddim")
                waitingForRiddim = true
                return
            }
            Log.i(TAG, "riddim mix: no riddim found in time, one song from the set's other songs")
        }
        waitingForRiddim = false
        // songs on the riddim that's playing share its instrumental, so its tempo: they always follow (a gap between
        // their readings is a measuring slip). Songs of the next riddim must be within 2 BPM of the tempo playing
        // (tempo only goes up); one that isn't is skipped
        val now0 = tempoRef().takeIf { it > 0 }
        val hadRiddimSongs = riddimQueue.isNotEmpty()
        while (riddimQueue.isNotEmpty()) {
            val t = riddimQueue.removeFirst()
            if (t.riddim != null && t.riddim == current?.riddim) { next = t; return }
            val b = DjMusic.info(a, t, fetch = false)?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) }
            if (now0 == null || b == null || (b <= tempoLimit() && b >= now0 - TEMPO_DOWN)) { next = t; return }
            Log.i(TAG, "riddim run: skip ${t.title} (${"%.1f".format(b)} BPM vs ${"%.1f".format(now0)})")
        }
        // a riddim mix whose next riddim didn't fit the tempo: look for another riddim while this song plays on
        if (riddimMix && hadRiddimSongs) {
            val d = decks[live]
            val left = if (d.durationMs > 0) d.durationMs - (d.progressMs + SystemClock.uptimeMillis() - d.progressAt) else Long.MAX_VALUE
            if (left > 75_000) { findNextRiddim(); return }
        }
        val cur = current
        var left = pool.filter { !wasPlayed(it) && it.uri != cur?.uri }
        if (left.isEmpty()) {
            Log.i(TAG, "every song has been played: starting the list over")
            played.clear(); playedNames.clear(); cur?.let { played.add(it.uri); playedNames.add(nameKey(it)) }
            left = pool.filter { !wasPlayed(it) }
        }
        // your reggae has all been played: the set goes on with riddims (riddim mix rules) rather than leave reggae
        if (!riddimMix && DjMusic.reggaeChosen(a) && left.none { DjMusic.inGenres(a, it) }) {
            Log.i(TAG, "reggae: none of your songs left, topping up from riddim albums")
            riddimMix = true
            findNextRiddim()
        }
        // the tempo the set holds (not each song's own, so small differences don't add up)
        next = DjMusic.pick(a, cur, left, songNo + 1, playedKeys, tempoRef(), tempoRise())
        next?.let { askAi(it) }
        if (!DjMusic.inReach) {
            grow(force = true)                               // nothing at the tempo: scan Deezer for more
            // no jump: this song plays on while the search goes on; only near its end does the closest song follow
            if (!mixNow && heldBpm > 0 && msLeft() >= LAST_RESORT_MS) {
                next = null
                holdUntil = SystemClock.uptimeMillis() + 15_000
                Log.i(TAG, "nothing at ${"%.1f".format(heldBpm)} BPM yet: ${cur?.title} plays on")
                return
            }
        }
        val gap = cur?.let { c -> next?.let { DjMusic.drumGap(a, c, it) } }
        Log.i(TAG, "next after ${describe(cur)}: ${describe(next)} (arc ${"%.2f".format(DjMusic.energyTarget(songNo + 1))}, drums ${gap?.let { "%.2f".format(it) } ?: "?"})")
    }

    /** In the background: the next riddim for the riddim mix, at an energy and tempo close to what's playing. */
    private var waitingForRiddim = false
    private var riddimSearchAt = 0L

    private fun findNextRiddim() {
        val a = app ?: return
        if (findingRiddim || nextRiddim != null) return
        if (SystemClock.uptimeMillis() - riddimSearchAt < 180_000) return    // a search that found nothing: try again in 3 min
        riddimSearchAt = SystemClock.uptimeMillis()
        findingRiddim = true
        val cur = current
        val reggae = pool.filter { it.riddim != null || (DjMusic.reggaeChosen(a) && DjMusic.inGenres(a, it)) }.shuffled()
        val artists = (listOfNotNull(cur?.takeIf { DjMusic.inGenres(a, it) }) + riddimQueue +
            pool.filter { it.riddim != null && it.riddim == cur?.riddim } + reggae).map { it.artist }.filter { it.isNotBlank() }
        val energy = cur?.let { DjEnergy.of(a, it.uri) }
        val bpm = heldBpm.takeIf { it > 0 } ?: cur?.bpm?.takeIf { it > 0 }
        Thread {
            try {
                val style = cur?.let { DjStyle.of(a, it, fetch = true)?.kind }
                val found = DjRiddim.nextRiddim(a, artists, riddimsDone + listOfNotNull(cur?.riddim), energy, bpm, riddimCount(a), style)
                nextRiddim = found
                Log.i(TAG, "riddim mix: found ${found?.first}")
            } catch (e: Exception) {
                Log.w(TAG, "next riddim: $e")
            }
            findingRiddim = false
        }.start()
    }

    /**
     * Where this song hands over: about a minute in, the pace of the DJ mixes analysed (a change every ~66 s, most
     * between 50 and 90 s); soul and R&B songs (the one exception) play at least two minutes (120-150 s).
     * Over a chorus (from the synced lyrics) when one starts in that window; the next song rises through it and the
     * old one is gone when it ends. Otherwise at a time in it. Always at least 35 s before the end.
     */
    private fun chooseMixPoint(d: Deck) {
        // Spotify's player status failing (502s, or its allowance used up) leaves a song's length unknown, and no handover
        // was ever set: Sinzia played out and stopped. A song's length is then taken as 3:20 (handovers come well before)
        val dur = d.durationMs.takeIf { it > 0 } ?: 200_000L.also { Log.w(TAG, "${d.track?.title}: length not known (Spotify's status failing), taken as 200 s") }
        val progress = d.progressMs + (SystemClock.uptimeMillis() - d.progressAt)
        // Amapiano (as DJs play it: ~2.5-3.5 min a track): the track sings out, then hands over in its outro, the long
        // blend finishing before it ends; the next one comes in from its start, its intro under this outro
        if (next?.let { amapiano(d.track, it) } == true) {
            val blendMs = (amapianoBars(d) * 240_000.0 / tempoOf(d)).toLong()
            val latest = dur - blendMs - 5_000
            // ~2:30 a track even when tracks run 6-8 minutes (your rule; DJ Bill's mix: ~2:40): after the vocals, but by
            // 2:30 at the latest (the next track's intro is instrumental: no voices clash); vocals not known: 2:15-2:30
            var at = if (d.vocalsEndMs > 0) minOf(d.vocalsEndMs, 150_000L) else (135_000..150_000).random().toLong()
            at = at.coerceAtMost(latest).coerceAtLeast(maxOf(PREROLL_MS + 20_000, progress + PREROLL_MS + 5_000))
            d.chorusEndMs = 0; d.mixAtMs = at
            Log.i(TAG, "${d.track?.title}: Amapiano, hands over at ${at / 1000} s of ${dur / 1000} s " +
                "(${if (d.vocalsEndMs > 0) "vocals end ${d.vocalsEndMs / 1000} s" else "vocals not known"})")
            return
        }
        if (Karaoke.on) {
            val at = (dur - 20_000).coerceAtLeast(PREROLL_MS + 20_000)
            d.chorusEndMs = 0; d.mixAtMs = at
            Log.i(TAG, "${d.track?.title}: karaoke, plays to its end, hands over at ${at / 1000} s of ${dur / 1000} s")
            return
        }
        val all = d.choruses ?: emptyList()
        // soul and R&B songs (Deezer's genres) play at least two minutes; everything else (reggae, riddims, Kenyan
        // music...) at the mixtape pace, about a minute
        val a = app
        val t = d.track
        val long = t != null && t.riddim == null && a != null && when (songLength(a)) {
            "long" -> true
            "short" -> false
            else -> DjMusic.info(a, t, fetch = false)?.genreId in LONG_GENRES
        }
        // songs on a riddim: 1:30-2:00 (about 1:55 a song in the riddim mixes), whatever the Song length setting
        val onRiddim = t?.riddim != null || next?.riddim != null
        // anywhere in a wide window, so no two handovers are alike (your rule: as random as possible); the instrumental
        // decides the exact spot (a loop start, see the tick), the vocals don't
        d.chorusEndMs = 0
        // rhumba songs run 5-9 minutes and take time to settle into their groove: they play longer (your rule)
        val rumba = a != null && DjMusic.chosenGenres(a).any { it == -8L || it == -9L }
        // Kalenjin: the DJs gave each song 1:15-2:00 (median 1:34-1:48 in the two mixes)
        val kalenjin = a != null && -10L in DjMusic.chosenGenres(a)
        var at = (if (rumba) 90_000..180_000 else if (kalenjin) 75_000..120_000 else if (onRiddim) 60_000..140_000 else if (long) 100_000..170_000 else 45_000..110_000).random().toLong()
        at = at.coerceAtMost(dur - 35_000).coerceAtLeast(PREROLL_MS + 20_000)
        d.mixAtMs = at
        Log.i(TAG, "${d.track?.title}: hands over at ${at / 1000} s of ${dur / 1000} s")
    }

    /** Refresh a deck's song position from Spotify (it reports progress; we count on between reads). */
    /**
     * A deck's song and position from Spotify, read at most every `everyMs` (Spotify's request allowance is small:
     * reading every second got the app blocked); in between, the position is counted on here.
     */
    private fun refresh(d: Deck, everyMs: Long) {
        val a = app ?: return
        val now = SystemClock.uptimeMillis()
        if (now - d.readAt < everyMs) {
            if (d.playing) { d.progressMs += now - d.progressAt; d.progressAt = now }
            return
        }
        d.readAt = now
        val st = SpotifyApi.state(a, d.api) ?: return
        d.playing = st.playing
        // the position you hear: the engine plays a deck a little behind Spotify (a cushion for speeding up)
        d.progressMs = (st.progressMs - d.lagMs).coerceAtLeast(0); d.durationMs = st.durationMs; d.progressAt = SystemClock.uptimeMillis()
        val uri = st.uri ?: return
        val mine = d.track
        // the song we asked for, possibly under another id (Spotify relinks songs, e.g. to a regional copy)
        if (mine != null && (uri == mine.uri || st.linkedFrom == mine.uri)) {
            if (mine.title.isBlank() && st.title.isNotBlank()) d.track = Track(mine.uri, st.title, st.artist).also { it.bpm = mine.bpm; it.riddim = mine.riddim; it.measured = mine.measured }
            return
        }
        // Spotify moved on by itself: follow it, with the name Spotify gives
        d.track = pool.firstOrNull { it.uri == uri || it.uri == st.linkedFrom } ?: Track(uri, st.title, st.artist)
    }

    private fun tick() {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        val cur = decks[live]; val other = decks[1 - live]
        if (cueUntil > 0 && now >= cueUntil) endCue(other)
        if (other.api == "main") reviveDeck(other)
        // every 10 s; every 2 s in the last stretch before a mix and around the end of a song
        val soon = state != State.IDLE || (cur.mixAtMs > 0 && cur.progressMs > cur.mixAtMs - 45_000) ||
            (cur.durationMs > 0 && cur.durationMs - cur.progressMs < 45_000)
        refresh(cur, if (soon) 2_000 else 10_000)
        when (state) {
            State.IDLE -> {
                // wait (up to 15 s into the song) for its riddim check, so a riddim run can start right after it
                if (next == null && (riddimChecked == cur.track?.uri || cur.progressMs > 15_000)) pickNext()
                // its choruses, looked up once its length is known
                val track = cur.track
                if (cur.choruses == null && !cur.lookingUp && track != null && cur.durationMs > 0) {
                    cur.lookingUp = true
                    val a = app; val dur = cur.durationMs; val deck = cur
                    if (a != null) Thread {
                        val c = DjLyrics.choruses(a, track, dur); if (deck.track === track) deck.choruses = c
                        val v = DjLyrics.vocalsEnd(a, track, dur) ?: -1L; if (deck.track === track) deck.vocalsEndMs = v
                    }.start()
                }
                val progress = cur.progressMs + (now - cur.progressAt)
                val waitVocals = next?.let { n -> amapiano(cur.track, n) } == true && cur.vocalsEndMs == 0L && progress < 40_000
                if (cur.mixAtMs == 0L && next != null && !waitVocals && (cur.choruses != null || progress > 15_000)) chooseMixPoint(cur)
                // the handover onto a loop start of this song (the engine counts its 8-bar loops from its cue 1), the
                // nearest to the random moment chosen, so the next song's first loop meets one of this song's
                if (cur.mixAtMs > 0 && !cur.mixSnapped && cur.loopAt > 0 && cur.beatBpm > 0 && cur.mixAtMs - progress < 60_000) {
                    val loopMs = (8 * 240_000.0 / cur.beatBpm).toLong()
                    var toLoop = cur.loopAt - now
                    while (toLoop < cur.mixAtMs - progress - loopMs / 2) toLoop += loopMs
                    cur.mixAtMs = progress + toLoop; cur.mixSnapped = true
                    Log.i(TAG, "${cur.track?.title}: hands over on a loop start, ${cur.mixAtMs / 1000} s")
                }
                // drops at random through the song, not only at changeovers: the whispered name more often than the rest
                if (cur.whisperAt == 0L) cur.whisperAt = if (Math.random() < 0.45) (25_000L..80_000L).random() else -1L
                if (cur.whisperAt > 0 && progress >= cur.whisperAt) { cur.whisperAt = -1L; whisperNow("at random") }
                if (cur.nowAt == 0L) cur.nowAt = if (Math.random() < 0.2) (35_000L..75_000L).random() else -1L
                if (cur.nowAt > 0 && progress >= cur.nowAt) { cur.nowAt = -1L; nowPlayingDrop() }
                // now and then a fact about the song, its artist or its time (your ask: a little chatty, not too chatty):
                // about one song in three, never two within 4 minutes; looked up at once so it's ready
                if (cur.factAt == 0L) {
                    cur.factAt = if (Math.random() < 0.35 && now - lastFactAt > 240_000) (28_000L..60_000L).random() else -1L
                    if (cur.factAt > 0) lookUpFact(cur)
                }
                if (cur.factAt > 0 && progress >= cur.factAt) { cur.factAt = -1L; factDrop(cur) }
                // its bar one by the Space's beat tracker, from 30 s of it as heard
                if (cur.gridFor != cur.track?.uri && progress > 32_000) { cur.gridFor = cur.track?.uri; askGrid(cur) }
                // a chorus handover needs the next song ready (found its beat) before the chorus starts
                // ...and when the next song is faster, the playing song first speeds up to it (speedUpMs) too
                val heardNow = cur.beatBpm.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: cur.track?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: 0.0
                val nextBpm = next?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: 0.0
                val faster = heardNow > 0 && nextBpm > heardNow * 1.007        // under 0.7 % is the same tempo (readings wobble)
                // never more than the rise allowed in one go, whatever the held tempo says (113 -> 117.5 was heard)
                val climb = faster && nextBpm / heardNow <= 1.04 && nextBpm - heardNow <= TEMPO_RISE + 0.2 &&
                    (tempoLimit() <= 0 || nextBpm <= tempoLimit())
                val lead = PREROLL_MS + (if (cur.chorusEndMs > 0) 5_000 else 0) + (if (cur.mixSnapped) 11_000 else 0) + (if (climb) speedUpMs(heardNow, nextBpm) else 0)
                // (a loop-start handover starts the next song 5 s sooner: Spotify's start and the 8 s the engine needs would
                // otherwise land just past that loop start, and the changeover would wait a whole loop for the next one)
                val due = cur.mixAtMs > 0 && progress >= cur.mixAtMs - lead
                val late = cur.durationMs > 0 && cur.durationMs - progress < 30_000
                next?.let { n ->
                    if (cueUri != n.uri && (cur.mixAtMs == 0L || cur.mixAtMs - lead - progress > CUE_MS + 10_000)) cue(other, n)
                }
                if (next != null && cur.playing && (mixNow || due || late) && progress > 15_000) {
                    if (mixNow || late) cur.chorusEndMs = 0          // not waiting for a chorus
                    val urgent = mixNow || late
                    loopMix = !urgent
                    mixNow = false
                    val n = next!!
                    lookup(n)
                    if (nextBpm > 0 && !(n.riddim != null && n.riddim == cur.track?.riddim)) {
                        if (heldBpm > 0 && nextBpm > tempoLimit()) {
                            tempoStepSong = songNo; heldBpm = nextBpm        // can't be matched: a cut, the set starts over here
                            Log.i(TAG, "tempo jumps to ${"%.1f".format(nextBpm)}: too far to match")
                        } else if (heldBpm > 0 && nextBpm > heldBpm + TEMPO_SLIP) {
                            tempoRiseSong = songNo; tempoRisen += nextBpm - heldBpm; heldBpm = nextBpm
                            Log.i(TAG, "tempo rises to ${"%.1f".format(nextBpm)} for ${n.title}")
                        } else if (heldBpm <= 0 || nextBpm < heldBpm - TEMPO_DOWN - 0.5) {
                            heldBpm = nextBpm
                            Log.i(TAG, "tempo now held at ${"%.1f".format(nextBpm)}")
                        }
                    }
                    // a faster next song waits: the playing song climbs to its tempo first, then it starts from
                    // the top (started now, it would play silently through the climb and come in halfway through)
                    if (climb && !urgent && cur.beatBpm > 0) {
                        speedingUpMs = speedUpMs(heardNow, nextBpm)
                        send("speedto ${cur.name} ${"%.2f".format(java.util.Locale.US, cur.beatBpm * nextBpm / heardNow)} $speedingUpMs")
                        Log.i(TAG, "speeding up ${cur.track?.title} from ${"%.2f".format(heardNow)} to ${"%.2f".format(nextBpm)} BPM over ${speedingUpMs / 1000} s, then ${n.title}")
                        setState(State.SPEEDING_FIRST)
                    } else if (startOn(other, n)) { markPlayed(n); setState(State.STARTING_NEXT); if (dropFor != n.uri) prepareDrop(cur.track, n) else playDrop(0) }
                    else { Log.w(TAG, "deck ${other.name} didn't take ${n.title}: waking it"); reviveDeck(other) }
                }
                status = "Now: ${cur.track?.title} · ${bpmText(cur.track)}  →  Next: ${next?.title ?: "choosing…"} · ${bpmText(next)}"
            }
            State.SPEEDING_FIRST -> if (now - stateSince > speedingUpMs + 800) {
                val n = next
                if (n != null && startOn(other, n)) { markPlayed(n); setState(State.STARTING_NEXT); if (dropFor != n.uri) prepareDrop(cur.track, n) else playDrop(0) }
                else { reviveDeck(other); setState(State.IDLE) }
            }
            State.STARTING_NEXT -> {
                refresh(other, 1_000)
                if (other.playing && other.track?.uri == next?.uri && other.progressMs > PREROLL_MS) {
                    send(matchCmd(cur, other))
                    setState(State.MATCHING)
                } else if (now - stateSince > 30_000) {
                    Log.w(TAG, "next song didn't start on deck ${other.name}")
                    next = null
                    setState(State.IDLE)
                }
            }
            // (12 s: with the TV short of memory the engine took 7 s to place a match, and the blend fell back to a cut)
            State.MATCHING -> if (now - stateSince > 12_000) startMix(null)
            // the playing song is being sped up to the next one's tempo; then match again (they're equal now)
            State.SPEEDING_UP -> if (now - stateSince > speedingUpMs + 800) {
                val n = next
                if (speedingUpMs > 8_000 && n != null && startOn(other, n)) {
                    // a long climb found only once the song had started: it played through it, so from the top again
                    setState(State.STARTING_NEXT)
                } else {
                    send(matchCmd(cur, other))
                    setState(State.MATCHING)
                }
            }
            State.MIXING -> if (now - stateSince > mixLen + 20_000) finishMix()
        }
        animateGains()
        h?.postDelayed(::tick, if (state == State.STARTING_NEXT) 500 else 1000)
    }

    /**
     * The changeover, varied at random like a selector does: songs on the same riddim are mostly cut or quickly
     * blended; close tempos get long or quick blends (some through a flanger or phaser); far tempos (no beatmatch
     * possible) a short two-bar blend; one changeover in twenty is an echo-out.
     * matched: the engine's "matched <bpm from> <bpm to> <rate> <delay>" line, or null when it couldn't match.
     */
    private fun sameRiddim(a: Deck, b: Deck): Int {
        val r = a.track?.riddim ?: return 0
        return if (r == b.track?.riddim && app?.let { DjRiddim.oneInstrumental(it, r) } == true) 1 else 0
    }

    private fun startMix(matched: String?) {
        matchRetries = 0
        val cur = decks[live]; val other = decks[1 - live]
        val w = matched?.split(" ")
        val bpm = w?.getOrNull(1)?.toDoubleOrNull() ?: DjMusic.fold(cur.track?.bpm?.takeIf { it > 0 } ?: 90.0)
        val bpmTo = w?.getOrNull(2)?.toDoubleOrNull() ?: bpm
        val rate = w?.getOrNull(3)?.toDoubleOrNull() ?: 1.0
        val wait = w?.getOrNull(5)?.toLongOrNull() ?: 0L                // until the loop start it waits for
        // keep the measured tempos for the screensaver (many songs have no BPM on Deezer)
        if (w != null) { cur.track?.measured = bpm; other.track?.measured = bpmTo }
        // the engine only varispeeds when the tempos are within reach; rate 1 with different tempos means no match
        val matchedOk = matched != null && (rate != 1.0 || abs(ln(bpmTo / bpm)) < 0.01 || sameRiddim(cur, other) == 1)
        val chorus = cur.chorusEndMs > 0
        // Every genre mixes the same way when the beats line up: a clean blend on the beat, only its length differs
        // (blendSeconds). When they can't line up, a short cut (a long blend would clash); an echo-out one time in twenty
        val style = when {
            matchedOk -> "blend"
            Math.random() < 0.05 -> "echo"
            else -> "cut"
        }
        val barSec = 240.0 / bpm
        var bars = 8
        var inMs = 0L
        if (matchedOk) bars = if (other.track?.let { amapiano(cur.track, it) } == true) amapianoBars(cur)
            else maxOf(if (-10L in (app?.let { DjMusic.chosenGenres(it) } ?: emptySet())) 4 else 8, (blendSeconds(cur.track) / barSec / 4).roundToInt() * 4)
        // keys that don't sit together as heard (3 or more steps on the Camelot wheel, after the engine's pitch choice):
        // at most 8 bars, and the engine overlaps the melodies less
        val keySteps = w?.getOrNull(7)?.toIntOrNull() ?: -1
        val clash = matchedOk && keySteps >= 3
        if (clash && bars > 8) { bars = 8; Log.i(TAG, "keys $keySteps steps apart: an 8-bar blend") }
        // between two riddims with the drums not placed (the alignment couldn't read them): short, so a clash is brief
        if (matchedOk && w?.getOrNull(6) == "0" && sameRiddim(cur, other) == 0) {
            bars = 4
            Log.i(TAG, "drums not placed between two songs: a 4-bar blend")
        }
        else if (chorus) {
            // over the chorus: start at its first line
            val progress = cur.progressMs + (SystemClock.uptimeMillis() - cur.progressAt)
            inMs = (cur.mixAtMs - progress).coerceAtLeast(0)
        }
        // clean blends end with an outro tail (echo out, filter out, or both) in the old song's last moments
        val fx = if (matchedOk) listOf("clean-echo", "clean-echo", "clean-filter", "clean-dub").random() else "none"
        send("mix ${cur.name} ${other.name} $style $bars $fx $inMs ${if (clash) 1 else 0}")
        if (style == "blend" && matchedOk) other.track?.matchedIn = true
        mixStartAt = SystemClock.uptimeMillis() + inMs + wait
        playDrop(inMs)
        // the coming song's bar one by the beat tracker, 3.5 s after it's matched (it then has ~11 s; the tracker answers in
        // 2-8 s and the blend is at least 11 s away), from all it has
        // played so far: the engine moves it onto its real bar one while it's still silent. A clip under 10 s isn't asked
        // (8 s came back as 3/4 at 150 BPM)
        if (matchedOk && style == "blend") {
            val delay = if (inMs + wait >= 8_000) 2_000L else (inMs + wait - 6_000).coerceAtLeast(0)
            val uri = other.track?.uri
            main.postDelayed({
                val p = other.progressMs + (SystemClock.uptimeMillis() - other.progressAt)
                if (other.track?.uri == uri && state == State.MIXING && p >= 10_000) askGrid(other, (p / 1000).toInt().coerceAtMost(30))
            }, delay)
        }
        lastStyle = style
        mixLen = inMs + wait + when (style) {
            "blend" -> (bars * barSec * 1000).toLong(); "quick" -> (8 * barSec * 1000).toLong(); "cut" -> (2 * barSec * 1000).toLong()
            else -> (3 * barSec * 1000).toLong()
        }
        setState(State.MIXING)
        Log.i(TAG, "mix ${cur.track?.title} -> ${other.track?.title}: $style $bars bars $fx in $inMs ms${if (chorus) " (chorus)" else ""} (${matched ?: "no match"})")
        say((if (chorus) "In the chorus: mixing into" else when (style) { "echo" -> "Echo out into"; else -> "Mixing into" }) + " ${other.track?.title}")
    }

    /**
     * Whether this mix gets a voice drop (about one in three; always when a riddim run starts), and if so its pieces
     * recorded / found in the background while the next song gets ready.
     */
    private fun prepareDrop(prev: Track?, next: Track) {
        pendingDrop = null
        dropFor = next.uri
        val id = ++dropId
        val a = app ?: return
        if (!DjVoice.enabled(a) || !DjVoice.hasKey(a)) { Log.i(TAG, "voice drop: off or no key"); return }
        // always on the first changeover of a set (the DJ introduces itself) and on every new riddim; else 1 in 3
        val first = songNo == 0
        val runStarts = next.riddim != null && next.riddim != prev?.riddim
        val shout = Party.requestedBy(next.uri)                   // a guest's request: always said, with their name
        if (!first && shout == null && Math.random() > (if (runStarts) 0.7 else 0.25)) { Log.i(TAG, "voice drop: not this mix"); return }
        val riddimToSay = if (runStarts) next.riddim else if (first && riddimMix) prev?.riddim else null
        DjVoice.init(a)
        val reggae = next.riddim != null || listOf(prev, next).any { t -> t != null && DjMusic.info(a, t, fetch = false)?.genreId == DjMusic.REGGAE }
        val (voice, parts) = DjVoice.script(prev?.takeIf { it.title.isNotBlank() }, next, riddimToSay, reggae, intro = first, shout = shout)
        Thread {
            val files = DjVoice.prepare(a, voice, parts)
            Log.i(TAG, "voice drop: ${parts.joinToString(" | ")} (${files.size}/${parts.size} pieces, ${DjVoice.charsThisMonth(a)} chars this month)")
            if (id != dropId) return@Thread                  // too late for its mix: never spoken over a later one
            files.forEach { send("voicepre ${it.path}") }
            pendingDrop = files
        }.start()
    }

    /** ms from now to the next downbeat (or beat) of the song you hear, from the engine's beat reports; 0 if unknown. */
    private fun untilBeat(downbeat: Boolean): Long {
        val d = decks[live]
        if (d.beatBpm <= 0 || d.downbeatAt <= 0) return 0
        val period = (60000.0 / d.beatBpm * if (downbeat) 4 else 1).toLong()
        val since = SystemClock.uptimeMillis() - d.downbeatAt
        return Math.floorMod(-since, period)
    }

    /**
     * Speak the prepared drop as the next song gets ready, ahead of the changeover (a drop lasts 10-16 s, so said at the
     * changeover it talks over the next singer; startMix only speaks one that wasn't ready by then): the dip starts at once, the
     * voice comes in on the first beat, each next phrase waits for the next beat, and the music comes back on a beat.
     */
    private fun playDrop(delayMs: Long) {
        dropId++
        val files = pendingDrop ?: return
        pendingDrop = null
        if (files.isEmpty()) return
        main.postDelayed({
            if (!running) return@postDelayed
            val toDown = untilBeat(false).let { if (it < 200) it + (60000 / decks[live].beatBpm.coerceAtLeast(60.0)).toLong() else it }
            send("duck 0.9 ${(toDown - 50).coerceIn(250, 600)}")   // a gentle 10 % dip: the music stays full under the voice
            main.postDelayed({
                playVoice(files, gapMs = { untilBeat(false).coerceAtLeast(120) }) {
                    main.postDelayed({ send("duck 1 900") }, untilBeat(false))
                }
            }, toDown)
        }, delayMs)
    }

    private var speedingUpMs = 20_000L

    /**
     * How long the playing song takes to speed up from one tempo to the other: 0.05 BPM a second, too slow for the
     * ear to notice (2 BPM over 40 s); at least 20 s, at most 60 s.
     */
    private fun speedUpMs(fromBpm: Double, toBpm: Double) =
        ((toBpm - fromBpm).coerceAtLeast(0.0) / SPEED_UP_BPM_PER_S * 1000).toLong().coerceIn(4_000, 60_000)

    /**
     * The AI DJ (on the Space, see brain/aidj.py) chooses among the picker's best few, in the background: the rules' pick
     * stands at once, and is swapped for the AI's choice only if it answers before that song is cued.
     */
    private fun askAi(ruled: Track) {
        val a = app ?: return
        val list = DjMusic.shortlist.take(8)
        if (list.size < 2 || !DjBrain.configured(a)) return
        val cur = current
        val payload = org.json.JSONObject()
            .put("now", cur?.let { DjMusic.describe(a, it, null) } ?: org.json.JSONObject())
            .put("candidates", org.json.JSONArray(list.map { DjMusic.describe(a, it, cur) }))
            .put("recent", org.json.JSONArray(recentTitles()))
            .put("genre", DjMusic.genresLabel(a))
            .put("time", java.text.SimpleDateFormat("EEE HH:mm", java.util.Locale.US).format(java.util.Date()))
        Thread {
            val r = DjBrain.choose(a, payload) ?: return@Thread
            if (r.has("error")) { Log.i(TAG, "ai: ${r.optString("error")}"); return@Thread }
            val chosen = list.getOrNull(r.optInt("pick", -1)) ?: return@Thread
            main.post {
                if (next !== ruled || cueUri == ruled.uri || !running) return@post        // too late: the rules' pick is cued
                if (chosen !== ruled) next = chosen
                Log.i(TAG, "ai: ${chosen.title}${if (chosen === ruled) " (as the rules)" else " over ${ruled.title}"}: ${r.optString("why")}")
            }
        }.start()
    }

    private val recentList = ArrayList<String>()
    private fun recentTitles(): List<String> = synchronized(recentList) { recentList.takeLast(10) }

    /** Your note for the AI DJ, with what was playing then. */
    fun sendNote(ctx: Context, text: String) {
        val context = listOfNotNull(current?.let { "playing ${it.title} by ${it.artist}" }, recentTitles().dropLast(1).lastOrNull()?.let { "after $it" })
            .joinToString(", ")
        val a = ctx.applicationContext
        Thread {
            val r = DjBrain.note(a, text, context, DjMusic.genres.map { it.second })
            val genre = r?.optString("genre")?.takeIf { it.isNotBlank() }
            val id = genre?.let { g -> DjMusic.genres.firstOrNull { it.second == g }?.first }
            if (id == null) { Log.i(TAG, "ai note: \"$text\" (${if (r?.has("ok") == true) "kept" else "not sent"})"); return@Thread }
            // "switch to R&B": a set in that genre from its top songs (the songs gathered so far are the old genre's)
            Log.i(TAG, "ai note: \"$text\" -> a set of $genre")
            main.post { switchGenre(a, id) }
        }.start()
    }

    /** The set again, in another genre: stopped, then started from that genre's top songs. */
    fun switchGenre(ctx: Context, id: Long) {
        val a = ctx.applicationContext
        if (!running) { startGenre(a, id); return }
        say("Switching to ${DjMusic.genres.firstOrNull { it.first == id }?.second ?: "another genre"}…")
        stop(quiet = true)
        main.postDelayed({ startGenre(a, id) }, 12_000)
    }

    /** Whether a voice may come in now, mid-song: away from changeovers and other voices. */
    private fun quietSpot(): Boolean {
        val a = app ?: return false
        val cur = decks[live]
        val progress = cur.progressMs + (SystemClock.uptimeMillis() - cur.progressAt)
        return running && !Karaoke.on && state == State.IDLE && DjVoice.enabled(a) && progress > 20_000 &&
            SystemClock.uptimeMillis() - lastVoiceAt > 60_000 && (cur.mixAtMs == 0L || cur.mixAtMs - progress > 25_000)
    }

    /** The whispered name on its own, mid-song: at random, and when the drums drop out. */
    private fun whisperNow(why: String) {
        val a = app ?: return
        if (!quietSpot()) return
        Thread {
            val f = DjVoice.whisperFile(a) ?: return@Thread
            main.post {
                if (!quietSpot()) return@post
                Log.i(TAG, "voice: whisper ($why)")
                send("duck 0.9 300")
                playVoice(listOf(f), gapMs = { 180 }) { main.postDelayed({ send("duck 1 900") }, 300) }
            }
        }.start()
    }

    /** "You're listening to ..." about the song playing, mid-song, now and then. */
    private fun nowPlayingDrop() {
        val a = app ?: return
        val t = current ?: return
        if (!quietSpot() || !DjVoice.hasKey(a)) return
        DjVoice.init(a)
        Thread {
            val (voice, parts) = DjVoice.nowPlaying(t)
            val files = DjVoice.prepare(a, voice, parts)
            main.post {
                if (files.isEmpty() || !quietSpot()) return@post
                Log.i(TAG, "voice: now playing, ${parts.joinToString(" | ")}")
                send("duck 0.9 300")
                playVoice(files, gapMs = { untilBeat(false).coerceAtLeast(120) }) { main.postDelayed({ send("duck 1 900") }, 300) }
            }
        }.start()
    }

    private var lastFactAt = 0L

    private fun lookUpFact(d: Deck) {
        val a = app ?: return
        val t = d.track ?: return
        Thread {
            val line = DjBrain.fact(a, t.title.substringBefore(" - ").substringBefore(" (").trim(), t.artist)
            if (d.track === t) d.fact = line
            Log.i(TAG, "fact for ${t.title}: ${if (line.isNullOrEmpty()) "none" else line}")
        }.start()
    }

    /** The song's fact, said over it at a quiet spot (if it came back in time). */
    private fun factDrop(d: Deck) {
        val a = app ?: return
        val t = d.track ?: return
        val line = d.fact?.takeIf { it.isNotBlank() } ?: return
        if (!quietSpot() || !DjVoice.enabled(a)) return
        DjVoice.init(a)
        lastFactAt = SystemClock.uptimeMillis()
        Thread {
            val (voice, parts) = DjVoice.factDrop(t, line)
            val files = DjVoice.prepareFact(a, voice, parts)
            main.post {
                if (files.size != parts.size || !quietSpot() || d.track !== t) return@post
                Log.i(TAG, "voice: fact, ${parts.joinToString(" | ")}")
                send("duck 0.85 300")
                playVoice(files, gapMs = { untilBeat(false).coerceAtLeast(120) }) { main.postDelayed({ send("duck 1 900") }, 300) }
            }
        }.start()
    }

    /** A short voice drop now, over the music, to try the drop level (Menu > AI DJ > Drop level, or the phone). */
    fun testDrop() {
        val a = app ?: return
        if (!running || !DjVoice.hasKey(a)) return
        DjVoice.init(a)
        Thread {
            val (voice, parts) = DjVoice.script(null, current ?: return@Thread, null, false)
            val files = DjVoice.prepare(a, voice, parts.take(2))
            main.post { send("duck 0.9 300"); playVoice(files, gapMs = { 180 }) { main.postDelayed({ send("duck 1 900") }, 300) } }
        }.start()
    }

    @Volatile private var outLatencyMs = 0L       // the engine's output delay (its "latency" report), for the screens
    @Volatile private var voiceDone: (() -> Unit)? = null

    /**
     * The drop's pieces one after another, mixed in by the engine at VOICE_OVER_DB above the music (measured as it
     * plays; both levels are in the log). A piece the engine doesn't finish within 15 s is skipped.
     */
    private fun playVoice(files: List<java.io.File>, gapMs: () -> Long, done: () -> Unit) {
        if (files.isEmpty() || !running) return done()
        val next: () -> Unit = { main.postDelayed({ playVoice(files.drop(1), gapMs, done) }, if (files.size > 1) gapMs() else 0) }
        voiceDone = next
        lastVoiceAt = SystemClock.uptimeMillis()
        send("voice ${files.first().path} ${app?.let { voiceOverDb(it) } ?: VOICE_OVER_DB}")
        main.postDelayed({ if (voiceDone === next) { voiceDone = null; next() } }, 15_000)
    }

    /** Whether the mix plays on the TV's speakers (off while you listen on the phone; kept across sets). */
    fun tvSpeakers(ctx: Context) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getBoolean("tv_speakers", true)
    fun setTvSpeakers(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).edit().putBoolean("tv_speakers", on).apply()
        if (running) send("local ${if (on) 1 else 0}")
    }

    /** How far the voice sits above the music, in dB (adb: MusicCmdReceiver --es voiceOver <dB>). */
    /** How long each song plays (Song length setting): "short" ~1 min, "long" 2-2.5 min, "soul" long for soul and
     *  R&B only (the default). Songs on a riddim keep their own 1:30-2:00 whatever it is. */
    val SONG_LENGTHS = listOf("short" to "Short · about a minute each", "soul" to "Long for soul & R&B, short for the rest",
        "long" to "Long · 2 to 2½ minutes each")
    fun songLength(ctx: Context) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getString("song_len", "soul")!!
    fun setSongLength(ctx: Context, v: String) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).edit().putString("song_len", v).apply()
    fun songLengthLabel(ctx: Context) = SONG_LENGTHS.firstOrNull { it.first == songLength(ctx) }?.second ?: ""

    fun voiceOverDb(ctx: Context) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).getFloat("voice_over", VOICE_OVER_DB.toFloat()).toDouble()
    fun setVoiceOverDb(ctx: Context, db: Double) = ctx.getSharedPreferences("dj_set", Context.MODE_PRIVATE).edit().putFloat("voice_over", db.toFloat()).apply()

    private fun finishMix() {
        val a = app ?: return
        val old = decks[live]
        live = 1 - live
        next = null
        songNo++
        // after a cut the set holds the tempo that came in (read from the sound), not the one before it
        if (lastStyle != "blend" && lastStyle != "quick") { heldBpm = 0.0; tempoStepSong = songNo }
        // every TEMPO_STEP_SONGS songs: the song that just came in climbs slowly, then the set holds the new tempo
        decks[live].let { d ->
            if (songNo - tempoStepSong >= TEMPO_STEP_SONGS && heldBpm > 0 && d.beatBpm > 0) {
                val heard = DjMusic.fold(d.beatBpm)
                val step = TEMPO_STEP_BPM - tempoRisen
                tempoStepSong = songNo; tempoRisen = 0.0
                if (step <= 0.2) return@let                  // the set already rose this much on its own
                // from the tempo held, not the one heard: readings drifting up had already taken a set from 109 to 113, and
                // a step on top of that made room for a 4.4 BPM climb. Already that high: held there, no climb
                val target = heldBpm + step
                if (heard >= target - 0.2) { heldBpm = maxOf(heldBpm, heard); return@let }
                heldBpm = target
                send("speedto ${d.name} ${"%.2f".format(java.util.Locale.US, d.beatBpm * heldBpm / heard)} ${speedUpMs(heard, heldBpm)}")
                Log.i(TAG, "tempo steps up to ${"%.1f".format(heldBpm)}, held for the next $TEMPO_STEP_SONGS songs")
            }
        }
        decks[live].track?.let { t -> DjEnergy.keyOf(a, t.uri)?.let { playedKeys.add(it) } }
        old.device?.let { SpotifyApi.pause(a, old.api, it) }
        old.playing = false
        setState(State.IDLE)
        decks[live].track?.let { checkRiddim(it) }
    }

    /** The screensaver's faders follow the engine's blend (approximately): new one up over it all, old one down from a quarter in. */
    private fun animateGains() {
        val len = (mixLen - (mixStartAt - stateSince)).coerceAtLeast(1)
        val t = if (state == State.MIXING) ((SystemClock.uptimeMillis() - mixStartAt).toFloat() / len).coerceIn(0f, 1f) else 0f
        val down = 1f - ((t - 0.25f) / 0.75f).coerceIn(0f, 1f)
        if (state == State.MIXING && lastStyle == "echo") {
            // echo-out: a switch on the downbeat, not a fade
            val switched = SystemClock.uptimeMillis() >= mixStartAt
            decks[live].gain = if (switched) 0f else 1f; decks[1 - live].gain = if (switched) 1f else 0f
            return
        }
        decks[live].gain = if (state == State.MIXING) Math.sin(down * Math.PI / 2).toFloat() else 1f
        decks[1 - live].gain = if (state == State.MIXING) Math.sin(t * Math.PI / 2).toFloat() else 0f
    }

    private fun bpmText(t: Track?) = t?.bpm?.takeIf { it > 0 }?.let { "${DjMusic.fold(it).roundToInt()} BPM" } ?: "? BPM"

    private fun setState(s: State) { state = s; stateSince = SystemClock.uptimeMillis() }

    private fun onEvent(line: String) {
        if (line == "voiceend" || line.startsWith("voicefail")) { voiceDone?.let { voiceDone = null; main.post(it) }; return }
        if (!running) return
        when {
            line.startsWith("needup") -> if (state == State.MATCHING) {
                // the next song is faster: speed the playing song up to it gradually (never slow the new one down)
                val w = line.split(" ")
                speedingUpMs = speedUpMs(w.getOrNull(2)?.toDoubleOrNull() ?: 0.0, w.getOrNull(3)?.toDoubleOrNull() ?: 0.0)
                send("speed ${decks[live].name} ${w.getOrNull(1)} $speedingUpMs")
                Log.i(TAG, "speeding up ${current?.title} from ${w.getOrNull(2)} to ${w.getOrNull(3)} BPM")
                setState(State.SPEEDING_UP)
            }
            // the new song started late (Spotify refused it at first): a few seconds more buffered is a beatmatch, not a cut
            line == "nomatch short" && state == State.MATCHING && matchRetries < 4 && msLeft() > 20_000 -> {
                matchRetries++
                setState(State.MATCHING)
                h?.postDelayed({
                    if (state == State.MATCHING) {
                        val cur = decks[live]; val other = decks[1 - live]
                        setState(State.MATCHING)
                        send(matchCmd(cur, other))
                    }
                }, 2000)
            }
            line.startsWith("matched") || line.startsWith("nomatch") -> if (state == State.MATCHING) startMix(if (line.startsWith("matched")) line else null)
            line.startsWith("faded") -> if (state == State.MIXING) finishMix()
            line.startsWith("breakdown") -> if (line.endsWith(" " + decks[live].name) && Math.random() < 0.75) whisperNow("drums down")
            line.startsWith("error") -> Log.w(TAG, line)
        }
    }

    // ---------------- where the songs come from ----------------

    private const val POOL_MIN = 20                             // unplayed songs kept ready
    private val usedArtists = HashSet<String>()                 // artists whose songs were added (normalised)
    @Volatile private var growing = false

    /**
     * Keeps POOL_MIN unplayed songs ready: artists Deezer relates to the one playing (and the first song's), not
     * used yet. Each one's top songs are scanned on Deezer first; those at the tempo held (and a couple Deezer has no
     * tempo for, which get measured) are looked up on Spotify; then analysed like the rest. In the background.
     */
    private var scanAt = 0L
    private var matchRetries = 0
    private var loopMix = true                                   // this changeover waits for a loop start of the playing song
    private var lastVoiceAt = 0L

    /** A pool song on Spotify, by its exact recording (ISRC): the one Spotify look-up a pool song costs. */
    private fun fromPool(a: Context, s: org.json.JSONObject, id: Long): Track? {
        val isrc = s.optString("isrc").takeIf { it.isNotBlank() } ?: return null
        val hit = SpotifyApi.searchTracks(a, "isrc:$isrc", 1).firstOrNull() ?: return null
        DjBrain.storePool(a, hit.uri, s, id)
        return Track(hit.uri, hit.title, hit.artist)
    }

    private fun grow(force: Boolean = false) {
        val a = app ?: return
        if (growing || !running) return
        val have = ArrayList(pool)
        if (!force && have.count { !wasPlayed(it) } >= POOL_MIN) return
        if (force && SystemClock.uptimeMillis() - scanAt < 120_000) return    // Spotify's allowance is small
        scanAt = SystemClock.uptimeMillis()
        val from = listOfNotNull(current, have.firstOrNull()).map { DjSource.lead(it.artist) }.filter { it.isNotBlank() }.distinct()
        if (from.isEmpty()) return
        growing = true
        Thread {
            val added = ArrayList<Track>()
            var atTempo = 0
            try {
                // the Space's pool first: only songs that fit, measured already; Deezer's related artists if it has none
                val id = DjMusic.chosenGenres(a).firstOrNull { DjBrain.inPool(it) }
                val tempo = heldBpm.takeIf { it > 0 } ?: current?.bpm?.takeIf { it > 0 }?.let { DjMusic.fold(it) } ?: 0.0
                if (id != null) for (s in DjBrain.poolSongs(a, id, if (tempo > 0) tempo - TEMPO_DOWN else 0.0, if (tempo > 0) tempo + tempoRise() else 0.0, 40)) {
                    if (added.size >= 8 || !running) break
                    val named = Track("", s.optString("title"), s.optString("artist"))
                    if (wasPlayed(named) || have.any { nameKey(it) == nameKey(named) } || added.any { nameKey(it) == nameKey(named) }) continue
                    fromPool(a, s, id)?.let { added.add(it); atTempo++ }
                    Thread.sleep(500)                           // gently: Spotify's allowance is small
                }
                if (added.isEmpty()) for (artist in from) {
                    val style = DjMusic.chosenGenres(a).flatMap { DjSource.ARTIST_STYLES[it] ?: emptyList() }
                    for (r in style + DjSource.related(a, artist)) {
                        if (added.size >= 15 || !running) break
                        if (!usedArtists.add(DjSource.norm(r))) continue
                        val held = heldBpm
                        val top = DjSource.topSongs(r)
                        val fit = top.filter { it.bpm > 0 && (held <= 0 || DjMusic.fold(it.bpm) in (held - TEMPO_DOWN)..(held + tempoRise())) }.take(5)
                        for (f in fit + top.filter { it.bpm <= 0 }.take(2)) {
                            val name = f.title.substringBefore(" (").substringBefore(" - ")
                            val s = SpotifyApi.searchTracks(a, "track:\"$name\" artist:\"$r\"", 1).firstOrNull()
                            Thread.sleep(500)                           // gently: Spotify's allowance is small
                            if (s == null || DjSource.norm(DjSource.lead(s.artist)) != DjSource.norm(r)) continue
                            val t = Track(s.uri, s.title, s.artist)
                            if (have.any { it.uri == t.uri } || added.any { it.uri == t.uri } || wasPlayed(t)) continue
                            if (f.bpm > 0) { DjMusic.note(a, t.uri, f, DjSource.genreOfAlbum(f.albumId)); atTempo++ }
                            added.add(t)
                        }
                    }
                }
                if (added.isNotEmpty() && running) {
                    Log.i(TAG, "songs: +${added.size} ($atTempo at the tempo on Deezer) from artists related to ${from.joinToString()}")
                    h?.post {
                        pool.addAll(added)
                        // the scan found songs at the tempo: a next song chosen for want of one gives way
                        val n = next
                        val nb = n?.let { DjMusic.info(a, it, fetch = false)?.bpm }?.takeIf { it > 0 }?.let { DjMusic.fold(it) }
                        if (atTempo > 0 && state == State.IDLE && cueUntil == 0L && n != null && n.riddim == null && heldBpm > 0 &&
                            (nb == null || nb !in (heldBpm - TEMPO_DOWN)..(heldBpm + tempoRise()))) {
                            next = null; cueUri = null
                            decks[live].mixAtMs = 0; decks[live].chorusEndMs = 0
                        }
                    }
                    if (DjBrain.useBrain(a)) {
                        DjBrain.prefill(a, added); DjStyle.fill(a, added)
                        for (t in added) { t.bpm = null; lookup(t) }
                    } else for (t in added) { if (running) lookup(t) }
                } else Log.i(TAG, "songs: none new from artists related to ${from.joinToString()}")
            } catch (e: Exception) {
                Log.w(TAG, "songs: $e")
            }
            growing = false
        }.start()
    }
}

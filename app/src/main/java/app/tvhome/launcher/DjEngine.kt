package app.tvhome.launcher

import android.media.AudioAttributes
import android.media.AudioFocusInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.audiopolicy.AudioPolicy
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AI DJ audio engine with two decks. Runs as root through app_process (like TvCtl), started and fed by DjSet:
 * CLASSPATH=<apk> app_process /system/bin app.tvhome.launcher.DjEngine <deck A uid> <deck B uid>
 *
 * Deck A is the normal Spotify, deck B the copy in the hidden user (DjDeck), each with its own account, so two songs
 * really play at once. One audio policy takes both Spotifys off the speakers (a loop-back mix per uid) and this
 * process plays them through its own AudioTrack (which still goes through the TV's sound presets and ARC). The same
 * policy makes it Android's audio-focus referee: every request is granted and nobody is told to stop, otherwise the
 * second Spotify starting would pause the first. Nothing is saved; if this process ends, Android drops the policy
 * and both Spotifys go straight back to the speakers.
 *
 * A mix: the next song plays silently on the other deck while both beats are found (0.05 BPM resolution). "match"
 * gives it the playing song's tempo (a small varispeed, at most ~6 %) and a delay so its downbeats land on the
 * playing song's downbeats; "mix" then runs one of the transitions below from that downbeat, timed in bars the way
 * DJs phrase a mix. Speed changes up to 3 % (all a match or speed-up uses) are played like a turntable's pitch
 * fader: resampled, the pitch moving with the tempo (half a semitone at most), with nothing spliced, so no warble.
 * Only further off its own speed is a deck time-stretched (WSOLA, key lock). During blends the beats are re-measured twice a second as they are heard and the incoming deck's
 * speed is nudged (a phase lock, gliding to each correction over ~0.5 s), so a small tempo error can't drift into a flam. Afterwards the new song eases back
 * to its own speed.
 *   blend / quick   the new song rises over the first 60 % of the blend (any number of bars, e.g. one chorus;
 *                   quick = 8) while the old one stays full until halfway, then eases out; basses swap over the halfway bar; the
 *                   old song can go through a flanger or phaser, with a gentle reverb wash on its way out
 *   cut             a short two-bar blend (for songs on the same riddim)
 *   echo            the old song at full volume to the downbeat, its last half beat echoing away underneath while
 *                   the new one drops in at full volume (the one changeover that isn't a slow fade)
 *   rewind          the old song spins back like a record pulled up, the new one drops on the next bar
 *
 * Commands on stdin:                                Events on stdout (each ends with " @<uptime ms>"):
 *   match <from> <to> <bpm from> <bpm to>             ready / error <why>
 *   mix <from> <to> <style> <bars> <fx> [in ms]       matched <bpm from> <bpm to> <rate> <delay ms> / nomatch <why>
 *     style: blend, quick, cut, echo, rewind          mixing <style> <bars> <fx>
 *     fx: none, flanger, phaser                       faded <to>
 *   gain <a|b> <0..1> <ms>                            lv <a> <b>   (deck levels after gain, 0..1, 8 per second)
 *   hint <a|b> <bpm>   the song's BPM if known        beat <a|b> <bpm as heard> <ms to its next downbeat> (every 2 s)
 *   duck <0..1> <ms>   whole-mix level (under the DJ's voice)
 *   speed <a|b> <x> <ms>  speed a deck up gradually     needup <speed deck A needs> <bpm A> <bpm B>  (B is faster)
 *   stop                                              stopped
 */
object DjEngine {
    private const val SR = 48000
    private const val BLOCK = 480                     // 10 ms; also the beat-envelope step
    private const val RING = SR * 40                  // frames per deck ring (40 s: a changeover can wait a whole loop
                                                      // for its loop start and the new song's cue 1 is still here)
    private const val ENV = 3000                      // envelope blocks kept per deck (30 s)
    private const val LAG = SR * 8 / 100              // a silent deck waits 80 ms behind its capture
    private const val PRIME_FRAMES = SR * 7            // the cushion a deck you hear plays behind Spotify (at least)
    private const val SILENT = 150f
    private const val WS_N = 1024                     // key lock slice (21 ms), hop half of it, search +-4 ms
    private const val WS_HOP = WS_N / 2
    private const val WS_SEARCH = 192
    private const val KEY_LOCK_FROM = 0.056           // key lock only this far off a song's own speed (beyond any match)
    private val hann = FloatArray(WS_N) { (0.5 - 0.5 * Math.cos(2 * Math.PI * it / WS_N)).toFloat() }

    /** A value that follows timed ramps (output-clock frames); before the first ramp it holds `base`. */
    private class Auto(var base: Double) {
        private class Seg(val start: Long, val len: Long, val from: Double, val to: Double)
        private val segs = ArrayList<Seg>()
        fun set(v: Double) { segs.clear(); base = v }
        fun ramp(start: Long, len: Long, from: Double, to: Double) { segs.add(Seg(start, max(1, len), from, to)) }
        fun at(clock: Long): Double {
            var v = base
            for (s in segs) {
                if (clock < s.start) break
                v = if (clock >= s.start + s.len) s.to else s.from + (s.to - s.from) * (clock - s.start).toDouble() / s.len
            }
            return v
        }
        /** Fold finished ramps into base so the list stays short. */
        fun settle(clock: Long) { if (segs.isNotEmpty() && segs.all { clock >= it.start + it.len }) { base = segs.last().to; segs.clear() } }
    }

    private class Deck(val name: String) {
        val ring = ShortArray(RING * 2)
        @Volatile var cap = 0L                        // frames captured
        var pos = -1.0                                // next frame to play (fractional while varispeed)
        var held = false                              // beatmatched: keep its delay, don't snap back to 80 ms
        var priming = false                           // waits (silent) until PRIME_FRAMES are buffered, then plays
        var stallLogged = 0L
        var easedAt = 0L
        val x = Auto(0.0)                             // fade position 0..1, gain = sin(x * pi / 2)
        // a three-band mixer channel (crossovers at 200 Hz and 2.5 kHz): the stems a blend hands over one at a time
        val bass = Auto(1.0)                          // low band (< 200 Hz: kick and bassline)
        val mid = Auto(1.0)                           // mid band (voices, chords, the melody)
        val high = Auto(1.0)                          // top band (> 2.5 kHz: hats, shakers)
        val eq = FloatArray(32)                       // the crossovers' filter state (8 biquads x 2 channels)
        var eqMix = 0f                                // 0 plain, 1 through the crossovers (only around a changeover: they cost)
        var pitchLock = false                         // key lock at any speed: kept at its own pitch, in tune with the other song
        var dbRef = -1.0                              // capture frame of a downbeat by the Space's beat tracker (-1: none)
        // its sound through the song, for where its sections change: pitch classes and band levels every 80 ms
        val feat = FloatArray(FEAT_MAX * FEAT_DIM); var featN = 0; var featFrom = 0L; var featNext = 0L
        var phraseSeen = -1; var phraseAt = 0L; var phraseDone = false
        var start0 = -1.0                             // capture frame where its song's sound starts (-1: not seen)
        var phraseBars = 0                            // its loops start this many bars after its first bar (its sections)
        val rate = Auto(1.0)                          // playback speed (match, glide back)
        var corr = 0.0; var integ = 0.0               // phase-lock speed correction while blending
        var corrT = 0.0                               // the correction it glides to
        var rewindStart = Long.MAX_VALUE; var rewindLen = 1L
        var fx = 0                                    // 0 none, 1 flanger, 2 phaser
        val fxWet = Auto(0.0)
        val reverbSend = Auto(0.0)
        val echoSend = Auto(0.0)
        var echoPre = false                           // the echo takes the deck before its fader (an echo "throw")
        val hpCut = Auto(0.0)                         // high-pass cutoff in Hz (0: off), for a filter-out
        val hp = FloatArray(2)
        var beatFrames = 0.0                          // capture frames per beat (from the last analysis)
        var cueing = false                            // silent, but its tempo is being measured (see "cue")
        var floor = 0L                                // capture before this frame is an earlier song's: ignored
        var hint = 0.0                                // BPM of its song from Deezer (0: unknown), see "hint"
        var reports = 0                               // beat reports since the song started (for the "truth" reading)
        var lastScan = 0L                             // when the beat report last scanned all tempos
        var cue1 = -1.0                               // capture frame of the song's cue 1, its instrumental's first bar
                                                      // (-1 not found yet, -2 unknown): its 8-bar loops count from here
        var lastBreak = 0L                            // when its drums last dropped out ("breakdown")
        // key lock (WSOLA time-stretch): overlapping windowed slices of the ring, each placed where it best continues
        // the previous one, so the tempo changes and the pitch doesn't
        val ws = Wsola()
        var stretching = false
        var leaveFade = 0                             // samples left of the crossfade back to plain playback
        // filter / effect state
        val flange = Array(2) { FloatArray(4096) }; var flangeIdx = 0
        val ap = Array(2) { FloatArray(4) }; val apX = Array(2) { FloatArray(4) }; val phFb = FloatArray(2)
        var level = 0.0
        // beat envelope (filled by the capture thread)
        val envAll = FloatArray(ENV); val envLow = FloatArray(ENV); val rms = FloatArray(ENV)
        @Volatile var envBlocks = 0L
    }

    private class Wsola {
        val acc = FloatArray(WS_N * 2)
        val out = FloatArray(WS_HOP * 2)
        var outIdx = WS_HOP                           // next sample of `out` to hand out (WS_HOP = empty)
        var prevStart = 0L
        var started = false
        fun reset() { acc.fill(0f); outIdx = WS_HOP; started = false }
    }

    private class Grid(val beatFrames: Double, val downbeat: Double, val bpm: Double, val score: Double, val phaseBlock: Double)

    private val decks = arrayOf(Deck("a"), Deck("b"))
    private val lock = Object()
    @Volatile private var running = true
    @Volatile private var outClock = 0L
    private var policy: Any? = null
    // Linkwitz-Riley crossovers (two Butterworth biquads in a row each side): the bands add back up to the song as it was
    private class Biquad(val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float)
    private fun butter(fc: Double, high: Boolean): Biquad {
        val w = 2 * PI * fc / SR; val cw = Math.cos(w); val al = sin(w) / (2 * 0.7071067811865476); val a0 = 1 + al
        val b0 = (if (high) (1 + cw) / 2 else (1 - cw) / 2) / a0
        val b1 = (if (high) -(1 + cw) else 1 - cw) / a0
        return Biquad(b0.toFloat(), b1.toFloat(), b0.toFloat(), (-2 * cw / a0).toFloat(), ((1 - al) / a0).toFloat())
    }
    private const val EQ_STEP = 1f / 960
    private val lo1 = butter(200.0, false); private val hi1 = butter(200.0, true)
    private val lo2 = butter(2500.0, false); private val hi2 = butter(2500.0, true)
    /** One biquad (transposed direct form II) on state s[k], s[k + 1]. */
    private fun bq(f: Biquad, s: FloatArray, k: Int, x: Float): Float {
        val y = f.b0 * x + s[k]
        s[k] = f.b1 * x - f.a1 * y + s[k + 1]
        s[k + 1] = f.b2 * x - f.a2 * y
        return y
    }

    // the pending / running mix
    private var t0 = -1L                              // output clock of the matched downbeat
    private var barOut = SR * 2.0                     // bar length in output frames
    private var mixFrom: Deck? = null; private var mixTo: Deck? = null
    private var mixEnd = Long.MAX_VALUE
    private var lockFrom = Long.MAX_VALUE; private var lockUntil = 0L   // phase lock window
    private var toRate = 1.0

    // shared effects: echo line and a small Freeverb-style reverb
    private val echo = Array(2) { FloatArray(SR * 2) }; private var echoIdx = 0; private var echoLen = SR / 2
    private val combLen = intArrayOf(1214, 1293, 1390, 1476)
    private val apLen = intArrayOf(605, 480)
    private val combs = Array(2) { ch -> Array(4) { FloatArray(combLen[it] + ch * 25) } }
    private val combIdx = Array(2) { IntArray(4) }; private val combStore = Array(2) { FloatArray(4) }
    private val aps = Array(2) { ch -> Array(2) { FloatArray(apLen[it] + ch * 25) } }
    private val apIdx = Array(2) { IntArray(2) }
    private var limiterGain = 1f
    private val master = Auto(1.0)                    // whole-mix level: dipped under the DJ's voice ("duck")

    private fun out(s: String) = synchronized(System.out) { println("$s @${android.os.SystemClock.uptimeMillis()}"); System.out.flush() }

    @JvmStatic
    fun main(args: Array<String>) {
        val uids = args.mapNotNull { it.toIntOrNull() }
        if (uids.size != 2) { out("error need two uids"); return }
        // one engine at a time: an older one still running (its DJ gone, e.g. the app was updated) is stopped first,
        // or the two would both play
        val pidFile = java.io.File("/data/local/tmp/djengine.pid")
        try {
            pidFile.readText().trim().toIntOrNull()?.let { old ->
                if (old != android.os.Process.myPid() && java.io.File("/proc/$old/cmdline").readText().contains("DjEngine")) {
                    android.os.Process.killProcess(old); Thread.sleep(300)
                }
            }
        } catch (_: Throwable) {}
        try { pidFile.writeText(android.os.Process.myPid().toString()) } catch (_: Throwable) {}
        Looper.prepareMainLooper()
        val recs: List<AudioRecord>
        try {
            recs = register(uids)
        } catch (e: Throwable) {
            out("error capture: ${e.cause ?: e}")
            return
        }
        decks[0].x.set(1.0)                                  // deck A starts audible, B silent
        decks[0].priming = true                              // the first song starts once 7 s are buffered
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            // ~400 ms of output buffer: a short stall elsewhere on the TV (memory being swapped, an app starting) is
            // absorbed instead of heard as a dropout; the beat reports allow for it (outLatencyMs)
            .setBufferSizeInBytes(max(AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2, SR * 4 * 4 / 10))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        recs.forEach { it.startRecording() }
        track.play()
        outTrack = track
        outLatencyMs = track.bufferSizeInFrames * 1000L / SR + 20
        out("latency $outLatencyMs")
        Thread { tapServer() }.apply { isDaemon = true }.start()     // never keeps the engine alive after "stop"
        Thread { clipServer() }.apply { isDaemon = true }.start()
        val threads = listOf(
            Thread { capture(recs[0], decks[0]) }, Thread { capture(recs[1], decks[1]) }, Thread { play(track) },
            Thread { phaseLock() }, Thread { beatReport() }
        )
        // the sound comes first: capture and playback at top priority, the measuring threads low so they never starve it
        threads.forEachIndexed { i, t -> t.priority = if (i < 3) Thread.MAX_PRIORITY else Thread.MIN_PRIORITY; t.start() }
        // the DJ pings every 10 s: an engine that hears nothing for 30 s has lost its DJ and ends itself
        lastInput = android.os.SystemClock.uptimeMillis()
        Thread {
            while (true) {
                Thread.sleep(5000)
                if (android.os.SystemClock.uptimeMillis() - lastInput > 30_000) { out("stopped (no DJ)"); System.exit(0) }
            }
        }.apply { isDaemon = true }.start()
        // Commands on their own thread: the main thread runs the looper the focus callbacks arrive on
        Thread {
            try {
                val input = BufferedReader(InputStreamReader(System.`in`))
                while (running) {
                    val line = input.readLine() ?: break
                    lastInput = android.os.SystemClock.uptimeMillis()
                    command(line.trim().split(" "))
                }
            } catch (_: Throwable) {
            }
            running = false
            threads.forEach { it.join(500) }
            recs.forEach { try { it.stop(); it.release() } catch (_: Throwable) {} }
            try { track.stop(); track.release() } catch (_: Throwable) {}
            try {
                val un = AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policy!!.javaClass)
                un.isAccessible = true; un.invoke(null, policy)
            } catch (_: Throwable) {}
            out("stopped")
            System.exit(0)
        }.start()
        val main = Handler(Looper.getMainLooper())
        main.post(object : Runnable {
            override fun run() {
                if (!running) return
                out("lv ${"%.2f".format(decks[0].level)} ${"%.2f".format(decks[1].level)}")
                main.postDelayed(this, 125)
            }
        })
        out("ready")
        Looper.loop()
    }

    /** Grants every focus request without telling the current holder to stop, so both decks keep playing. */
    private class Referee : AudioPolicy.AudioPolicyFocusListener() {
        override fun onAudioFocusRequest(afi: AudioFocusInfo, requestResult: Int) {
            try {
                val svc = Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", android.os.IBinder::class.java)
                    .invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio"))
                val cb = policy!!.javaClass.getDeclaredMethod("cb").apply { isAccessible = true }.invoke(policy)
                svc.javaClass.methods.first { it.name == "setFocusRequestResultFromExtPolicy" }.invoke(svc, afi, 1 /* GRANTED */, cb)
            } catch (e: Throwable) {
                out("error focus: ${e.cause ?: e}")
            }
        }
    }

    /** One policy: a loop-back-only mix per Spotify uid, plus the focus referee. Returns a recorder per deck. */
    private fun register(uids: List<Int>): List<AudioRecord> {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixB = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixes = uids.map { uid ->
            val rb = ruleB.getConstructor().newInstance()
            ruleB.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java).invoke(rb, 4 /* RULE_MATCH_UID */, uid)
            val rule = ruleB.getMethod("build").invoke(rb)
            val mb = mixB.getConstructor(rule.javaClass).newInstance(rule)
            mixB.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
            mixB.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, 2 /* LOOP_BACK only */)
            mixB.getMethod("build").invoke(mb)
        }
        val polB = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val pb = polB.getConstructor(android.content.Context::class.java).newInstance(null)
        mixes.forEach { polB.getMethod("addMix", it.javaClass).invoke(pb, it) }
        polB.getMethod("setIsAudioFocusPolicy", Boolean::class.javaPrimitiveType).invoke(pb, true)
        polB.getMethod("setAudioPolicyFocusListener", AudioPolicy.AudioPolicyFocusListener::class.java).invoke(pb, Referee())
        val p = polB.getMethod("build").invoke(pb)
        policy = p
        val reg = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", p.javaClass)
        reg.isAccessible = true
        val r = reg.invoke(null, p) as Int
        if (r != 0) throw IllegalStateException("register $r")
        return mixes.map { p.javaClass.getMethod("createAudioRecordSink", it.javaClass).invoke(p, it) as AudioRecord }
    }

    // ---------------- commands ----------------

    private fun command(c: List<String>) {
        fun deck(n: String?) = decks.firstOrNull { it.name == n }
        when (c.firstOrNull()) {
            "gain" -> synchronized(lock) {
                val d = deck(c.getOrNull(1)) ?: return
                val g = (c.getOrNull(2)?.toDoubleOrNull() ?: return).coerceIn(0.0, 1.0)
                val now = outClock
                d.x.settle(now)
                d.x.ramp(now, (c.getOrNull(3)?.toLongOrNull() ?: 0) * SR / 1000, d.x.at(now), Math.asin(g) * 2 / PI)
            }
            "match" -> {
                val from = deck(c.getOrNull(1)) ?: return
                val to = deck(c.getOrNull(2)) ?: return
                match(from, to, c.getOrNull(3)?.toDoubleOrNull() ?: 0.0, c.getOrNull(4)?.toDoubleOrNull() ?: 0.0, c.getOrNull(5)?.toDoubleOrNull() ?: 0.0, c.getOrNull(6) == "1", c.getOrNull(7) == "1",
                    c.getOrNull(8)?.takeIf { keyRe.matches(it) }, c.getOrNull(9)?.takeIf { keyRe.matches(it) })
            }
            "mix" -> synchronized(lock) {
                val from = deck(c.getOrNull(1)) ?: return
                val to = deck(c.getOrNull(2)) ?: return
                mix(from, to, c.getOrNull(3) ?: "blend", c.getOrNull(4)?.toIntOrNull() ?: 8, c.getOrNull(5) ?: "none",
                    c.getOrNull(6)?.toLongOrNull() ?: 0, c.getOrNull(7) == "1")
            }
            "hint" -> deck(c.getOrNull(1))?.let { it.hint = c.getOrNull(2)?.toDoubleOrNull() ?: 0.0; it.beatFrames = 0.0; it.reports = 0; it.floor = it.cap; it.cue1 = -1.0
                it.dbRef = -1.0; it.featN = 0; it.featFrom = it.cap; it.featNext = it.cap; it.phraseSeen = -1; it.phraseDone = false
                it.start0 = -1.0; it.phraseBars = 0 }
            // a silent deck's tempo measured all the same: cue <a|b> <1|0>
            "cue" -> deck(c.getOrNull(1))?.let { it.cueing = c.getOrNull(2) == "1" }
            // speed a deck up (or set its speed) gradually: speed <a|b> <factor> <ms>; key lock keeps its pitch
            "speed" -> synchronized(lock) {
                val d = deck(c.getOrNull(1)) ?: return
                val f = (c.getOrNull(2)?.toDoubleOrNull() ?: return).coerceIn(0.96, 1.06)
                val now = outClock
                val cur = d.rate.at(now) * (1 + d.corr)
                d.corr = 0.0; d.corrT = 0.0; d.integ = 0.0
                d.rate.set(cur)
                d.rate.ramp(now, (c.getOrNull(3)?.toLongOrNull() ?: 12000) * SR / 1000, cur, maxOf(cur, f))
            }
            // the same to a tempo as heard: speedto <a|b> <bpm> <ms>
            "speedto" -> synchronized(lock) {
                val d = deck(c.getOrNull(1)) ?: return
                if (d.beatFrames <= 0) return
                val f = ((c.getOrNull(2)?.toDoubleOrNull() ?: return) / (60.0 * SR / d.beatFrames)).coerceIn(0.96, 1.06)
                val now = outClock
                val cur = d.rate.at(now) * (1 + d.corr)
                d.corr = 0.0; d.corrT = 0.0; d.integ = 0.0
                d.rate.set(cur)
                d.rate.ramp(now, (c.getOrNull(3)?.toLongOrNull() ?: 12000) * SR / 1000, cur, maxOf(cur, f))
            }
            "karaoke" -> karaokeOn = c.getOrNull(1) == "1"
            "duck" -> synchronized(lock) {
                val g = (c.getOrNull(1)?.toDoubleOrNull() ?: 1.0).coerceIn(0.0, 1.0)
                val now = outClock
                master.settle(now)
                master.ramp(now, (c.getOrNull(2)?.toLongOrNull() ?: 300) * SR / 1000, master.at(now), g)
            }
            // the DJ's voice: voice <mp3 path> <dB above the music>
            "voice" -> c.getOrNull(1)?.let { voice(it, c.getOrNull(2)?.toDoubleOrNull() ?: 6.0) }
            // decoded ahead, so the piece starts the moment it's asked for: voicepre <mp3 path>
            "voicepre" -> c.getOrNull(1)?.let { p ->
                Thread { try { decode(p)?.let { if (voicePre.size > 8) voicePre.clear(); voicePre[p] = it } } catch (_: Throwable) {} }.start()
            }
            // the TV's own speakers: local 0 (silent, e.g. while you listen on the phone) or local 1
            "local" -> outTrack?.setVolume(if (c.getOrNull(1) == "0") 0f else 1f)
            // a downbeat of a deck's song by the Space's beat tracker (from a clip, see clipServer): grid <a|b> <capture frame>
            "grid" -> deck(c.getOrNull(1))?.let { d -> c.getOrNull(2)?.toDoubleOrNull()?.let { regrid(d, it, c.getOrNull(3)?.toIntOrNull() ?: 4) } }
            // the song's real tempo when our reading was a 4:3 or 3:2 misread (Deezer's figure held it there): tempo <a|b>
            // <bpm as recorded> <capture frame of a downbeat>; its loops count from that downbeat until its sections say
            "tempo" -> synchronized(lock) {
                val d = deck(c.getOrNull(1)) ?: return
                val bpm = c.getOrNull(2)?.toDoubleOrNull()?.takeIf { it in 60.0..200.0 } ?: return
                val f = c.getOrNull(3)?.toDoubleOrNull() ?: return
                if (t0 > 0 && (d === mixFrom || d === mixTo)) return    // not under a changeover already placed
                val g = analyze(d, d.cap - SR * 8, d.cap, bpm, span = 1.5)
                d.beatFrames = g?.beatFrames ?: (60.0 * SR / bpm); d.hint = bpm; d.dbRef = f; d.phraseSeen = -1; d.phraseDone = false; d.phraseBars = 0
                d.cue1 = if (d.start0 >= 0) firstBar(d.start0, f, d.beatFrames) else f
                out("tempo ${d.name}: ${"%.2f".format(60.0 * SR / d.beatFrames)} BPM (the beat tracker said ${"%.1f".format(bpm)}), its loops from its first bar")
            }
            "stop" -> running = false
        }
    }

    // ---------------- the DJ's voice ----------------

    @Volatile private var voiceBuf: FloatArray? = null     // mono, at SR, already at its level
    // karaoke: the singer (mixed in the middle) mostly taken out of the music; the bass under 200 Hz stays (it's in
    // the middle too), the sides (guitars, keys, backing) stay. The DJ's voice comes after, so it's untouched
    @Volatile private var karaokeOn = false
    private var karaokeWet = 0f
    private val karaokeLow = FloatArray(4)
    private var voicePos = 0
    private val voicePre = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
    @Volatile private var musicPow = 0.0                   // the mix's loudness (mean square, ~3 s average), before the voice

    /**
     * One piece of a voice drop, mixed into the output (so it goes through the same limiter as the music and keeps
     * its place above it): its speech level (pauses left out) is set `overDb` above the music's level right now.
     * Both levels are reported ("voice ... music <dBFS> voice <dBFS> -> gain <dB>"), then "voiceend" when it's done.
     */
    private fun voice(path: String, overDb: Double) {
        Thread {
            try {
                val pcm = voicePre.remove(path) ?: decode(path) ?: run { out("voicefail $path"); return@Thread }
                val w = SR / 20
                val pw = DoubleArray(pcm.size / w) { k -> var s = 0.0; for (i in k * w until (k + 1) * w) s += pcm[i] * pcm[i]; s / w }
                val top = pw.maxOrNull() ?: 0.0
                val speech = pw.filter { it > top * 1e-3 }.average()
                fun dbfs(pow: Double) = 10 * kotlin.math.log10(max(pow, 1e-9) / (32768.0 * 32768.0))
                val music = dbfs(musicPow).let { if (it < -45) -20.0 else it }
                val spoken = dbfs(speech)
                val gainDb = music + overDb - spoken
                val g = 10.0.pow(gainDb / 20).toFloat()
                for (i in pcm.indices) pcm[i] *= g
                out("voice ${path.substringAfterLast('/')} music ${"%.1f".format(music)} dBFS voice ${"%.1f".format(spoken)} dBFS -> gain ${"%.1f".format(gainDb)} dB, ${pcm.size * 1000L / SR} ms")
                voicePos = 0; voiceBuf = pcm
            } catch (e: Throwable) {
                out("voicefail $e")
            }
        }.start()
    }

    /** An audio file decoded to mono floats (16-bit scale) at SR. */
    private fun decode(path: String): FloatArray? {
        val ex = android.media.MediaExtractor()
        ex.setDataSource(path)
        val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: run { ex.release(); return null }
        ex.selectTrack(ti)
        val fmt = ex.getTrackFormat(ti)
        var rate = fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
        var chans = fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
        val codec = android.media.MediaCodec.createDecoderByType(fmt.getString(android.media.MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        var buf = FloatArray(SR * 8); var n = 0
        val info = android.media.MediaCodec.BufferInfo()
        var inDone = false; var outDone = false; var spins = 0
        while (!outDone && spins++ < 20000) {
            if (!inDone) {
                val i = codec.dequeueInputBuffer(5000)
                if (i >= 0) {
                    val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (size < 0) { codec.queueInputBuffer(i, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0); ex.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 5000)
            if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.outputFormat.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                chans = codec.outputFormat.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            } else if (o >= 0) {
                val sb = codec.getOutputBuffer(o)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val frames = sb.remaining() / chans
                if (n + frames > buf.size) buf = buf.copyOf(max(buf.size * 2, n + frames))
                for (k in 0 until frames) { var s = 0f; for (c in 0 until chans) s += sb.get(); buf[n++] = s / chans }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            }
        }
        codec.stop(); codec.release(); ex.release()
        if (n < rate / 10) return null
        val len = (n.toLong() * SR / rate).toInt()
        return FloatArray(len) {
            val x = it * rate.toDouble() / SR; val i = x.toInt(); val f = (x - i).toFloat()
            val a = buf[min(i, n - 1)]; val b = buf[min(i + 1, n - 1)]
            a + (b - a) * f
        }
    }

    // ---------------- beat analysis ----------------

    /**
     * This thread at real-time priority (SCHED_FIFO, like Android's own audio mixer at 3): no app, however busy, can
     * then take the processor from the sound. The engine runs as root, so it may.
     */
    private fun realtime(prio: Int) {
        // toybox chrt: -p <thread> <priority>
        try { Runtime.getRuntime().exec(arrayOf("/system/bin/chrt", "-f", "-p", "${android.os.Process.myTid()}", "$prio")).waitFor() } catch (_: Throwable) {}
    }

    private fun capture(rec: AudioRecord, d: Deck) {
        realtime(1)
        val buf = ShortArray(BLOCK * 2)
        var lowState = 0f; var prevLow = 0f; var prevAll = 0f
        val a = (1 - exp(-2 * PI * 150.0 / SR)).toFloat()
        while (running) {
            var got = 0
            while (got < buf.size && running) {
                val n = rec.read(buf, got, buf.size - got)
                if (n <= 0) { Thread.sleep(2); continue }
                got += n
            }
            System.arraycopy(buf, 0, d.ring, ((d.cap % RING) * 2).toInt(), buf.size)   // RING is a multiple of BLOCK
            var eLow = 0.0; var eAll = 0.0
            for (i in 0 until BLOCK) {
                val m = (buf[2 * i] + buf[2 * i + 1]) * 0.5f
                lowState += a * (m - lowState)
                eLow += (lowState * lowState).toDouble(); eAll += (m * m).toDouble()
            }
            val l = sqrt(eLow / BLOCK).toFloat(); val f = sqrt(eAll / BLOCK).toFloat()
            val k = (d.envBlocks % ENV).toInt()
            d.envLow[k] = max(0f, l - prevLow)
            d.envAll[k] = max(0f, l - prevLow) + 0.5f * max(0f, f - prevAll)
            d.rms[k] = f
            prevLow = l; prevAll = f
            d.envBlocks++
            d.cap += BLOCK
        }
    }

    /** Comb score and best phase (in blocks) of an envelope for a beat of pb blocks; phase to 1/8 block. */
    private fun comb(env: FloatArray, pb: Double, step: Double = 0.5): Pair<Double, Double> {
        val n = env.size
        var bestPh = 0.0; var bestS = -1.0
        var ph = 0.0
        while (ph < pb) {
            var s = 0.0; var t = ph; var c = 0
            while (t < n - 1) { val i = t.toInt(); val fr = t - i; s += env[i] * (1 - fr) + env[i + 1] * fr; t += pb; c++ }
            s /= max(1, c)
            if (s > bestS) { bestS = s; bestPh = ph }
            ph += step
        }
        if (step > 0.125) {
            // refine the phase around the winner at 1/8 block
            var p2 = bestPh - step
            while (p2 <= bestPh + step) {
                if (p2 >= 0) {
                    var s = 0.0; var t = p2; var c = 0
                    while (t < n - 1) { val i = t.toInt(); val fr = t - i; s += env[i] * (1 - fr) + env[i + 1] * fr; t += pb; c++ }
                    s /= max(1, c)
                    if (s > bestS) { bestS = s; bestPh = p2 }
                }
                p2 += 0.125
            }
        }
        return bestS to bestPh
    }

    private fun envelope(d: Deck, from: Long, to: Long): Pair<Long, FloatArray>? {
        // never before the first block captured (a deck just started has less history than asked for)
        val k0 = maxOf(from / BLOCK, d.envBlocks - ENV + 1, 0L)
        val k1 = min(to / BLOCK, d.envBlocks)
        val n = (k1 - k0).toInt()
        if (n < 300) return null
        return k0 to FloatArray(n) { d.envAll[((k0 + it) % ENV).toInt()] }
    }

    /**
     * Beat grid of a deck over capture frames [from, to): tempo within `span` BPM of the hint (the song's reference
     * tempo, checked against Deezer; only that octave, so a reggae one-drop isn't read at half time and its bars stay
     * 4 real beats long) or scanned 70-180 BPM, refined to 0.05 BPM; phase by comb sum; the downbeat is the beat of
     * four with the most bass onsets. preferNear favours the reading closest to the other song's tempo.
     */
    private fun analyze(d: Deck, from: Long, to: Long, hint: Double, preferNear: Double = 0.0, span: Double = 2.0): Grid? {
        val (k0, env) = envelope(d, from, to) ?: return null
        val n = env.size
        val low = FloatArray(n) { d.envLow[((k0 + it) % ENV).toInt()] }
        fun score(bpm: Double, s: Double): Double {
            var v = s
            if (hint > 0 && abs(bpm - hint) < 1.6) v *= 1.1
            if (preferNear > 0 && abs(ln(bpm / preferNear)) < 0.07) v *= 1.3
            return v
        }
        val coarse = ArrayList<Double>()
        if (hint > 0) { var b = hint - span; while (b <= hint + span) { coarse.add(b); b += 0.25 } }
        if (coarse.isEmpty()) { var b = 70.0; while (b <= 180.0) { coarse.add(b); b += 0.25 } }
        var bestBpm = 0.0; var bestScore = -1.0
        for (bpm in coarse) {
            val (s, _) = comb(env, 6000.0 / bpm)
            val v = score(bpm, s)
            if (v > bestScore) { bestScore = v; bestBpm = bpm }
        }
        // fine pass around the winner
        var fine = bestBpm; var fineS = -1.0; var finePh = 0.0
        var b = bestBpm - 0.3
        while (b <= bestBpm + 0.3) {
            val (s, ph) = comb(env, 6000.0 / b)
            if (s > fineS) { fineS = s; fine = b; finePh = ph }
            b += 0.05
        }
        val pb = 6000.0 / fine
        var bestJ = 0; var bestL = -1.0
        for (j in 0 until 4) {
            var s = 0.0; var t = finePh + j * pb
            while (t < n - 1) { s += low[t.toInt()]; t += 4 * pb }
            if (s > bestL) { bestL = s; bestJ = j }
        }
        return Grid(pb * BLOCK, (k0 + finePh + bestJ * pb) * BLOCK, fine, bestScore, finePh)
    }

    /** First capture frame after `since` where the deck has sound (the new song started), or null. */
    private fun soundSince(d: Deck, since: Long): Long? {
        var k = max(max(since, d.floor) / BLOCK, d.envBlocks - ENV + 1)
        while (k < d.envBlocks) { if (d.rms[(k % ENV).toInt()] > SILENT) return k * BLOCK; k++ }
        return null
    }

    /**
     * Beatmatch `to` onto `from`: both grids, a speed for `to` that puts it on `from`'s tempo, and a delay so one of
     * its downbeats lands on `from`'s next downbeat as heard (t0). The delay leaves room for the faster speed to eat
     * into the buffer during the mix.
     */
    private fun match(from: Deck, to: Deck, hintFrom: Double, hintTo: Double, limit: Double, sameRiddim: Boolean = false, phrase: Boolean = false,
                      keyFrom: String? = null, keyTo: String? = null) {
        // a deck's locked tempo beats the hint: the song's figure can change mid-mix (a late analysis), and a reggae
        // song re-read at 4/3 of its tempo puts the grid on the offbeat skank
        @Suppress("NAME_SHADOWING") var sameRiddim = sameRiddim
        val bpmFrom = if (from.beatFrames > 0) 60.0 * SR / from.beatFrames else hintFrom
        val bpmTo = if (to.beatFrames > 0) 60.0 * SR / to.beatFrames else hintTo
        val capF = from.cap; val capT = to.cap
        // where the new song's sound starts (its cue 1 is the first bar after it): up to 30 s back, Spotify can be slow
        val start = soundSince(to, capT - SR * 30) ?: run { out("nomatch silent"); return }
        if (capT - start < SR * 4) { out("nomatch short"); return }
        if (to.start0 < 0) to.start0 = start.toDouble()
        val gF = analyze(from, capF - SR * 14, capF, bpmFrom) ?: run { out("nomatch no-beat-from"); return }
        var gT = analyze(to, max(start + SR / 4, capT - SR * 14), capT, bpmTo, preferNear = gF.bpm) ?: run { out("nomatch no-beat-to"); return }
        // read 4:3 or 3:2 off the playing song: a listed tempo can hold the reading there (Furahia, listed ~134, read 134.7
        // after a 102 BPM song: a cut). Measured near the playing song's tempo too, and taken if it fits about as well
        run {
            val heardF = gF.bpm * from.rate.at(outClock) * (1 + from.corr)
            val q = gT.bpm / heardF
            if (!sameRiddim && listOf(4.0 / 3, 0.75, 1.5, 2.0 / 3).any { abs(ln(q / it)) < 0.04 }) {
                val w0 = max(start + SR / 4, capT - SR * 14)
                val base = analyze(to, w0, capT, gT.bpm, span = 0.5)
                val alt = analyze(to, w0, capT, heardF, span = 2.5)
                if (base != null && alt != null && alt.score >= base.score * 0.85) {
                    out("tempo ${to.name}: read ${"%.1f".format(alt.bpm)} near the playing song, not ${"%.1f".format(gT.bpm)} (fit ${"%.2f".format(alt.score / base.score)})")
                    gT = alt
                }
            }
        }
        // one riddim, one tempo, unless they read really apart (other recordings): a single song's reading wobbles by
        // 4 % (Mari-Wanna read 76.7, 79.6 and 83.1 on the 80 BPM Congo Man riddim), and at 3 % this sped the next song
        // up to a misreading and everything went out of sync
        if (sameRiddim && abs(ln(gT.bpm / gF.bpm)) > 0.06) {
            out("same riddim but ${"%.1f".format(gF.bpm)} and ${"%.1f".format(gT.bpm)} BPM: matched as two songs")
            sameRiddim = false
        }
        // the new song's speed so its tempo equals deck A's tempo AS HEARD (deck A may itself be running sped up or
        // slowed down since its own mix): A's beat in output frames is gF.beatFrames / A's speed
        val fromSpeed = from.rate.at(outClock) * (1 + from.corr)
        // > 1: the new song is slower and gets sped up. One riddim, one instrumental: their readings differ only by
        // measuring error (up to 3 %), and speeding up for that puts the drums out of step, so it just takes the same speed
        // (its set speed only, not the lock's passing nudge: copying that crept the tempo up 2 BPM over a riddim)
        val rate = if (sameRiddim) from.rate.at(outClock) else gT.beatFrames / gF.beatFrames * fromSpeed
        // The new song is never slowed, and the set's tempo is capped (limit: the fastest it may go now, 0 no cap). A
        // faster new song within the cap: the playing song is sped up to it first ("needup <speed for deck A>", see
        // "speed"), then matching again finds the two equal. Above the cap: no beatmatch.
        // within 0.7 % the two are one tempo: live recordings' readings wobble that much, and climbing for it crept a
        // rhumba set from 109 to 110.4 (the next song then read slower at the match); the lock takes up the rest
        if (rate < 0.993 && !sameRiddim) {
            val need = fromSpeed / rate
            if (need <= 1.04 && (limit <= 0 || gT.bpm <= limit)) { out("needup ${"%.5f".format(need)} ${"%.2f".format(gF.bpm * fromSpeed)} ${"%.2f".format(gT.bpm)}"); return }
        }
        // a new song up to 4 BPM slower is brought up to tempo at once, before it's heard; further apart, no beatmatch
        val close = sameRiddim || rate >= 0.993 && (ln(maxOf(rate, 1.0)) < 0.03 || gF.bpm * fromSpeed - gT.bpm <= 4.5)
        val r = if (close) maxOf(1.0, rate) else 1.0
        var matchedMsg = ""
        synchronized(lock) {
            val fromRate = from.rate.at(outClock)
            val posF = from.pos
            val barF = 4 * gF.beatFrames
            var dF = onBar(from, gF.downbeat, gF.beatFrames)
            // on a loop start, at least 9 s ahead (11 s often meant the loop after, a 30 s wait with the coming song held near
            // the end of its buffer): the coming song's bar one by the beat tracker (asked 2 s after the match,
            // answered in 2-8 s) can then still move it before it's heard
            val ahead = if (phrase) max(2 * gF.beatFrames, SR * 9.0 * fromRate) else 2 * gF.beatFrames
            while (dF < posF + ahead) dF += barF
            // on a loop start of the playing song: its cue 1 plus whole 8-bar loops, counted from the nearest bar so the
            // grid's small drift over the song can't shift it (the melody of each loop then meets the new song's first)
            if (phrase && from.cue1 >= 0) dF += Math.floorMod(-Math.round((dF - from.cue1) / barF), 8L) * barF
            val inOut = (dF - posF) / fromRate                       // output frames until that downbeat
            // The new song keeps a cushion of its own audio (up to 7 s of what its 8 s pre-roll buffered): played
            // faster than normal, from then on (tempo only goes up), it eats into the cushion instead of running into
            // the live stream and having to jump (3 % faster for 4 minutes uses ~7 s)
            val mixFrames = SR * 24.0
            val minLag = LAG + max(0.0, (r - 1) * mixFrames) + SR * 0.05
            val wantLag = max(minLag, min(SR * 7.0, (capT - start - SR / 2).toDouble()))
            val beatT = if (sameRiddim) gF.beatFrames else gT.beatFrames
            val barT = 4 * beatT
            // The new song comes in from its cue 1, the first bar of its instrumental: silent until the changeover, it
            // can wait at any point of its buffer. Only when that's gone from the buffer, one of its later loops' starts.
            // counted in the new song's own bars (as measured): the playing song's bar is a hair different even on one
            // riddim, and over a loop or two that came to 100-350 ms
            val barW = 4 * gT.beatFrames
            var c1 = gT.downbeat
            while (c1 - barW >= start - gT.beatFrames / 2) c1 -= barW
            while (c1 < start - gT.beatFrames / 2) c1 += barW
            // (a later loop start only has to be captured by the time it's heard, not now: capture runs on through the wait.
            // Asking it of what was captured already put a 31 s wait's song in at a bar inside a loop)
            val capAtBlend = capT + inOut
            var dT = c1
            while (dT - r * inOut < capT - RING + SR * 2 && dT + 8 * barW <= capAtBlend - minLag) dT += 8 * barW
            var inside = false
            if (dT - r * inOut < capT - RING + SR * 2 || dT > capAtBlend - minLag || dT - r * inOut > capT - LAG) {
                dT = gT.downbeat
                while (dT + barT - r * inOut <= capT - wantLag) dT += barT
                while (dT - r * inOut > capT - wantLag) dT -= barT
                while (dT - r * inOut < start && dT + barT - r * inOut <= capT - minLag) dT += barT
                c1 = dT; inside = true
            }
            to.cue1 = c1
            val how = if (inside) "from a bar inside a loop (no loop start fits the buffer)" else if (dT == c1) "from its first bar" else "from its loop ${Math.round((dT - c1) / barW) / 8 + 1}"
            out("entry ${to.name}: $how, onto ${if (phrase && from.cue1 >= 0) "a loop start" else "a bar"} of ${from.name}")
            val posT = dT - r * inOut
            if (posT < capT - RING + SR) { out("nomatch buffer"); return }
            to.pos = posT
            to.held = true
            to.rate.set(r); toRate = r
            to.corr = 0.0; to.corrT = 0.0; to.integ = 0.0
            from.beatFrames = gF.beatFrames; to.beatFrames = beatT
            t0 = outClock + inOut.toLong()
            barOut = barF / fromRate
            matchedMsg = ("matched ${"%.2f".format(gF.bpm * fromSpeed)} ${"%.2f".format(gT.bpm)} ${"%.4f".format(r)} ${((capT - posT) * 1000 / SR).toLong()} ${(inOut * 1000 / SR).toLong()}")
        }
        if (matchedMsg.isEmpty()) return
        val steps = tune(from, to, r, keyFrom, keyTo)
        // the set hears whether the blend was placed on the drums (last word 1) or not yet (0): unplaced between two
        // riddims it blends short, so a clash is brief
        // The drums placed now, or within the next 8 s as the new song's drums come in (its silence before it starts is
        // what's buffered at first), before the set hears the match: an unplaced blend between two riddims goes short, and
        // deciding that at once made 4-bar blends of songs whose drums could be read a second later. Then on until just
        // before the blend. (The mix is set only after this line is out: until then mixTo is still empty, and a check for
        // it alone gave up at once, with 27 s left to read the drums in.)
        val same = sameRiddim; val msg = matchedMsg
        Thread {
            var aligned = close && alignDrums(from, to, same)
            if (close && !aligned) {
                val until = min(t0 - SR * 2, outClock + SR * 8L)
                while (running && t0 > 0 && outClock < until && !aligned) { Thread.sleep(1000); aligned = alignDrums(from, to, same) }
            }
            out("$msg ${if (aligned || !close) 1 else 0} $steps")
            if (close && !aligned) {
                var done = false
                while (running && t0 > 0 && (mixTo == null || mixTo === to) && outClock < t0 - SR) {
                    Thread.sleep(2000)
                    if (outClock < t0 - SR && alignDrums(from, to, same)) { done = true; break }
                }
                if (!done) out("aligned: couldn't read the drums before the blend")
            }
        }.start()
        // how busy each groove is where they meet (hits per beat over the last 8 s), to learn how far apart they can be
        val bF = busy(from, from.cap - SR * 8, from.cap, gF.beatFrames)
        val bT = busy(to, max(start, capT - SR * 8), capT, gT.beatFrames)
        if (bF != null && bT != null) out("groove ${"%.2f".format(bF)} ${"%.2f".format(bT)} hits a beat")
    }

    /** Hits a beat over a stretch of a deck: local peaks of its onsets that stand clear of the stretch's level. */
    private fun busy(d: Deck, from: Long, to: Long, beatFrames: Double): Double? {
        val (_, env) = envelope(d, from, to) ?: return null
        if (beatFrames <= 0) return null
        val mean = env.average()
        if (mean <= 0) return null
        var hits = 0
        for (i in 1 until env.size - 1) if (env[i] > mean * 1.5 && env[i] > env[i - 1] && env[i] >= env[i + 1]) hits++
        return hits / (env.size * BLOCK / beatFrames)
    }

    /**
     * The placement above trusts two beat grids; the lock can only close what they miss slowly, and a blend is heard from
     * its first bar. So while the new song is still silent, its coming drums (it has seconds of them buffered) are laid
     * over the outgoing song's last ones, whole bars earlier, and it's moved straight onto them.
     */
    /** True when it settled the placement (moved or found it right); false when it couldn't read the drums yet. */
    private fun alignDrums(from: Deck, to: Deck, sameRiddim: Boolean = false): Boolean {
        val r = to.rate.at(outClock)
        // whole bars ahead in the new song, few enough that the playing song's part of the comparison is still in its
        // onsets (30 s are kept): a song that came in after a long wait plays ~38 s behind its capture, and with the new one
        // compared 35 s ahead every reading of its drums fell outside them ("couldn't read the drums", blends 256 ms apart)
        val lagA = (from.cap - from.pos) / (from.rate.at(outClock) * (1 + from.corr))
        val lagB = (to.cap - to.pos) / r
        // (the playing song far behind its capture: the new song's earlier bars instead, its drums repeat bar to bar; its own
        // part of the comparison must lie in its kept onsets too)
        val bars = floor(min(lagB - SR * 1.2, lagB - lagA + SR * 20.0) / barOut)
        if (bars * barOut < lagB - lagA - SR * 8.0) return false
        lockNarrow = false
        var e = drumOffset(from, to, barOut / 8, bars * barOut) ?: return false
        val near = lastBest; val nearPeak = lastPeak
        // the cue rule: the new song's bar has to start on the playing song's bar, not only its beat. A wrong "beat one"
        // (a one-drop's kick sits on 3) lines the drums up a beat or two off the melody; a whole-beat shift that agrees
        // clearly better (15 %) puts it right
        val beat = barOut / 4
        val wide = drumOffset(from, to, beat * 2.5, bars * barOut)
        var barShift = 0.0
        if (wide != null && abs(wide - e) > beat * 0.75 && lastBest > near * 1.15) {
            out("aligned: moved ${Math.round((wide - e) / beat)} beat(s) onto the bar (agreement ${"%.2f".format(lastBest / near)}x)")
            barShift = (wide - e) * r
            e = wide
        } else lastPeak = nearPeak
        // between two riddims a big gap is their patterns disagreeing, not a late beat (moves of 116 and 329 ms each
        // started near 280 ms apart); on one riddim it's the same instrumental, so a gap up to half a beat is real
        // a big move only on a clear reading: on rhumba a clear 222 ms gap was real (it started 200 ms apart), between two
        // riddims muddy readings of 116 and 329 ms were wrong
        if (!sameRiddim && abs(e) > SR * 0.06 && lastPeak < 1.3) {
            out("aligned: ${(e * 1000 / SR).toInt()} ms left alone (unclear, ${"%.2f".format(lastPeak)})"); return true
        }
        synchronized(lock) {
            val moved = to.pos + e * r
            if (outClock < t0 && to.held && moved < to.cap - LAG) {
                to.pos = moved
                lockNarrow = true
                // its bar one was a beat or two off: its own loops count from the corrected one too (otherwise, once it's
                // the playing song, the next song is aimed that far off its melody)
                if (to.cue1 >= 0) to.cue1 += barShift
                out("aligned ${(e * 1000 / SR).toInt()} ms before the blend (clarity ${"%.2f".format(lastPeak)})")
            }
        }
        return true
    }

    /**
     * Phase lock during blends: twice a second, find where each deck's latest beat falls as heard (its onsets over the
     * last 4 s at its own tempo) and nudge the incoming deck's speed so its beats sit on the outgoing deck's. On the
     * beat, not the bar (the bar was placed when the songs were matched; a 6 s guess at "which beat is one" could be
     * a beat off and shove the speed); the median of the last three readings, so one stray hit moves nothing; within
     * 4 ms the phase is left alone and only the slow term keeps learning the last bit of tempo difference.
     */
    private fun phaseLock() {
        while (running) try {
            phaseLockOnce()
        } catch (e: Throwable) {
            out("error lock: $e")                                // a measurement must never stop the set
        }
    }

    private val lockErrs = ArrayDeque<Double>()
    @Volatile private var lastPeak = 0.0              // how clearly drumOffset's best offset stood out (best / average)
    @Volatile private var lastBest = 0.0              // drumOffset's best agreement score
    @Volatile private var lockNarrow = false          // the blend was placed on the drums: the lock looks only near there

    private val lockSeen = ArrayList<Double>()
    private var lockFlips = 0; private var lockLastSign = 0      // how often the reading swapped side (two drums near-equal)
    private var oldFlips = 0; private var oldLastSign = 0        // the same for the raw-onset reading (for comparison)
    private var lockRaw = 0                                       // readings where the folded beat was unclear and the raw one was used
    private var lockMisreads = 0
    private const val LOCK_SETTLE = 6                 // readings (3 s) for the two beats to come together

    private fun phaseLockOnce() {
        Thread.sleep(500)
        val from = mixFrom; val to = mixTo
        val now = outClock
        if (from == null || to == null || now < lockFrom || now > lockUntil || from.beatFrames <= 0 || to.beatFrames <= 0) {
            lockErrs.clear()
            // how close the two songs' beats were over the blend, for the log
            if (lockSeen.size > LOCK_SETTLE) {
                val first = lockSeen.take(LOCK_SETTLE).maxOrNull() ?: 0.0
                val v = lockSeen.drop(LOCK_SETTLE).sorted()
                out("lock ${v[v.size / 2].toInt()} ms typical, ${v[v.size * 9 / 10].toInt()} ms at 90 %, ${v.last().toInt()} ms worst, ${first.toInt()} ms at the start, $lockMisreads unreadable, ${v.size} readings, $lockFlips side swaps (raw onsets: $oldFlips), $lockRaw raw readings used")
            }
            lockSeen.clear(); lockMisreads = 0; lockFlips = 0; lockLastSign = 0; oldFlips = 0; oldLastSign = 0; lockRaw = 0
            from?.let { synchronized(lock) { it.corrT = 0.0 } }
            return
        }
        val beatOut = from.beatFrames / from.rate.at(now)
        // up to half a beat while they come together, then only around where they are: they can't jump to another drum
        // a half beat while they come together, unless the alignment already put them together: then only near there
        // from the start (the half-beat search caught a rhumba's offbeat guitar and pushed a good start ~200 ms off)
        // (never past 120 ms: half a beat at 72 BPM is 400 ms, room to catch another drum)
        val span = min(beatOut * (if (lockSeen.size < LOCK_SETTLE && !lockNarrow) 0.5 else 0.15), SR * 0.12)
        val raw = drumOffset(from, to, span)?.also { o ->
            val so = if (o > SR * 0.006) 1 else if (o < -SR * 0.006) -1 else 0
            if (so != 0) { if (oldLastSign != 0 && so != oldLastSign) oldFlips++; oldLastSign = so }
        }
        // the folded beat when it's clear; otherwise the raw reading (alone, the folded one was unclear 134 times in
        // 167 on Jabula and the lock hardly moved: 26 ms typical)
        val folded = beatOffset(from, to, span, beatOut)
        if (folded == null && raw != null) lockRaw++
        val e = folded ?: raw
        if (e == null) { lockMisreads++; return }
        lockErrs.addLast(e); while (lockErrs.size > 3) lockErrs.removeFirst()
        val em = lockErrs.sorted()[lockErrs.size / 2]
        lockSeen.add(abs(em) * 1000.0 / SR)
        val sg = if (em > SR * 0.006) 1 else if (em < -SR * 0.006) -1 else 0
        if (sg != 0) { if (lockLastSign != 0 && sg != lockLastSign) lockFlips++; lockLastSign = sg }
        val en = (em / beatOut).coerceIn(-0.5, 0.5)              // > 0: the new song's beat is late
        val tight = abs(em) < SR * 0.004
        synchronized(lock) {
            // the lasting part (a real tempo gap: two recordings of one riddim ~1 % apart) learnt up to 1.2 %, within ~15 s
            // (0.004 with a 0.07 quick term was no better: 8-15 side swaps a blend, 33 ms typical against 26)
            to.integ = (to.integ + 0.006 * en).coerceIn(-0.012, 0.012)
            // far apart they're brought together in seconds, not over the whole blend
            val far = abs(em) > SR * 0.03
            // the catching-up is done by the quieter song: the new one while it rises, the old one once it fades. While
            // that one is low (under half) it can move fast unheard; with both loud only gently (0.3 %): up to 1 % on the
            // song carrying the mix was felt as it being nudged (Talk to You)
            val gIn = sin(to.x.at(now) * PI / 2); val gOut = sin(from.x.at(now) * PI / 2)
            val hidden = minOf(gIn, gOut) < 0.5
            // (while one is low, as before build 382: 0.25 and 1.5 % there chased the quiet song's rough first readings
            // and pulled starts aligned within 5 ms out to 50-75 ms)
            val k = if (hidden) (if (far) 0.20 else 0.10) else 0.06
            val cap = if (hidden) (if (far) 0.01 else 0.006) else 0.003
            val quick = (if (tight) 0.0 else k * en).coerceIn(-cap, cap)
            if (gIn <= gOut) { to.corrT = quick + to.integ; from.corrT = 0.0 }
            else { to.corrT = to.integ; from.corrT = -quick }
        }
    }

    /**
     * Every 2 s, for each deck with sound: its beat grid over the last 8 s and when its next downbeat will be heard,
     * so the screensaver's thin hands point up exactly on the real downbeats (two hands moving together = beats
     * together).
     */
    private fun beatReport() {
        while (running) {
            Thread.sleep(2000)
            for (d in decks) try {
                val cap = d.cap
                features(d)
                if (d.start0 < 0 && d.floor / BLOCK > d.envBlocks - ENV + 1) soundSince(d, d.floor)?.let { d.start0 = it.toDouble() }
                if (d.level < 0.01 && d.x.at(outClock) <= 0.0 && !d.cueing) continue
                // the tempo is measured once (around the song's reference BPM) and then locked: later readings only
                // nudge it (within 0.5 BPM, smoothed), so the hub doesn't wander and the hands keep a steady bar
                val had = d.beatFrames
                val locked = had > 0
                val known = if (locked) 60.0 * SR / had else d.hint
                if (known <= 0 && System.currentTimeMillis() - d.lastScan < 8000) continue
                if (known <= 0) d.lastScan = System.currentTimeMillis()
                val g = analyze(d, cap - SR * 8, cap, known, span = if (locked) 0.5 else 2.0) ?: continue
                // a hint or a match can land during the measuring (over a second here): this reading is then of the old
                // state, and averaged with a cleared tempo it would stick at 6.7 times the real one
                if (d.beatFrames != had) continue
                d.beatFrames = if (locked) had * 0.85 + g.beatFrames * 0.15 else g.beatFrames
                val now = outClock
                val rate = d.rate.at(now) * (1 + d.corr)
                val bar = 4 * g.beatFrames
                var db = onBar(d, g.downbeat, g.beatFrames)
                while (db < d.pos) db += bar
                // in the engine's own time (when it's written): drops and mixes are timed on it; the screens add
                // the output delay ("latency") to show the hands as heard
                val ms = ((db - d.pos) / rate * 1000 / SR).toLong()
                // cue 1 of a song that started on its own (the first of a set): its first bar after the sound starts
                if (d.cue1 == -1.0 && locked) {
                    // (its sound start not seen, e.g. it came in during a silence: from a downbeat all the same, the sections
                    // then say where its loops start)
                    d.cue1 = if (d.start0 < 0) onBar(d, g.downbeat, g.beatFrames) else firstBar(d.start0, onBar(d, g.downbeat, g.beatFrames), g.beatFrames)
                }
                // ms to its next loop start, so the set can put a changeover there (-1: not known)
                val toLoop = if (d.cue1 >= 0) ((db - d.pos + Math.floorMod(-Math.round((db - d.cue1) / bar), 8L) * bar) / rate * 1000 / SR).toLong() else -1L
                out("beat ${d.name} ${"%.2f".format(60.0 * SR / d.beatFrames * rate)} $ms ${((d.cap - d.pos) * 1000 / SR).toLong()} $toLoop")
                // the song playing: are its loops counted from where its sections really change?
                if (d.x.at(now) >= 0.95 && !d.cueing && d.cue1 >= 0 && System.currentTimeMillis() - d.phraseAt > 16_000) {
                    d.phraseAt = System.currentTimeMillis(); phrase(d)
                }
                // the drums dropping out while the music plays on (a breakdown): the set may whisper over it
                val nb = d.envBlocks
                if (d.x.at(now) >= 0.95 && !d.cueing && nb > 1800 && System.currentTimeMillis() - d.lastBreak > 30_000) {
                    fun mean(a: FloatArray, k0: Long, k1: Long): Double { var s = 0.0; for (k in k0 until k1) s += a[(k % ENV).toInt()]; return s / (k1 - k0) }
                    val lowNow = mean(d.envLow, nb - 200, nb); val lowWas = mean(d.envLow, nb - 1800, nb - 300)
                    val allNow = mean(d.rms, nb - 200, nb); val allWas = mean(d.rms, nb - 1800, nb - 300)
                    if (lowWas > 0 && allWas > 0 && lowNow < lowWas * 0.35 && allNow > allWas * 0.45) {
                        d.lastBreak = System.currentTimeMillis()
                        out("breakdown ${d.name}")
                    }
                }
            } catch (e: Throwable) {
                out("error beat ${d.name}: $e")                 // a measurement must never stop the set
            }
        }
    }

    /** Output clock at which the deck's next downbeat (by its beat grid over the last 6 s) is heard. */
    private fun heardDownbeat(d: Deck): Double? {
        val cap = d.cap
        val g = analyze(d, cap - SR * 6, cap, 60.0 * SR / d.beatFrames, span = 0.5) ?: return null
        val bar = 4 * g.beatFrames
        var db = g.downbeat
        while (db < d.pos) db += bar
        val rate = d.rate.at(outClock) * (1 + d.corr)
        return outClock + (db - d.pos) / rate
    }

    /**
     * How late the incoming deck's drums are against the outgoing deck's, as heard (frames; > 0: late; null: nothing to
     * go by). The two songs' onsets over the coming 8 s are laid over each other at every offset within `span`, and the
     * offset where they agree most wins. Each song's own beat isn't needed, so syncopated drums (dancehall's 3-3-2, log
     * drums) can't be taken for another beat. ahead: whole bars further on in the incoming song (frames), to judge its
     * drums before they're heard.
     */
    /** A deck's low-band onset strength at a song frame (between the 10 ms steps), 0 outside what's kept. */
    private fun onsetAt(d: Deck, frame: Double): Float {
        val k = frame / BLOCK; val i = k.toLong()
        if (i < 0 || i <= d.envBlocks - ENV || i + 1 >= d.envBlocks) return 0f
        val f = (k - i).toFloat()
        val at = (i % ENV).toInt(); val nx = ((i + 1) % ENV).toInt()
        return d.envLow[at] * (1 - f) + d.envLow[nx] * f
    }

    /**
     * How far the new song's beat sits behind the playing one's (output frames, > 0 late), from the last 8 s of both
     * folded onto one beat: what hits on every beat (the kick) piles up in one place, what moves from bar to bar (an
     * Amapiano log drum, a busy shaker) spreads out. Matching the raw onsets instead hopped between two near-equal
     * matches when the two songs' log drums disagreed (40-56 "side swaps" a blend). Within +-span; null when unclear.
     */
    private fun beatOffset(from: Deck, to: Deck, span: Double, beatOut: Double): Double? {
        if (beatOut < SR * 0.2) return null
        val rF = from.rate.at(outClock) * (1 + from.corr); val rT = to.rate.at(outClock) * (1 + to.corr)
        val posF = from.pos; val posT = to.pos
        val end = min((from.cap - posF) / rF, (to.cap - posT) / rT)
        if (end < SR) return null
        if ((from.cap - posF) / rF - end + SR * 8 > ENV * BLOCK.toDouble() - SR) return null
        val bins = 64
        val pa = DoubleArray(bins); val pb = DoubleArray(bins)
        val step = BLOCK / 2.0
        val n = (SR * 8 / step).toInt()
        for (i in 0 until n) {
            val t = end - (n - i) * step
            val b = (((t % beatOut) + beatOut) % beatOut / beatOut * bins).toInt().coerceIn(0, bins - 1)
            pa[b] += onsetAt(from, posF + rF * t).toDouble(); pb[b] += onsetAt(to, posT + rT * t).toDouble()
        }
        val ma = pa.average(); val mb = pb.average()
        if (ma <= 0 || mb <= 0) return null
        for (b in 0 until bins) { pa[b] -= ma; pb[b] -= mb }
        val na = sqrt(pa.sumOf { it * it }); val nb = sqrt(pb.sumOf { it * it })
        if (na <= 0 || nb <= 0) return null
        // the correlation round the whole beat (circular), best taken within the span
        val r = DoubleArray(bins) { lag -> var s = 0.0; for (b in 0 until bins) s += pa[b] * pb[(b + lag) % bins]; s / (na * nb) }
        fun at(lag: Int) = r[((lag % bins) + bins) % bins]
        val w = ((span / beatOut) * bins).toInt().coerceIn(1, bins / 2)
        val best = (-w..w).maxByOrNull { at(it) } ?: return null
        if (at(best) < 0.15) return null                                         // the two beats don't look alike
        val l = at(best - 1); val c = at(best); val rr = at(best + 1)
        val bend = l - 2 * c + rr
        val fine = if (bend < 0) ((l - rr) / (2 * bend)).coerceIn(-0.5, 0.5) else 0.0
        return (best + fine) * beatOut / bins
    }

    private fun drumOffset(from: Deck, to: Deck, span: Double, ahead: Double = 0.0): Double? {
        val rF = from.rate.at(outClock) * (1 + from.corr); val rT = to.rate.at(outClock) * (1 + to.corr)
        val posF = from.pos; val posT = to.pos
        val end = min((from.cap - posF) / rF, (to.cap - posT) / rT - ahead)
        if (end < SR) return null
        // (the playing song's part must lie in its last 30 s of onsets: the window ends at `end` and is 8 s long)
        if ((from.cap - posF) / rF - end + SR * 8 > ENV * BLOCK.toDouble() - SR) return null
        val n = (SR * 8 / BLOCK).toInt()
        fun onset(d: Deck, frame: Double) = onsetAt(d, frame)
        val times = DoubleArray(n) { end - (n - it) * BLOCK.toDouble() }
        val a = FloatArray(n) { onset(from, posF + rF * times[it]) }
        val meanA = a.average()
        if (meanA <= 0) return null
        val steps = (span / (BLOCK / 2)).toInt()
        val score = DoubleArray(2 * steps + 1) { j ->
            val lag = (j - steps) * (BLOCK / 2).toDouble()
            var s = 0.0
            for (i in 0 until n) s += a[i] * onset(to, posT + rT * (times[i] + lag + ahead))
            s
        }
        val best = score.indices.maxByOrNull { score[it] } ?: return null
        val mean = score.average()
        if (mean <= 0 || score[best] < mean * 1.05) return null
        lastPeak = score[best] / mean
        lastBest = score[best]
        // between the 5 ms steps: the top of the curve through the best one and its neighbours
        val l = score.getOrElse(best - 1) { score[best] }; val r = score.getOrElse(best + 1) { score[best] }
        val bend = l - 2 * score[best] + r
        val fine = if (bend < 0) (l - r) / (2 * bend) else 0.0
        return (best - steps + fine) * (BLOCK / 2)
    }

    // ---------------- bar one by the beat tracker ----------------

    /**
     * A downbeat of the deck's grid moved by whole beats onto the bar the Space's beat tracker (Beat This!, CPJKU) found,
     * when it found one: our own guess at "which beat is one" (the beat with the most bass) can be a beat or two off on a
     * one-drop. Only whole beats: the grid's own phase is finer than the tracker's 20 ms.
     */
    private fun onBar(d: Deck, f: Double, beat: Double): Double {
        if (d.dbRef < 0 || beat <= 0) return f
        val bar = 4 * beat
        val diff = ((d.dbRef - f) % bar + bar) % bar
        val k = Math.floorMod(Math.round(diff / beat).toInt(), 4)
        return f + (if (k == 3) -beat else k * beat)
    }

    /** The first bar line on a grid (a downbeat `phase`) at or after a song's sound starts (half a beat of pickup allowed). */
    private fun firstBar(start: Double, phase: Double, beat: Double): Double {
        val bar = 4 * beat; val lo = start - beat / 2
        return phase - floor((phase - lo) / bar) * bar
    }

    /**
     * The beat tracker's bar one for a deck. The song coming in, still silent before its blend: moved by whole beats so
     * its real bar one (not our guess, a beat or two off on most Genge) is what meets the playing song's loop start, the
     * drums staying where the alignment put them. Any other: its loops counted again from its first bar on those bars.
     */
    private fun regrid(d: Deck, f: Double, period: Int = 4) {
        synchronized(lock) {
            if (period == 4) d.dbRef = f
            if (d.cue1 < 0 || d.beatFrames <= 0) return
            val beat = d.beatFrames
            // a tracker reading 2 beats a bar only says bar one is on one of its downbeats: a guess between two of them is a
            // beat off for sure (moved one beat), one on them may be right or two off (left)
            fun snap(x: Double): Double = if (period == 4) onBar(d, x, beat) else {
                val diff = ((f - x) % (2 * beat) + 2 * beat) % (2 * beat)
                if (Math.floorMod(Math.round(diff / beat).toInt(), 2) == 1) x + beat else x
            }
            if (d === mixTo && d.held && t0 > outClock + SR / 2) {
                var c = snap(d.cue1)
                if (d.start0 >= 0 && c < d.start0 - beat / 2) c += 4 * beat
                val shift = c - d.cue1
                if (abs(shift) < beat / 2) out("grid ${d.name}: the beat tracker agrees on bar one of the song coming in")
                else if (d.pos + shift >= d.cap - LAG || d.pos + shift < d.cap - RING + SR) out("grid ${d.name}: bar one is ${Math.round(shift / beat)} beat(s) off, but the buffer can't take the move")
                else {
                    d.pos += shift; d.cue1 = c
                    out("grid ${d.name}: the song coming in moved ${Math.round(shift / beat)} beat(s) so its bar one meets the loop start (${(t0 - outClock) * 1000 / SR} ms before the blend)")
                }
                // its drums couldn't be read against the playing song's (a blend that started 256 ms apart): its beats put on
                // the playing song's, both as the beat tracker found them
                val a = mixFrom
                if (!lockNarrow && a != null && a.dbRef >= 0 && a.beatFrames > 0) {
                    val dt = (t0 - outClock).toDouble()
                    val rA = a.rate.at(outClock) * (1 + a.corr); val rB = d.rate.at(outClock)
                    val bo = a.beatFrames / rA
                    val pA = ((a.pos + dt * rA - a.dbRef) % a.beatFrames + a.beatFrames) % a.beatFrames / rA
                    val pB = ((d.pos + dt * rB - f) % beat + beat) % beat / rB
                    var e = pB - pA
                    while (e > bo / 2) e -= bo
                    while (e < -bo / 2) e += bo
                    if (abs(e) > SR * 0.008 && d.pos - e * rB < d.cap - LAG) {
                        d.pos -= e * rB; lockNarrow = true
                        out("grid ${d.name}: drums unread, the song coming in put on the beat tracker's beats (${(e * 1000 / SR).toInt()} ms)")
                    } else if (abs(e) <= SR * 0.008) { lockNarrow = true; out("grid ${d.name}: drums unread, but on the beat tracker's beats already") }
                }
                return
            }
            if (t0 > 0 && d === mixFrom) return                  // its changeover is already placed on its loops
            val c = if (period == 4 && d.start0 >= 0) firstBar(d.start0, f, beat) + d.phraseBars * 4 * beat else snap(d.cue1)
            if (abs(c - d.cue1) > beat / 2) out("grid ${d.name}: loops now from bar one by the beat tracker (${Math.round((c - d.cue1) / beat)} beat(s))")
            else out("grid ${d.name}: the beat tracker agrees on bar one")
            d.cue1 = c
        }
    }

    /**
     * Clips of a deck's song for the Space's beat tracker, on 127.0.0.1:8767 (local only): "<a|b> <seconds>" gets back
     * "<capture frame of its first sample> <samples>", then the samples, 16 kHz mono 16-bit.
     */
    private fun clipServer() {
        val ss = try {
            java.net.ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress("127.0.0.1", 8767), 2) }
        } catch (e: Throwable) { out("note: no clips ($e)"); return }
        while (running) try {
            ss.accept().use { s ->
                s.soTimeout = 5000
                val req = BufferedReader(InputStreamReader(s.getInputStream())).readLine()?.trim()?.split(" ") ?: return@use
                val d = decks.firstOrNull { it.name == req.getOrNull(0) } ?: return@use
                val sec = (req.getOrNull(1)?.toIntOrNull() ?: 30).coerceIn(4, 36)
                val cap = d.cap
                val from = maxOf(cap - sec.toLong() * SR, d.floor, cap - RING + SR * 2) / 3 * 3
                val n = max(0L, (cap - from) / 3).toInt()
                val b = ByteArray(n * 2)
                for (i in 0 until n) {
                    var acc = 0
                    for (j in 0 until 3) { val k = ((((from + 3 * i + j) % RING) + RING) % RING * 2).toInt(); acc += d.ring[k] + d.ring[k + 1] }
                    val v = (acc / 6).coerceIn(-32768, 32767)
                    b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte()
                }
                val o = java.io.BufferedOutputStream(s.getOutputStream(), 65536)
                o.write("$from $n\n".toByteArray()); o.write(b); o.flush()
            }
        } catch (_: Throwable) {}
        try { ss.close() } catch (_: Throwable) {}
    }

    // ---------------- keys: the new song kept in tune (AutoDJ's harmonic mixing) ----------------

    private val keyRe = Regex("(1[0-2]|[1-9])[AB]")
    private val CAM_MAJ = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)    // Camelot number by tonic, C, C# ... B
    private val CAM_MIN = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

    /** A Camelot key moved by whole semitones (a song sped up a semitone is heard a key up). */
    private fun shiftKey(code: String, semis: Int): String? {
        val n = code.dropLast(1).toIntOrNull() ?: return null
        val tab = if (code.last() == 'A') CAM_MIN else CAM_MAJ
        val tonic = tab.indexOf(n).takeIf { it >= 0 } ?: return null
        return "${tab[Math.floorMod(tonic + semis, 12)]}${code.last()}"
    }

    /** Steps between two keys on the Camelot wheel (as DjMusic.keySteps): 0 same, 1 neighbour or relative, 2, 3 or more. */
    private fun keySteps(a: String, b: String): Int {
        val na = a.dropLast(1).toIntOrNull() ?: return 3; val nb = b.dropLast(1).toIntOrNull() ?: return 3
        val d = abs(na - nb).let { min(it, 12 - it) }
        return if (a.last() == b.last()) d else d + 1
    }

    /**
     * Sped up without key lock a song's pitch rises with it (3 % is half a semitone), and two songs in one key then
     * sound out of tune with each other however well the drums sit. The new song takes the pitch (resampled with its
     * speed, or key-locked at its own) that sits best with the playing song's as heard: in tune first (up to 12 cents
     * isn't heard), then the closest keys on the Camelot wheel; key lock only when it helps (it costs a little sound).
     * Returns the keys' steps apart as heard (-1: keys not known).
     */
    private fun tune(from: Deck, to: Deck, r: Double, kF: String?, kT: String?): Int {
        val rF = from.rate.at(outClock)
        val pF = if (from.pitchLock || abs(rF - 1) > KEY_LOCK_FROM) 1.0 else rF
        val auto = abs(r - 1) > KEY_LOCK_FROM                      // locked anyway at that speed
        var best = Double.MAX_VALUE; var lockIt = false; var steps = -1; var heard = 0.0
        for (lk in listOf(false, true)) {
            if (lk && auto) continue
            val pT = if (lk || auto) 1.0 else r
            val s = 12 * ln(pT / pF) / ln(2.0)
            val semis = Math.round(s).toInt()
            val st = if (kF != null && kT != null) shiftKey(kT, semis)?.let { keySteps(kF, it) } ?: -1 else -1
            val cost = max(0.0, abs(s - semis) - 0.12) * 5 + (when (st) { -1, 0 -> 0.0; 1 -> 0.15; 2 -> 0.5; else -> 1.0 }) + (if (lk) 0.15 else 0.0)
            if (cost < best) { best = cost; lockIt = lk; steps = st; heard = s }
        }
        to.pitchLock = lockIt
        out("pitch ${to.name} ${"%+.2f".format(heard)} semitones from ${from.name}${if (lockIt) " (key-locked at its own pitch)" else ""}, keys ${kF ?: "?"} ${kT ?: "?"}${if (steps >= 0) ", $steps apart as heard" else ""}")
        return steps
    }

    // ---------------- sections: where a song's loops really start (all-in-one's structure, on the TV) ----------------

    private const val FEAT_N = 4096                    // 85 ms window
    private const val FEAT_HOP = 3840                  // every 80 ms
    private const val FEAT_DIM = 15                    // 12 pitch classes, then low / mid / high band levels
    private const val FEAT_MAX = 7500                  // 10 minutes
    private val featWin = DoubleArray(FEAT_N) { 0.5 - 0.5 * Math.cos(2 * PI * it / FEAT_N) }
    private val featPc = IntArray(FEAT_N / 2) { b ->
        val f = b * SR.toDouble() / FEAT_N
        if (f < 60 || f > 2100) -1 else Math.floorMod(Math.round(12 * ln(f / 440.0) / ln(2.0)).toInt() + 69, 12)
    }
    private val fftCos = DoubleArray(FEAT_N / 2) { Math.cos(2 * PI * it / FEAT_N) }
    private val fftSin = DoubleArray(FEAT_N / 2) { -Math.sin(2 * PI * it / FEAT_N) }
    private val fre = DoubleArray(FEAT_N); private val fim = DoubleArray(FEAT_N)

    /** In-place radix-2 FFT of fre / fim (FEAT_N points; the beat report's thread only). */
    private fun fft() {
        val n = FEAT_N
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = fre[i]; fre[i] = fre[j]; fre[j] = t; t = fim[i]; fim[i] = fim[j]; fim[j] = t }
        }
        var len = 2
        while (len <= n) {
            val step = n / len; val half = len / 2
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val wr = fftCos[k * step]; val wi = fftSin[k * step]
                    val a = i + k; val b = a + half
                    val xr = fre[b] * wr - fim[b] * wi; val xi = fre[b] * wi + fim[b] * wr
                    fre[b] = fre[a] - xr; fim[b] = fim[a] - xi
                    fre[a] += xr; fim[a] += xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** The deck's sound since the last call, every 80 ms: how much of each pitch class, and its low / mid / high levels. */
    private fun features(d: Deck) {
        val cap = d.cap
        if (d.featNext < cap - RING + FEAT_N) {                       // fell behind the ring (a long stall): left blank
            val skip = ((cap - RING + FEAT_N - d.featNext) / FEAT_HOP + 1).toInt()
            d.featN = min(FEAT_MAX, d.featN + skip); d.featNext += skip.toLong() * FEAT_HOP
        }
        while (d.featNext + FEAT_N <= cap && d.featN < FEAT_MAX) {
            var idx = ((((d.featNext % RING) + RING) % RING) * 2).toInt()
            for (k in 0 until FEAT_N) {
                fre[k] = (d.ring[idx] + d.ring[idx + 1]) * featWin[k]; fim[k] = 0.0
                idx += 2; if (idx >= RING * 2) idx = 0
            }
            fft()
            val o = d.featN * FEAT_DIM
            for (q in 0 until FEAT_DIM) d.feat[o + q] = 0f
            var lo = 0.0; var mi = 0.0; var hi = 0.0; var cs = 0.0
            for (b in 1 until FEAT_N / 2) {
                val p = fre[b] * fre[b] + fim[b] * fim[b]
                val f = b * SR.toDouble() / FEAT_N
                if (f < 200) lo += p else if (f < 2500) mi += p else if (f < 11000) hi += p
                val pc = featPc[b]
                if (pc >= 0) { val m = sqrt(p); d.feat[o + pc] += m.toFloat(); cs += m }
            }
            if (cs > 0) for (q in 0 until 12) d.feat[o + q] = (d.feat[o + q] / cs).toFloat()
            d.feat[o + 12] = Math.log10(lo + 1).toFloat(); d.feat[o + 13] = Math.log10(mi + 1).toFloat(); d.feat[o + 14] = Math.log10(hi + 1).toFloat()
            d.featN++; d.featNext += FEAT_HOP
        }
    }

    /**
     * Where the playing song's sections really change: each bar's sound (pitch classes and band levels) compared with
     * every other bar's, and the change at each bar from the four before to the four after (Foote's checkerboard over the
     * similarity matrix). Sections change on loop starts, so if they keep changing on another bar of the 8-bar loops
     * counted from cue 1 (an intro with a 2-bar pickup puts every loop start 2 bars off the melody), seen twice running,
     * the loops count from there instead.
     */
    private fun phrase(d: Deck) {
        val beat = d.beatFrames; val c1 = d.cue1
        // once a song: further on, the grid's small tempo error smears the bars and the reading wandered (bar 5, then 5
        // again, then 8 in three minutes)
        if (beat <= 0 || c1 < d.featFrom || d.phraseDone) return
        val bar = 4 * beat
        val nb = floor((d.featFrom + d.featN.toLong() * FEAT_HOP - c1) / bar).toInt()
        if (nb < 24) return
        val v = Array(nb) { DoubleArray(FEAT_DIM) }; val cnt = IntArray(nb)
        for (i in 0 until d.featN) {
            val b = floor((d.featFrom + i.toLong() * FEAT_HOP + FEAT_N / 2 - c1) / bar).toInt()
            if (b < 0 || b >= nb) continue
            for (q in 0 until FEAT_DIM) v[b][q] += d.feat[i * FEAT_DIM + q].toDouble()
            cnt[b]++
        }
        if (cnt.any { it == 0 }) return
        for (b in 0 until nb) for (q in 0 until FEAT_DIM) v[b][q] /= cnt[b].toDouble()
        // harmony as each bar's difference from the song's usual mix of pitch classes; band levels as how far each bar is
        // from the song's usual (weighted to count about as much as the harmony)
        for (q in 0 until 12) { val m = (0 until nb).sumOf { v[it][q] } / nb; for (b in 0 until nb) v[b][q] -= m }
        for (q in 12 until FEAT_DIM) {
            val m = (0 until nb).sumOf { v[it][q] } / nb
            val sd = sqrt((0 until nb).sumOf { (v[it][q] - m).pow(2) } / nb).takeIf { it > 1e-6 } ?: 1.0
            for (b in 0 until nb) v[b][q] = (v[b][q] - m) / sd * 0.15
        }
        for (b in 0 until nb) { val n = sqrt(v[b].sumOf { it * it }); if (n > 1e-9) for (q in 0 until FEAT_DIM) v[b][q] /= n }
        fun sim(i: Int, j: Int): Double { var s = 0.0; for (q in 0 until FEAT_DIM) s += v[i][q] * v[j][q]; return s }
        val half = 4
        val nov = DoubleArray(nb)
        for (b in half..nb - half) {
            var s = 0.0
            for (i in -half until half) for (j in -half until half) {
                val sg = (if (i < 0) -1 else 1) * (if (j < 0) -1 else 1)
                s += sg * exp(-((i + 0.5) * (i + 0.5) + (j + 0.5) * (j + 0.5)) / (half * half / 2.0)) * sim(b + i, b + j)
            }
            nov[b] = max(0.0, s)
        }
        fun score(m: Int, c: Int): Pair<Double, Int> {
            var s = 0.0; var k = 0; var b = c
            while (b < nb) { if (b in half..nb - half) { s += nov[b]; k++ }; b += m }
            return (if (k > 0) s / k else 0.0) to k
        }
        val s4 = (0 until 4).map { score(4, it) }
        if (s4.any { it.second < 4 }) return
        val c4 = (0 until 4).maxByOrNull { s4[it].first } ?: return
        val others = (0 until 4).filter { it != c4 }.map { s4[it].first }.average()
        val clarity = if (others > 1e-9) s4[c4].first / others else 9.0
        if (s4[c4].first <= 1e-9 || clarity < 1.8) return
        var c = c4
        if (nb >= 40 && score(8, c4 + 4).first > score(8, c4).first * 1.4) c = c4 + 4
        val cl = "%.2f".format(clarity)
        if (c == 0) { if (d.phraseSeen != 0) out("phrase ${d.name}: its sections change on its loop starts (clarity $cl, $nb bars)"); d.phraseSeen = 0; return }
        if (c != d.phraseSeen) { d.phraseSeen = c; out("phrase ${d.name}: its sections seem to change on bar ${c + 1} of its loops (clarity $cl), checking again"); return }
        synchronized(lock) {
            if (t0 > 0) return                                   // a changeover is already placed on its loops
            d.cue1 += c * bar
            d.phraseBars = (d.phraseBars + c) % 8
        }
        d.phraseSeen = 0; d.phraseDone = true
        out("phrase ${d.name}: its sections change on bar ${c + 1} of its loops (clarity $cl): its loops now count from there")
    }

    // ---------------- transitions ----------------

    /** Level (RMS, 16-bit scale) of a deck's bass (< 150 Hz) over capture frames [from, from + len), read every 4th frame. */
    private fun lowLevel(d: Deck, from: Double, len: Double): Double {
        val a = 1 - exp(-2 * PI * 150.0 / (SR / 4.0))
        val f0 = max(from - len / 4, (d.cap - RING + SR).toDouble()).toLong()
        val f1 = min(from + len, d.cap.toDouble()).toLong()
        if (f1 - from.toLong() < SR / 2) return -1.0                 // not captured yet
        var lp = 0.0; var sum = 0.0; var n = 0
        var f = f0
        while (f < f1) {
            val k = (((f % RING) + RING) % RING * 2).toInt()
            lp += a * ((d.ring[k] + d.ring[k + 1]) * 0.5 - lp)
            if (f >= from) { sum += lp * lp; n++ }
            f += 4
        }
        return if (n > 0) sqrt(sum / n) else -1.0
    }

    /**
     * The bass swap of a blend: on the first bar line from bar `sb` where the new song has a bass of its own (its
     * coming bar's low end at least a third of the old song's last bar's), both basses swap in a quarter beat either side
     * of it. Decided half a bar ahead, from the new song's audio already buffered. If its bass never comes in during the
     * blend, the old song keeps its own and fades out with it, and the new one's bass comes up as the blend ends.
     */
    private fun bassSwap(from: Deck, to: Deck, start: Long, bar: Double, sb: Int, n: Int) {
        val q = (bar / 16).toLong()
        var k = sb; var said = false
        while (running && mixTo === to && mixFrom === from && k < n) {
            val swapAt = start + (k * bar).toLong()
            if (outClock < swapAt - bar * 0.5) { Thread.sleep(50); continue }
            val rT = to.rate.at(outClock) * (1 + to.corr); val rF = from.rate.at(outClock) * (1 + from.corr)
            val bLow = lowLevel(to, to.pos + (swapAt - outClock) * rT, bar * rT)
            val aLow = lowLevel(from, from.pos - bar * rF, bar * rF)
            if (bLow < 0 || bLow >= 300 && bLow >= aLow * 0.33) {
                synchronized(lock) {
                    if (mixTo !== to) return
                    to.bass.ramp(swapAt - q, 2 * q, 0.0, 1.0)
                    from.bass.ramp(swapAt - q, 2 * q, 1.0, 0.0)
                }
                out("bass swap on bar ${k + 1} of $n (new ${bLow.toInt()}, old ${aLow.toInt()})"); return
            }
            if (!said) { out("bass: the new song has no bass yet at bar ${k + 1} (${bLow.toInt()} against ${aLow.toInt()}): the old one keeps its own"); said = true }
            k++
            while (running && outClock < swapAt + (bar * 0.5).toLong()) Thread.sleep(50)
        }
        synchronized(lock) {
            if (mixTo !== to) return
            val end = start + (n * bar).toLong()
            to.bass.ramp(max(outClock, end - 4 * q), 4 * q, 0.0, 1.0)
        }
        out("bass: no swap in the blend, the new song's bass comes up as it ends")
    }

    /**
     * Schedule one transition from the matched downbeat (or a moment from now without a match). inMs > 0: start at
     * the matched downbeat nearest to the moment the outgoing song reaches inMs further than what was just captured
     * (e.g. the first line of a chorus), so the blend runs over that chorus.
     */
    private fun mix(from: Deck, to: Deck, style: String, barsWanted: Int, fx: String, inMs: Long, clash: Boolean = false) {
        val now = outClock
        var start = if (t0 > now + SR / 20) t0 else now + SR / 5
        val bar = barOut
        if (t0 <= now) { while (start < now + SR / 20) start += bar.toLong() }
        if (inMs > 0) {
            val heard = now + ((from.cap + inMs * SR / 1000 - from.pos) / from.rate.at(now)).toLong()
            if (t0 > 0) { while (start + bar / 2 < heard) start += bar.toLong() } else start = max(start, heard)
        }
        val beat = bar / 4
        listOf(from, to).forEach { d -> d.x.settle(now); d.bass.settle(now); d.mid.settle(now); d.high.settle(now); d.fxWet.settle(now); d.reverbSend.settle(now); d.echoSend.settle(now) }
        if (!to.held) {
            // not beatmatched: it still comes in with a cushion (from where its sound starts, at most 7 s back)
            to.pos = max((soundSince(to, to.cap - SR * 14) ?: (to.cap - LAG)).toDouble(), (to.cap - PRIME_FRAMES).toDouble())
            to.held = true
        }
        to.x.set(0.0); to.bass.set(1.0); to.mid.set(1.0); to.high.set(1.0)
        from.fx = when (fx) { "flanger" -> 1; "phaser" -> 2; else -> 0 }
        mixFrom = from; mixTo = to
        lockFrom = Long.MAX_VALUE; lockUntil = 0
        var bars = barsWanted
        fun at(b: Double) = start + (b * bar).toLong()
        when (style) {
            "cut" -> {
                // Two songs whose beats can't line up (tempos too far apart): never heard together. The old song plays
                // to the downbeat and steps out over a quarter beat; the new one drops in on it. (A two-bar overlap
                // had their grooves drift ~200 ms apart, and the beat lock running over it pushed their speeds about:
                // heard as the song being nudged, Amano Tjopama after Four Corners of The World)
                from.x.ramp(start - (beat / 4).toLong(), (beat / 4).toLong(), 1.0, 0.0)
                to.bass.set(1.0); to.mid.set(1.0)
                to.x.ramp(start, SR / 50L, 0.0, 1.0)
                mixEnd = start + SR * 2
            }
            "blend", "quick" -> {
                // No sudden starts or stops, and both songs are heard together for a while, as in a real mix: the
                // new song rises over the first 60 % while the old one stays at full volume until halfway, then
                // eases out over the second half (equal-power curves).
                if (style == "quick") bars = 8
                val n = bars.toDouble()
                to.x.ramp(start, (n * 0.6 * bar).toLong(), 0.0, 1.0)
                from.x.ramp(at(n * 0.5), (n * 0.5 * bar).toLong(), 1.0, 0.0)
                // The stems handed over one at a time, as on a three-band mixer (ai-remixmate's stem blend, pyCrossfade's
                // EQ curves): the new song's hats and shakers come in first, its voices and chords (mids) held low until
                // a fifth in; the bass (kick and bassline) swapped in one go on a bar line halfway, so only one kick is
                // ever heard (two kicks a few ms apart are what's heard as a clash, a gradual swap had both at half);
                // the old song's mids step back as it fades. Keys that don't sit together: the melodies overlap less
                // (and only once the new song has a bass of its own: many open without kick or bassline, and killing the
                // old one's then left no bass at all for the rest of the blend)
                to.bass.set(0.0)
                val s0 = start; val sb = if (n >= 4) Math.round(n / 2).toInt() else 1
                Thread { try { bassSwap(from, to, s0, bar, sb, n.toInt()) } catch (e: Throwable) { out("error bass: $e") } }.start()
                to.mid.set(0.3)
                to.mid.ramp(at(n * (if (clash) 0.45 else 0.2)), (n * 0.3 * bar).toLong(), 0.3, 1.0)
                from.mid.ramp(at(n * (if (clash) 0.4 else 0.5)), (n * 0.3 * bar).toLong(), 1.0, if (clash) 0.2 else 0.4)
                // effect builds on the old song through the second half, with a gentle reverb wash at the end
                if (from.fx != 0) from.fxWet.ramp(at(n / 2), (n / 2 * bar).toLong(), 0.0, 0.85)
                val clean = fx.startsWith("clean")
                if (!clean) from.reverbSend.ramp(at(n / 2), (n / 2 * bar).toLong(), 0.0, 0.45)   // clean: no reverb either
                // a clean blend's outro tail, in the old song's last moments: "clean-echo" its last beat thrown into a
                // half-beat echo (before the fader, so it's heard: by then the song is ~25 dB down) that trails ~2 s;
                // "clean-filter" a high-pass sweep over the last 8 % of the blend (4 bars of 48, 1 of 12; only hats and
                // shakers left at the end);
                // "clean-dub" both
                val tail = fx.substringAfter("clean-", "")
                val end = at(n)
                val sweep = (max(1.0, Math.round(n * 0.08).toDouble()) * bar).toLong()
                if (tail == "filter" || tail == "dub") from.hpCut.ramp(end - sweep, sweep, 30.0, 1500.0)
                if (tail == "echo" || tail == "dub") {
                    echoLen = min(echo[0].size - 1, (beat * 0.5).toInt())
                    from.echoPre = true
                    from.echoSend.ramp(end - (beat * 2).toLong(), (beat * 2).toLong(), 0.0, if (tail == "dub") 0.4 else 0.35)
                }
                // the beat lock only on blends of 20 s or more: over a short one two matched songs barely drift, and on
                // Kalenjin's sparse drums (4 bars, 13 s) it caught the wrong hit and pulled a 15 ms start out to 80-115 ms
                if (n * bar >= SR * 20) { lockFrom = start - SR; lockUntil = at(n) }
                mixEnd = at(n) + SR * 3
            }
            "echo" -> {
                // The one changeover that isn't a slow fade, because it works by contrast: the old song at full
                // volume right up to the downbeat, its last half beat thrown into the echo, then it stops (40 ms, no
                // click) and its echoes step away underneath while the new song drops in at full volume.
                echoLen = min(echo[0].size - 1, (beat * 0.75).toInt())
                val throwAt = start - (beat / 2).toLong()
                from.echoSend.ramp(throwAt, SR / 100L, 0.0, 1.0)
                from.echoSend.ramp(start, SR / 100L, 1.0, 0.0)
                from.x.ramp(start, SR / 25L, 1.0, 0.0)
                to.bass.set(1.0)
                to.x.ramp(start, SR / 50L, 0.0, 1.0)
                mixEnd = start + (2 * bar).toLong()
            }
            "rewind" -> {
                val len = min(bar, SR * 1.8).toLong()
                from.rewindStart = start; from.rewindLen = len
                from.x.ramp(start + len - SR / 10, SR / 10L, 1.0, 0.0)
                val drop = start + (ceil(len / bar) * bar).toLong()
                to.x.ramp(drop, SR / 100L, 0.0, 1.0)
                mixEnd = drop + SR
            }
        }
        out("mixing $style $bars $fx${if (clash) " keys apart" else ""}")
    }

    // ---------------- output ----------------

    private fun ringAt(d: Deck, i: Long, ch: Int): Float = d.ring[(((i % RING) + RING) % RING * 2 + ch).toInt()].toFloat()

    /** Add one windowed slice starting at input frame `start` into the deck's WSOLA accumulator. */
    private fun addSlice(d: Deck, start: Long) {
        val w = d.ws
        var idx = ((((start % RING) + RING) % RING) * 2).toInt()
        val end = RING * 2
        for (k in 0 until WS_N) {
            val g = hann[k]
            w.acc[2 * k] += d.ring[idx] * g
            w.acc[2 * k + 1] += d.ring[idx + 1] * g
            idx += 2; if (idx >= end) idx = 0
        }
    }

    /** Mono copy of n input frames from `start`, every `step`-th frame (for the WSOLA match search). */
    private fun monoCopy(d: Deck, start: Long, n: Int, step: Int, into: FloatArray) {
        var idx = ((((start % RING) + RING) % RING) * 2).toInt()
        val end = RING * 2
        for (k in 0 until n) {
            into[k] = (d.ring[idx] + d.ring[idx + 1]).toFloat()
            idx += 2 * step; while (idx >= end) idx -= end
        }
    }

    private val wsTarget = FloatArray(WS_HOP / 4)
    private val wsRegion = FloatArray((WS_HOP + 2 * WS_SEARCH) / 4 + 1)

    /**
     * Next hop of key-locked audio for a deck: the slice for this hop starts near `nominal` (where the deck is in its
     * song now), moved by up to +-4 ms to where it best matches what naturally follows the previous slice.
     */
    private fun wsolaHop(d: Deck, nominal: Long) {
        val w = d.ws
        if (!w.started) { addSlice(d, nominal - WS_HOP); w.prevStart = nominal - WS_HOP; w.started = true }
        // what naturally follows the previous slice, and the region it may be matched in, taken every 4th frame
        monoCopy(d, w.prevStart + WS_HOP, wsTarget.size, 4, wsTarget)
        monoCopy(d, nominal - WS_SEARCH, wsRegion.size, 4, wsRegion)
        var bestD = 0; var best = Float.NEGATIVE_INFINITY
        for (o in 0..(2 * WS_SEARCH) / 4) {
            var c = 0f
            for (k in wsTarget.indices) c += wsRegion[o + k] * wsTarget[k]
            if (c > best) { best = c; bestD = o * 4 - WS_SEARCH }
        }
        val start = nominal + bestD
        addSlice(d, start)
        w.prevStart = start
        System.arraycopy(w.acc, 0, w.out, 0, WS_HOP * 2)
        System.arraycopy(w.acc, WS_HOP * 2, w.acc, 0, WS_HOP * 2)
        java.util.Arrays.fill(w.acc, WS_HOP * 2, WS_N * 2, 0f)
        w.outIdx = 0
    }

    private fun sampleAt(d: Deck, pos: Double, ch: Int): Float {
        val i = Math.floor(pos).toLong(); val fr = (pos - i).toFloat()
        val k0 = (((i % RING + RING) % RING) * 2 + ch).toInt()
        val k1 = ((((i + 1) % RING + RING) % RING) * 2 + ch).toInt()
        return d.ring[k0] * (1 - fr) + d.ring[k1] * fr
    }

    /** Flanger (swept 1-5 ms delay with feedback) or phaser (four swept all-pass stages) on one deck. */
    private fun effect(d: Deck, ch: Int, v: Float, wet: Float, clock: Long): Float {
        if (d.fx == 0 || wet <= 0f) return v
        val lfo = (0.5 + 0.5 * sin(2 * PI * clock / (SR * 4.0))).toFloat()      // one sweep per 4 s
        return if (d.fx == 1) {
            val buf = d.flange[ch]
            val delay = (SR * (0.001 + 0.004 * lfo))
            val rp = d.flangeIdx - delay
            val i = Math.floor(rp).toInt(); val fr = (rp - i).toFloat()
            val a = buf[(i and 4095)]; val b = buf[((i + 1) and 4095)]
            val dl = a * (1 - fr) + b * fr
            buf[d.flangeIdx and 4095] = v + dl * 0.55f
            v * (1 - wet * 0.5f) + dl * wet * 0.7f
        } else {
            val f = 300.0 * (2000.0 / 300.0).pow(lfo.toDouble())
            val t = Math.tan(PI * f / SR); val c = ((t - 1) / (t + 1)).toFloat()
            var x = v + d.phFb[ch] * 0.4f
            for (s in 0 until 4) {
                val y = c * x + d.apX[ch][s] - c * d.ap[ch][s]
                d.apX[ch][s] = x; d.ap[ch][s] = y; x = y
            }
            d.phFb[ch] = x
            v * (1 - wet * 0.5f) + x * wet * 0.6f
        }
    }

    private fun reverb(ch: Int, input: Float): Float {
        var outV = 0f
        for (k in 0 until 4) {
            val buf = combs[ch][k]; val i = combIdx[ch][k]
            val y = buf[i]
            combStore[ch][k] = y * 0.7f + combStore[ch][k] * 0.3f            // damping
            buf[i] = input + combStore[ch][k] * 0.84f
            combIdx[ch][k] = (i + 1) % buf.size
            outV += y
        }
        for (k in 0 until 2) {
            val buf = aps[ch][k]; val i = apIdx[ch][k]
            val bo = buf[i]
            buf[i] = outV + bo * 0.5f
            outV = bo - outV
            apIdx[ch][k] = (i + 1) % buf.size
        }
        return outV * 0.25f
    }

    // ---------------- the mix for the phone (PhoneRemote /live.aac) ----------------

    @Volatile private var outTrack: AudioTrack? = null
    @Volatile private var lastInput = 0L
    @Volatile private var outLatencyMs = 0L                  // from writing a frame to hearing it (output buffer)                    // uptime of the last command from the DJ (incl. "ping")
    private val tapQ = java.util.concurrent.ArrayBlockingQueue<ShortArray>(300)     // 3 s of 10 ms blocks
    @Volatile private var tapOn = false

    /**
     * The finished mix (voice drops included) as 48 kHz 16-bit stereo PCM on 127.0.0.1:8766, one listener at a
     * time: the launcher encodes it for the phone. Local only, so nothing outside the TV can connect.
     */
    private fun tapServer() {
        // the phone stream is extra: if its port can't be had, the set plays on without it (no "error" line, which
        // would stop the engine starting)
        val ss = try {
            java.net.ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress("127.0.0.1", 8766), 1) }
        } catch (e: Throwable) { out("note: no phone stream ($e)"); return }
        val bytes = ByteArray(BLOCK * 4)
        while (running) try {
            ss.accept().use { s ->
                val o = java.io.BufferedOutputStream(s.getOutputStream(), 16384)
                tapQ.clear(); tapOn = true
                try {
                    while (running) {
                        val b = tapQ.poll(1, java.util.concurrent.TimeUnit.SECONDS) ?: continue
                        for (i in b.indices) { bytes[2 * i] = b[i].toInt().toByte(); bytes[2 * i + 1] = (b[i].toInt() shr 8).toByte() }
                        o.write(bytes, 0, b.size * 2)
                        if (tapQ.isEmpty()) o.flush()
                    }
                } finally { tapOn = false }
            }
        } catch (_: Throwable) { tapOn = false }
        try { ss.close() } catch (_: Throwable) {}
    }

    private fun play(track: AudioTrack) {
        realtime(2)
        val outBuf = ShortArray(BLOCK * 2)
        val mix = FloatArray(BLOCK * 2)
        val rev = FloatArray(BLOCK * 2)
        val ech = FloatArray(BLOCK * 2)
        while (running) {
            mix.fill(0f); rev.fill(0f); ech.fill(0f)
            synchronized(lock) {
                for (d in decks) {
                    // A silent deck waits 80 ms behind its capture, ready. A deck you hear never jumps: a jump back
                    // replays a moment (heard as the song being nudged or dragged). It plays from its cushion of
                    // buffered audio (PRIME_FRAMES or more), and if Spotify's audio comes late it waits (a gap,
                    // logged as "stall") rather than repeat anything
                    val audible = d.x.at(outClock) > 0.0 || d === mixTo || d === mixFrom
                    if (d.pos < 0) d.pos = (d.cap - LAG).toDouble()
                    else if (!audible && !d.held && (d.cap - d.pos > SR * 4 / 10 || d.pos > d.cap - BLOCK * 3)) d.pos = (d.cap - LAG).toDouble()
                    if (d.priming && d.cap - d.pos >= PRIME_FRAMES) d.priming = false
                    // sped up with its cushion nearly gone: back to its own speed, rather than run out and play in bursts
                    // slowed with Spotify running far ahead: back to its own speed, before the ring runs out
                    if (audible && d.cap - d.pos > RING - SR * 2 && d.rate.at(outClock) < 0.9995 && outClock - d.easedAt > SR * 4) {
                        d.easedAt = outClock
                        val r0 = d.rate.at(outClock)
                        d.rate.set(r0); d.rate.ramp(outClock, SR * 20L, r0, 1.0)
                        out("ease ${d.name}")
                    }
                    if (audible && !d.priming && d.cap - d.pos < SR && d.rate.at(outClock) > 1.0005 && outClock - d.easedAt > SR * 4) {
                        d.easedAt = outClock
                        val r0 = d.rate.at(outClock)
                        d.rate.set(r0); d.rate.ramp(outClock, SR * 3L, r0, 1.0)
                        out("ease ${d.name}")
                    }
                    if (audible && !d.priming && d.cap - d.pos <= BLOCK * 3 && outClock - d.stallLogged > SR * 5) {
                        d.stallLogged = outClock; out("stall ${d.name}")
                    }
                    d.corr += (d.corrT - d.corr) * 0.02                  // glide (10 ms blocks: ~0.5 s)
                    var sum = 0.0
                    val haveSound = d.cap - d.pos > BLOCK * 3 && d.pos >= 0 && !d.priming
                    // the three-band crossovers run only while the deck is in a changeover (eased in and out over 20 ms):
                    // on the real-time thread all song long they took processor time the screen needed
                    val eqWant = d === mixTo || d === mixFrom
                    for (i in 0 until BLOCK) {
                        val clock = outClock + i
                        val g = sin(d.x.at(clock) * PI / 2).toFloat()
                        var rate = d.rate.at(clock) * (1 + d.corr)
                        var rg = 1f
                        if (clock >= d.rewindStart) {
                            val t = (clock - d.rewindStart).toDouble() / d.rewindLen
                            if (t < 1) { rate = -2.6 * (1 - t).pow(1.3); rg = (1 - 0.4 * t).toFloat() } else d.rewindStart = Long.MAX_VALUE
                        }
                        // key lock only far off its own speed (and not spinning back); nearer, resampled like a pitch fader
                        val stretch = haveSound && rate > 0 && (abs(rate - 1) > KEY_LOCK_FROM || d.pitchLock && abs(rate - 1) > 0.001)
                        if (stretch != d.stretching) {
                            if (stretch) d.ws.reset() else d.leaveFade = WS_HOP
                            d.stretching = stretch
                        }
                        if (eqWant) { if (d.eqMix < 1f) d.eqMix = min(1f, d.eqMix + EQ_STEP) }
                        else if (d.eqMix > 0f) { d.eqMix = max(0f, d.eqMix - EQ_STEP); if (d.eqMix == 0f) d.eq.fill(0f) }
                        val useWs = d.stretching || d.leaveFade > 0
                        var wl = 0f; var wr = 0f
                        if (useWs && haveSound) {
                            if (d.ws.outIdx >= WS_HOP) wsolaHop(d, Math.floor(d.pos).toLong())
                            wl = d.ws.out[2 * d.ws.outIdx]; wr = d.ws.out[2 * d.ws.outIdx + 1]; d.ws.outIdx++
                        }
                        if (haveSound && g > 0f) {
                            val eqW = d.eqMix
                            val bassG = if (eqW > 0f) d.bass.at(clock).toFloat() else 1f
                            val midG = if (eqW > 0f) d.mid.at(clock).toFloat() else 1f
                            val highG = if (eqW > 0f) d.high.at(clock).toFloat() else 1f
                            val wet = d.fxWet.at(clock).toFloat()
                            val rs = d.reverbSend.at(clock).toFloat()
                            val es = d.echoSend.at(clock).toFloat()
                            val hc = d.hpCut.at(clock)
                            val hpA = min(1.0, 2 * PI * hc / SR).toFloat()
                            for (ch in 0..1) {
                                val direct = if (d.stretching) 0f else sampleAt(d, d.pos, ch)
                                val v = when {
                                    d.stretching -> if (ch == 0) wl else wr
                                    d.leaveFade > 0 -> { val f = d.leaveFade.toFloat() / WS_HOP; (if (ch == 0) wl else wr) * f + direct * (1 - f) }
                                    else -> direct
                                }
                                var o = v
                                if (eqW > 0f) {
                                    val s = d.eq; val k = ch * 16
                                    val low = bq(lo1, s, k + 2, bq(lo1, s, k, v))
                                    val up = bq(hi1, s, k + 6, bq(hi1, s, k + 4, v))
                                    val midB = bq(lo2, s, k + 10, bq(lo2, s, k + 8, up))
                                    val top = bq(hi2, s, k + 14, bq(hi2, s, k + 12, up))
                                    val f = low * bassG + midB * midG + top * highG
                                    o = if (eqW >= 1f) f else v + (f - v) * eqW
                                }
                                if (hc > 1.0) { d.hp[ch] += hpA * (o - d.hp[ch]); o -= d.hp[ch] }   // filter-out
                                val pre = effect(d, ch, o, wet, clock) * rg
                                o = pre * g
                                mix[2 * i + ch] += o
                                rev[2 * i + ch] += o * rs
                                ech[2 * i + ch] += (if (d.echoPre) pre else o) * es
                                sum += (o * o).toDouble()
                            }
                        }
                        d.flangeIdx++
                        if (d.leaveFade > 0 && !d.stretching) { d.leaveFade--; if (d.leaveFade == 0) d.ws.reset() }
                        if (haveSound) d.pos += rate
                    }
                    d.level = d.level * 0.7 + 0.3 * min(1.0, sqrt(sum / (BLOCK * 2)) / 12000)
                }
                // shared echo and reverb, then a soft limiter (two songs at once can go over full scale)
                for (i in 0 until BLOCK) {
                    for (ch in 0..1) {
                        val e = echo[ch]; val k = (echoIdx + echo[0].size - echoLen) % echo[0].size
                        val wetE = e[k]
                        e[echoIdx] = ech[2 * i + ch] + wetE * 0.55f
                        mix[2 * i + ch] += wetE + reverb(ch, rev[2 * i + ch] * 0.5f)
                    }
                    echoIdx = (echoIdx + 1) % echo[0].size
                    if (karaokeOn) { if (karaokeWet < 1f) karaokeWet = min(1f, karaokeWet + 1f / 9600) }
                    else if (karaokeWet > 0f) { karaokeWet = max(0f, karaokeWet - 1f / 9600); if (karaokeWet == 0f) karaokeLow.fill(0f) }
                    if (karaokeWet > 0f) {
                        val l = mix[2 * i]; val r = mix[2 * i + 1]
                        val m = (l + r) * 0.5f; val sd = (l - r) * 0.5f
                        val low = bq(lo1, karaokeLow, 2, bq(lo1, karaokeLow, 0, m))
                        val kl = low + (m - low) * 0.15f + sd * 1.3f; val kr = low + (m - low) * 0.15f - sd * 1.3f
                        mix[2 * i] = l + (kl - l) * karaokeWet; mix[2 * i + 1] = r + (kr - r) * karaokeWet
                    }
                    val mg = master.at(outClock + i).toFloat()
                    mix[2 * i] *= mg; mix[2 * i + 1] *= mg
                    // the music's level (for setting the voice's), then the voice on top
                    musicPow += ((mix[2 * i] * mix[2 * i] + mix[2 * i + 1] * mix[2 * i + 1]) / 2.0 - musicPow) / (SR * 3.0)
                    val vb = voiceBuf
                    if (vb != null) {
                        val v = vb[voicePos]; mix[2 * i] += v; mix[2 * i + 1] += v
                        if (++voicePos >= vb.size) { voiceBuf = null; out("voiceend") }
                    }
                    val peak = max(abs(mix[2 * i]), abs(mix[2 * i + 1]))
                    val want = if (peak * limiterGain > 30000f) 30000f / peak else 1f
                    limiterGain = if (want < limiterGain) want else limiterGain + (1f - limiterGain) * 0.0002f
                    mix[2 * i] *= limiterGain; mix[2 * i + 1] *= limiterGain
                }
                outClock += BLOCK
                // mix finished: the new song stays on the tempo it was matched to; the old deck is reset for its next turn
                if (outClock >= mixEnd) {
                    val to = mixTo; val from = mixFrom
                    mixEnd = Long.MAX_VALUE; lockUntil = 0
                    if (to != null) {
                        val r = to.rate.at(outClock) * (1 + to.integ)   // the learned tempo, not a passing nudge
                        to.corr = 0.0; to.corrT = 0.0; to.integ = 0.0
                        to.rate.set(maxOf(1.0, r))                 // never below its own speed
                        out("faded ${to.name}")
                    }
                    from?.let {
                        it.x.set(0.0); it.fxWet.set(0.0); it.reverbSend.set(0.0); it.echoSend.set(0.0); it.bass.set(1.0); it.mid.set(1.0); it.high.set(1.0); it.fx = 0; it.held = false
                        it.pitchLock = false
                        it.echoPre = false; it.hpCut.set(0.0); it.hp.fill(0f)
                    }
                    mixFrom = null; mixTo = null; t0 = -1
                }
            }
            for (i in outBuf.indices) outBuf[i] = mix[i].coerceIn(-32768f, 32767f).toInt().toShort()
            track.write(outBuf, 0, outBuf.size)
            if (tapOn) tapQ.offer(outBuf.copyOf())                  // to the phone stream (dropped if it falls behind)
        }
    }
}

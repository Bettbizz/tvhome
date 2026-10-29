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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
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
 * A mix: the next song plays silently on the other deck for a few seconds while both beats are found. "match" then
 * sets the incoming deck's speed to the playing song's tempo (a small varispeed, at most ~6 %) and delays it so its
 * downbeats land on the playing song's downbeats. "fade" brings it in from low with its bass held back until halfway,
 * then swaps the basses, so the kicks never double up. Once the old song is gone the new one eases back to its own
 * speed over a few seconds.
 *
 * Commands on stdin:                          Events on stdout (each ends with " @<uptime ms>"):
 *   match <from> <to> <bpm from> <bpm to>       ready / error <why>
 *   fade <from> <to> <ms>                       matched <bpm from> <bpm to> <rate> <delay ms> / nomatch <why>
 *   gain <a|b> <0..1> <ms>                      faded <to>
 *   stop                                        lv <a> <b>  (deck levels after gain, 0..1, 8 per second)
 *                                               stopped
 */
object DjEngine {
    private const val SR = 48000
    private const val BLOCK = 480                     // 10 ms; also the beat-envelope step
    private const val RING = SR * 12                  // frames per deck ring (12 s)
    private const val ENV = 3000                      // envelope blocks kept per deck (30 s)
    private const val LAG = SR * 8 / 100              // a deck at normal speed plays 80 ms behind its capture
    private const val SILENT = 150f

    private class Deck(val name: String) {
        val ring = ShortArray(RING * 2)
        @Volatile var cap = 0L                        // frames captured
        var pos = -1.0                                // next frame to play (fractional while varispeed)
        var rate = 1.0
        var held = false                              // beatmatched: keep its delay, don't snap back to 80 ms
        var rateTarget = 1.0
        var rateStep = 0.0                            // per frame
        var x = 0.0                                   // fade position 0..1, gain = sin(x * pi / 2)
        var xStep = 0.0; var xTarget = 0.0
        var bass = 1.0                                // low band gain (bass swap)
        var bassStep = 0.0; var bassTarget = 1.0; var bassAt = Long.MAX_VALUE   // bass ramp starts at out clock bassAt
        val lp = FloatArray(2)
        var level = 0.0
        // beat envelope (filled by the capture thread)
        val envAll = FloatArray(ENV); val envLow = FloatArray(ENV); val rms = FloatArray(ENV)
        @Volatile var envBlocks = 0L
    }

    private class Grid(val beatFrames: Double, val downbeat: Double, val bpm: Double, val score: Double)

    private val decks = arrayOf(Deck("a"), Deck("b"))
    private val lock = Object()
    @Volatile private var running = true
    private var outClock = 0L
    private var fadeTo: Deck? = null
    private var policy: Any? = null
    private val lpAlpha = (1 - exp(-2 * PI * 180.0 / SR)).toFloat()

    private fun out(s: String) = synchronized(System.out) { println("$s @${android.os.SystemClock.uptimeMillis()}"); System.out.flush() }

    @JvmStatic
    fun main(args: Array<String>) {
        val uids = args.mapNotNull { it.toIntOrNull() }
        if (uids.size != 2) { out("error need two uids"); return }
        Looper.prepareMainLooper()
        val recs: List<AudioRecord>
        try {
            recs = register(uids)
        } catch (e: Throwable) {
            out("error capture: ${e.cause ?: e}")
            return
        }
        decks[0].x = 1.0; decks[0].xTarget = 1.0          // deck A starts audible, B silent
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(max(AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2, BLOCK * 4 * 6))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        recs.forEach { it.startRecording() }
        track.play()
        val threads = listOf(Thread { capture(recs[0], decks[0]) }, Thread { capture(recs[1], decks[1]) }, Thread { play(track) })
        threads.forEach { it.priority = Thread.MAX_PRIORITY; it.start() }
        // Commands on their own thread: the main thread runs the looper the focus callbacks arrive on
        Thread {
            try {
                val input = BufferedReader(InputStreamReader(System.`in`))
                while (running) {
                    val line = input.readLine() ?: break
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
                rampX(d, Math.asin(g) * 2 / PI, c.getOrNull(3)?.toLongOrNull() ?: 0)
            }
            "match" -> {
                val from = deck(c.getOrNull(1)) ?: return
                val to = deck(c.getOrNull(2)) ?: return
                match(from, to, c.getOrNull(3)?.toDoubleOrNull() ?: 0.0, c.getOrNull(4)?.toDoubleOrNull() ?: 0.0)
            }
            "fade" -> synchronized(lock) {
                val from = deck(c.getOrNull(1)) ?: return
                val to = deck(c.getOrNull(2)) ?: return
                val ms = c.getOrNull(3)?.toLongOrNull() ?: 16000
                val frames = ms * SR / 1000
                // incoming: highs from low to full over the whole fade, bass held back until halfway then in quickly;
                // outgoing: full until halfway, its bass out as the new one comes in, then the rest fades away
                rampX(to, 1.0, ms)
                to.bass = 0.0; to.bassTarget = 0.0; to.bassStep = 0.0
                scheduleBass(to, 1.0, outClock + frames / 2, frames / 8)
                scheduleBass(from, 0.0, outClock + frames / 2, frames / 8)
                from.xTarget = 0.0
                from.xStep = 0.0
                fromFadeStart = outClock + frames / 2; fromFadeFrames = frames / 2; fromDeck = from
                fadeTo = to
            }
            "stop" -> running = false
        }
    }

    private var fromDeck: Deck? = null
    private var fromFadeStart = 0L
    private var fromFadeFrames = 0L

    private fun rampX(d: Deck, target: Double, ms: Long) {
        d.xTarget = target
        val frames = ms * SR / 1000
        if (frames <= 0) { d.x = target; d.xStep = 0.0 } else d.xStep = (target - d.x) / frames
    }

    private fun scheduleBass(d: Deck, target: Double, at: Long, frames: Long) {
        d.bassTarget = target; d.bassAt = at
        d.bassStep = (target - d.bass) / max(1, frames)
    }

    // ---------------- beat analysis ----------------

    private fun capture(rec: AudioRecord, d: Deck) {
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

    /**
     * Beat grid of a deck from its onset envelope over capture frames [from, to): tempo from the hint (also half /
     * double and +-1 BPM, Deezer is approximate) or scanned 70-180 BPM without one; phase by comb sum; the downbeat is
     * the beat of four with the most bass onsets. preferNear favours the reading closest to the other song's tempo.
     */
    private fun analyze(d: Deck, from: Long, to: Long, hint: Double, preferNear: Double = 0.0): Grid? {
        val k0 = max(from / BLOCK, d.envBlocks - ENV + 1)
        val k1 = min(to / BLOCK, d.envBlocks)
        val n = (k1 - k0).toInt()
        if (n < 300) return null
        val env = FloatArray(n) { d.envAll[((k0 + it) % ENV).toInt()] }
        val low = FloatArray(n) { d.envLow[((k0 + it) % ENV).toInt()] }
        val candidates = ArrayList<Double>()
        if (hint > 0) {
            for (base in listOf(hint, hint / 2, hint * 2)) if (base in 60.0..190.0) {
                var b = base - 1.5; while (b <= base + 1.5) { candidates.add(b); b += 0.25 }
            }
        }
        if (candidates.isEmpty()) { var b = 70.0; while (b <= 180.0) { candidates.add(b); b += 0.25 } }
        var best: Grid? = null
        for (bpm in candidates) {
            val pb = 60.0 * 100 / bpm                       // blocks per beat
            var bestPh = 0.0; var bestS = -1.0
            var ph = 0.0
            while (ph < pb) {
                var s = 0.0; var t = ph; var c = 0
                while (t < n - 1) { val i = t.toInt(); val fr = t - i; s += env[i] * (1 - fr) + env[i + 1] * fr; t += pb; c++ }
                s /= max(1, c)
                if (s > bestS) { bestS = s; bestPh = ph }
                ph += 0.25
            }
            var score = bestS
            if (hint > 0 && abs(bpm - hint) < 1.6) score *= 1.1
            if (preferNear > 0 && abs(ln(bpm / preferNear)) < 0.07) score *= 1.3
            if (best == null || score > best.score) {
                var bestJ = 0; var bestL = -1.0
                for (j in 0 until 4) {
                    var s = 0.0; var t = bestPh + j * pb
                    while (t < n - 1) { s += low[t.toInt()]; t += 4 * pb }
                    if (s > bestL) { bestL = s; bestJ = j }
                }
                best = Grid(pb * BLOCK, (k0 + bestPh + bestJ * pb) * BLOCK, bpm, score)
            }
        }
        return best
    }

    /** First capture frame after `since` where the deck has sound (the new song started), or null. */
    private fun soundSince(d: Deck, since: Long): Long? {
        var k = max(since / BLOCK, d.envBlocks - ENV + 1)
        while (k < d.envBlocks) { if (d.rms[(k % ENV).toInt()] > SILENT) return k * BLOCK; k++ }
        return null
    }

    /**
     * Beatmatch `to` onto `from`: both grids, a speed for `to` that puts it on `from`'s tempo, and a delay so one of
     * its downbeats lands on `from`'s next downbeat as heard. The delay leaves room for the faster speed to eat into
     * the buffer during the fade.
     */
    private fun match(from: Deck, to: Deck, bpmFrom: Double, bpmTo: Double) {
        val capF = from.cap; val capT = to.cap
        val start = soundSince(to, capT - SR * 10) ?: run { out("nomatch silent"); return }
        if (capT - start < SR * 3) { out("nomatch short"); return }
        val gF = analyze(from, capF - SR * 12, capF, bpmFrom) ?: run { out("nomatch no-beat-from"); return }
        val gT = analyze(to, start + SR / 4, capT, bpmTo, preferNear = gF.bpm) ?: run { out("nomatch no-beat-to"); return }
        val rate = gT.beatFrames / gF.beatFrames             // > 1: the new song is slower and gets sped up
        val close = abs(ln(rate)) < 0.065
        val r = if (close) rate else 1.0
        synchronized(lock) {
            // when (in output frames from now) does `from` play its next downbeat, two beats or more ahead
            val posF = from.pos
            val barF = 4 * gF.beatFrames
            var dF = gF.downbeat
            while (dF < posF + 2 * gF.beatFrames) dF += barF
            val inOut = (dF - posF) / from.rate                     // output frames until that downbeat
            // `to` must play one of its downbeats at that moment: posT = downbeatT - r * inOut
            val fadeFrames = SR * 16.0
            val minLag = LAG + max(0.0, (r - 1) * fadeFrames) + SR * 0.05
            val barT = 4 * gT.beatFrames
            var dT = gT.downbeat
            // latest downbeat of `to` whose start position leaves at least minLag of buffer
            while (dT + barT - r * inOut <= capT - minLag) dT += barT
            while (dT - r * inOut > capT - minLag) dT -= barT
            val posT = dT - r * inOut
            if (posT < capT - RING + SR) { out("nomatch buffer"); return }
            to.pos = posT
            to.held = true
            to.rate = r; to.rateTarget = r; to.rateStep = 0.0
            out("matched ${"%.1f".format(gF.bpm)} ${"%.1f".format(gT.bpm)} ${"%.4f".format(r)} ${((capT - posT) * 1000 / SR).toLong()}")
        }
    }

    // ---------------- output ----------------

    private fun sampleAt(d: Deck, pos: Double, ch: Int): Float {
        val i = floor(pos); val fr = (pos - i).toFloat()
        val k0 = ((i % RING) * 2 + ch).toInt()
        val k1 = (((i + 1) % RING) * 2 + ch).toInt()
        return d.ring[k0] * (1 - fr) + d.ring[k1] * fr
    }

    private fun floor(v: Double): Long = Math.floor(v).toLong()

    private fun play(track: AudioTrack) {
        val outBuf = ShortArray(BLOCK * 2)
        val mix = FloatArray(BLOCK * 2)
        while (running) {
            mix.fill(0f)
            synchronized(lock) {
                for (d in decks) {
                    // A deck at normal speed stays 80 ms behind its capture; if it falls far behind or runs into
                    // the capture (a deck that isn't playing), it is put back there
                    if (d.pos < 0 || (!d.held && d.cap - d.pos > SR * 4 / 10) || d.pos > d.cap - BLOCK * 2) {
                        d.pos = (d.cap - LAG).toDouble()
                    }
                    var sum = 0.0
                    val haveSound = d.cap - d.pos > BLOCK * 2 && d.pos >= 0
                    for (i in 0 until BLOCK) {
                        val clock = outClock + i
                        if (d.xStep != 0.0) {
                            d.x += d.xStep
                            if ((d.xStep > 0 && d.x >= d.xTarget) || (d.xStep < 0 && d.x <= d.xTarget)) {
                                d.x = d.xTarget; d.xStep = 0.0
                                if (d === fadeTo) {
                                    fadeTo = null
                                    // back to its own tempo over 8 s, now that the other song is gone
                                    if (d.rate != 1.0) { d.rateTarget = 1.0; d.rateStep = (1.0 - d.rate) / (SR * 8.0) }
                                    out("faded ${d.name}")
                                }
                            }
                        }
                        if (d === fromDeck && clock >= fromFadeStart) {
                            val t = (clock - fromFadeStart).toDouble() / fromFadeFrames
                            d.x = max(0.0, 1.0 - t)
                            if (t >= 1.0) fromDeck = null
                        }
                        if (d.bassStep != 0.0 && clock >= d.bassAt) {
                            d.bass += d.bassStep
                            if ((d.bassStep > 0 && d.bass >= d.bassTarget) || (d.bassStep < 0 && d.bass <= d.bassTarget)) { d.bass = d.bassTarget; d.bassStep = 0.0 }
                        }
                        if (d.rateStep != 0.0) {
                            d.rate += d.rateStep
                            if ((d.rateStep > 0 && d.rate >= d.rateTarget) || (d.rateStep < 0 && d.rate <= d.rateTarget)) { d.rate = d.rateTarget; d.rateStep = 0.0 }
                        }
                        val g = sin(d.x * PI / 2).toFloat()
                        if (haveSound) {
                            for (ch in 0..1) {
                                val v = sampleAt(d, d.pos, ch)
                                d.lp[ch] += lpAlpha * (v - d.lp[ch])
                                val o = (d.lp[ch] * d.bass.toFloat() + (v - d.lp[ch])) * g
                                mix[2 * i + ch] += o
                                sum += (o * o).toDouble()
                            }
                            d.pos += d.rate
                        }
                    }
                    d.level = d.level * 0.7 + 0.3 * min(1.0, sqrt(sum / (BLOCK * 2)) / 12000)
                }
                outClock += BLOCK
            }
            for (i in outBuf.indices) outBuf[i] = mix[i].coerceIn(-32768f, 32767f).toInt().toShort()
            track.write(outBuf, 0, outBuf.size)
        }
    }
}

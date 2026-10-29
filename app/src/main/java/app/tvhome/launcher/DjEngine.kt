package app.tvhome.launcher

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * AI DJ audio engine. Runs as root through app_process (like TvCtl), started and fed by DjClient:
 * CLASSPATH=<apk> app_process /system/bin app.tvhome.launcher.DjEngine <spotify uid>
 *
 * It registers an audio policy mix that takes Spotify's sound off the speakers and hands it to this process
 * (loop-back only, matched on Spotify's uid), keeps the last 40 s in a ring, follows the beat, and plays everything
 * itself through an AudioTrack (which still goes through the TV's sound presets and ARC). Nothing is saved.
 * Because it holds the real audio, a song can keep going as a beat-locked loop while Spotify loads the next one
 * (Spotify needs 3-5 s), and the next song is then mixed in on the beat: a blend with a bass swap, an echo-out,
 * or a scratch on the loop.
 *
 * Commands on stdin, one per line:      Events on stdout:
 *   bpm <bpm>          tempo hint         ready / error <why>
 *   loop               loop at next bar   looping <bpm>      (the app now starts the next song)
 *   arrived <bpm> <style>                 mixing <style> <bpmA> <bpmB> / mixed / timeout
 *                      next song playing  (style: blend, echo, scratch; bpm 0 = unknown)
 *   stop                                  stopped
 * The policy goes away with the process, so if anything crashes Spotify is back on the speakers.
 */
object DjEngine {
    private const val SR = 48000
    private const val BLOCK = 480                       // 10 ms; also the beat-envelope step
    private const val RING = SR * 40                    // frames of history
    private const val ENV = 3000                        // envelope blocks kept (30 s)
    private const val SILENT_RMS = 120.0

    private val ring = ShortArray(RING * 2)
    @Volatile private var capFrames = 0L                // frames captured so far
    private val envAll = FloatArray(ENV)                // onset strength per block (all bands)
    private val envLow = FloatArray(ENV)                // onset strength, bass only
    private val rmsBlock = FloatArray(ENV)
    @Volatile private var envBlocks = 0L

    private val lock = Object()
    @Volatile private var running = true
    private var bpmHint = 0.0

    // ---- mixer state (guarded by lock) ----
    private enum class Mode { PASS, ARMED, LOOP, MIX }
    private var mode = Mode.PASS
    private var outPos = 0L                             // capture frame the live deck plays next
    private var outClock = 0L                           // frames written to the speakers
    private var loopAt = 0L                             // ARMED: capture frame where the loop starts
    private var loopBuf = FloatArray(0)                 // stereo interleaved, one or more bars of the old song
    private var loopLen = 0                             // frames
    private var loopPos = 0.0
    private var loopRate = 1.0
    private var loopBeatFrames = 0.0
    private var loopBpm = 0.0
    private var loopStartedClock = 0L
    // MIX
    private var style = "blend"
    private var mixStartClock = 0L                      // outClock when the new song comes in
    private var newRate = 1.0                           // loop rate from mixStartClock (tempo match)
    private var bPos = 0L                               // capture frame of the new song played next
    private var bBeatFrames = 0.0
    private var scratchFromClock = Long.MAX_VALUE
    private var waitingSince = 0L
    private var loopLowGain = 1f                        // bass of the loop, drawn back while waiting
    private var arrivedAtCap = -1L                      // capture frame when "arrived" came
    private var arrivedBpm = 0.0

    // filters / gains
    private val lpA = FloatArray(2); private val lpB = FloatArray(2)
    private val lpAlpha = (1 - exp(-2 * PI * 200.0 / SR)).toFloat()
    private var echo = FloatArray(SR * 2 * 2)
    private var echoLen = SR / 2
    private var echoIdx = 0

    // Each event ends with " @<uptime ms>" so the timing of a mix can be read from the log
    private fun out(s: String) = synchronized(System.out) { println("$s @${android.os.SystemClock.uptimeMillis()}"); System.out.flush() }
    private var soundReported = false

    @JvmStatic
    fun main(args: Array<String>) {
        val uid = args.getOrNull(0)?.toIntOrNull() ?: run { out("error no uid"); return }
        android.os.Looper.prepareMainLooper()
        val policy: Any
        val rec: AudioRecord
        try {
            val pair = register(uid)
            policy = pair.first; rec = pair.second
        } catch (e: Throwable) {
            out("error capture: ${e.cause ?: e}")
            return
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(max(AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2, BLOCK * 4 * 6))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        rec.startRecording()
        track.play()
        val capture = Thread { captureLoop(rec) }.apply { priority = Thread.MAX_PRIORITY; start() }
        val player = Thread { playLoop(track) }.apply { priority = Thread.MAX_PRIORITY; start() }
        out("ready")
        try {
            val input = BufferedReader(InputStreamReader(System.`in`))
            while (running) {
                val line = input.readLine() ?: break
                command(line.trim().split(" "))
            }
        } catch (_: Throwable) {
        }
        running = false
        capture.join(500); player.join(500)
        try { rec.stop(); rec.release() } catch (_: Throwable) {}
        try { track.stop(); track.release() } catch (_: Throwable) {}
        try {
            val un = AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policy.javaClass)
            un.isAccessible = true; un.invoke(null, policy)
        } catch (_: Throwable) {}
        out("stopped")
        System.exit(0)
    }

    /** Loop-back-only policy mix on Spotify's uid (what Android's playback capture uses, minus the speakers). */
    private fun register(uid: Int): Pair<Any, AudioRecord> {
        val ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val rb = ruleB.getConstructor().newInstance()
        ruleB.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java).invoke(rb, 4 /* RULE_MATCH_UID */, uid)
        val rule = ruleB.getMethod("build").invoke(rb)
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val mixB = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mb = mixB.getConstructor(rule.javaClass).newInstance(rule)
        mixB.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
        mixB.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, 2 /* LOOP_BACK only */)
        val mix = mixB.getMethod("build").invoke(mb)
        val polB = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val pb = polB.getConstructor(android.content.Context::class.java).newInstance(null)
        polB.getMethod("addMix", mix.javaClass).invoke(pb, mix)
        val policy = polB.getMethod("build").invoke(pb)
        val reg = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", policy.javaClass)
        reg.isAccessible = true
        val r = reg.invoke(null, policy) as Int
        if (r != 0) throw IllegalStateException("register $r")
        val rec = policy.javaClass.getMethod("createAudioRecordSink", mix.javaClass).invoke(policy, mix) as AudioRecord
        return policy to rec
    }

    // ---------------- capture + beat envelope ----------------

    private fun captureLoop(rec: AudioRecord) {
        val buf = ShortArray(BLOCK * 2)
        var lowState = 0f
        var prevLow = 0f
        var prevAll = 0f
        val a = (1 - exp(-2 * PI * 150.0 / SR)).toFloat()
        while (running) {
            var got = 0
            while (got < buf.size && running) {
                val n = rec.read(buf, got, buf.size - got)
                if (n <= 0) { Thread.sleep(2); continue }
                got += n
            }
            val base = ((capFrames % RING) * 2).toInt()
            System.arraycopy(buf, 0, ring, base, buf.size)          // RING is a multiple of BLOCK
            var eLow = 0.0; var eAll = 0.0
            for (i in 0 until BLOCK) {
                val m = (buf[2 * i] + buf[2 * i + 1]) * 0.5f
                lowState += a * (m - lowState)
                eLow += (lowState * lowState).toDouble()
                eAll += (m * m).toDouble()
            }
            val l = sqrt(eLow / BLOCK).toFloat(); val f = sqrt(eAll / BLOCK).toFloat()
            val k = (envBlocks % ENV).toInt()
            envLow[k] = max(0f, l - prevLow)
            envAll[k] = max(0f, l - prevLow) + 0.5f * max(0f, f - prevAll)
            rmsBlock[k] = f
            prevLow = l; prevAll = f
            envBlocks++
            capFrames += BLOCK
        }
    }

    private class Grid(val beat0: Double, val beatFrames: Double, val downbeat: Double, val bpm: Double, val score: Double)

    /**
     * Beat grid from the onset envelope between capture frames [from, to): tempo from the hint (also half / double),
     * or scanned 70-180 BPM without one; phase by comb sum. Positions are capture frames.
     */
    private fun analyze(from: Long, to: Long, hint: Double, preferNear: Double = 0.0): Grid? {
        val k0 = max(from / BLOCK, envBlocks - ENV + 1)
        val k1 = min(to / BLOCK, envBlocks)
        val n = (k1 - k0).toInt()
        if (n < 200) return null
        val env = FloatArray(n) { envAll[((k0 + it) % ENV).toInt()] }
        val low = FloatArray(n) { envLow[((k0 + it) % ENV).toInt()] }
        val candidates = ArrayList<Double>()
        if (hint > 0) listOf(hint, hint / 2, hint * 2).filter { it in 60.0..190.0 }.forEach { candidates.add(it) }
        if (candidates.isEmpty()) { var b = 70.0; while (b <= 180.0) { candidates.add(b); b += 0.5 } }
        else candidates.toList().forEach { c -> for (d in listOf(-1.0, -0.5, 0.5, 1.0)) candidates.add(c + d) }  // Deezer is approximate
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
            // Prefer the hint's own reading and tempos near the other song's (so A and B agree on half / double)
            var score = bestS
            if (hint > 0 && abs(bpm - hint) < 1.5) score *= 1.15
            if (preferNear > 0 && abs(ln(bpm / preferNear)) < 0.08) score *= 1.25
            if (best == null || score > best.score) {
                // downbeat: of the four beats in a bar, the one with the most bass onsets
                var bestJ = 0; var bestL = -1.0
                for (j in 0 until 4) {
                    var s = 0.0; var t = bestPh + j * pb
                    while (t < n - 1) { s += low[t.toInt()]; t += 4 * pb }
                    if (s > bestL) { bestL = s; bestJ = j }
                }
                val beat0 = (k0 + bestPh) * BLOCK
                best = Grid(beat0, pb * BLOCK, beat0 + bestJ * pb * BLOCK, bpm, score)
            }
        }
        return best
    }

    private fun recentRms(blocks: Int): Double {
        var s = 0.0
        val end = envBlocks
        for (k in max(0, end - blocks) until end) s += rmsBlock[(k % ENV).toInt()]
        return s / max(1, blocks)
    }

    // ---------------- commands ----------------

    private fun command(c: List<String>) {
        when (c.firstOrNull()) {
            "bpm" -> bpmHint = c.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            "loop" -> synchronized(lock) { armLoop() }
            "arrived" -> synchronized(lock) {
                arrivedBpm = c.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                style = c.getOrNull(2) ?: "blend"
                arrivedAtCap = capFrames
            }
            "stop" -> running = false
        }
    }

    /** Find the beat in the last 12 s and arm a one-bar loop that starts on the next bar line the speakers reach. */
    private fun armLoop() {
        if (mode != Mode.PASS) return
        val g = analyze(capFrames - SR * 12, capFrames, bpmHint)
        if (g == null) { out("error no beat"); return }
        val bar = 4 * g.beatFrames
        var f = g.downbeat
        val earliest = outPos + SR / 4
        if (f < earliest) f += Math.ceil((earliest - f) / bar) * bar
        loopAt = f.roundToLong()
        loopBeatFrames = g.beatFrames
        loopBpm = g.bpm
        mode = Mode.ARMED
    }

    // ---------------- output ----------------

    private fun sample(f: Long, ch: Int): Float = ring[((f % RING) * 2 + ch).toInt()].toFloat()

    private fun loopSample(pos: Double, ch: Int): Float {
        var p = pos % loopLen; if (p < 0) p += loopLen
        val i = p.toInt(); val fr = (p - i).toFloat()
        val j = if (i + 1 >= loopLen) 0 else i + 1
        return loopBuf[2 * i + ch] * (1 - fr) + loopBuf[2 * j + ch] * fr
    }

    /** Copy one bar ending at loopAt into loopBuf, its first 5 ms crossfaded with what followed so the seam is silent. */
    private fun buildLoop() {
        val len = (4 * loopBeatFrames).roundToLong().toInt()
        val start = loopAt - len
        loopBuf = FloatArray(len * 2)
        loopLen = len
        val xf = min(240, len / 4)
        for (i in 0 until len) for (ch in 0..1) {
            val v = sample(start + i, ch)
            loopBuf[2 * i + ch] = if (i < xf) {
                val w = i.toFloat() / xf
                sample(loopAt + i, ch) * (1 - w) + v * w
            } else v
        }
        loopPos = 0.0
        loopRate = 1.0
    }

    private fun playLoop(track: AudioTrack) {
        val outBuf = ShortArray(BLOCK * 2)
        // let a little audio build up first
        while (running && capFrames < SR / 10) Thread.sleep(5)
        synchronized(lock) { outPos = max(0, capFrames - SR / 20) }
        while (running) {
            synchronized(lock) { mixBlock(outBuf) }
            track.write(outBuf, 0, outBuf.size)
        }
    }

    private fun clip(v: Float): Short = v.coerceIn(-32768f, 32767f).toInt().toShort()

    private fun mixBlock(o: ShortArray) {
        when (mode) {
            Mode.PASS, Mode.ARMED -> {
                val avail = capFrames - outPos
                if (avail < BLOCK) { o.fill(0); outClock += BLOCK; return }        // capture hiccup
                if (avail > SR * 3 / 2) outPos = capFrames - SR / 20                // fell far behind: catch up
                // a catch-up jumped past the armed bar line: use the next one
                if (mode == Mode.ARMED && outPos > loopAt + BLOCK) {
                    val bar = 4 * loopBeatFrames
                    loopAt += (Math.ceil((outPos - loopAt) / bar) * bar).roundToLong()
                }
                for (i in 0 until BLOCK) {
                    if (mode == Mode.ARMED && outPos >= loopAt) {
                        buildLoop()
                        mode = Mode.LOOP
                        loopStartedClock = outClock + i
                        waitingSince = outClock + i
                        out("looping ${"%.1f".format(loopBpm)}")
                    }
                    if (mode == Mode.LOOP) {
                        o[2 * i] = clip(loopSample(loopPos, 0)); o[2 * i + 1] = clip(loopSample(loopPos, 1))
                        loopPos += loopRate
                    } else {
                        o[2 * i] = ring[((outPos % RING) * 2).toInt()]; o[2 * i + 1] = ring[((outPos % RING) * 2 + 1).toInt()]
                        outPos++
                    }
                }
                outClock += BLOCK
            }
            Mode.LOOP -> { loopBlock(o); outClock += BLOCK }
            Mode.MIX -> { mixInBlock(o); outClock += BLOCK }
        }
    }

    /** Old song looping while the next one loads. Bass slowly drawn back for tension; gives up after 20 s. */
    private fun loopBlock(o: ShortArray) {
        val waited = outClock - waitingSince
        if (arrivedAtCap >= 0) scheduleMix()
        if (mode != Mode.LOOP) { mixInBlock(o); return }
        val lowGain = (1.0 - min(1.0, waited / (SR * 8.0)) * 0.6).toFloat()
        loopLowGain = lowGain
        val fade = if (waited > SR * 20) max(0f, 1f - (waited - SR * 20) / (SR * 2f)) else 1f
        for (i in 0 until BLOCK) {
            for (ch in 0..1) {
                val x = loopSample(loopPos, ch)
                lpA[ch] += lpAlpha * (x - lpA[ch])
                val low = lpA[ch]; val high = x - low
                o[2 * i + ch] = clip((low * lowGain + high) * fade)
            }
            loopPos += loopRate
        }
        if (fade <= 0f) {
            out("timeout")
            mode = Mode.PASS
            outPos = max(0, capFrames - SR / 20)
            arrivedAtCap = -1
        }
    }

    /**
     * The next song is playing in Spotify: once 3 s of it is in, find its beat, pick the bar line of the loop where
     * it comes in and the beat of the new song that lands there (as recent as possible, so the extra delay is under
     * one beat), and set the tempo match for the loop.
     */
    private fun scheduleMix() {
        // wait for its sound to start, then for 3 s of it
        var startCap = arrivedAtCap
        val firstSound = run {
            var k = max(arrivedAtCap / BLOCK, envBlocks - ENV + 1)
            while (k < envBlocks && rmsBlock[(k % ENV).toInt()] < SILENT_RMS) k++
            if (k >= envBlocks) null else k * BLOCK
        } ?: return
        startCap = firstSound
        if (!soundReported) { soundReported = true; out("dbg sound ${(firstSound - arrivedAtCap) * 1000 / SR}ms-after-arrived") }
        if (capFrames - startCap < SR * 3) return
        val g = analyze(startCap + SR / 4, capFrames, arrivedBpm, preferNear = loopBpm) ?: run {
            // no clear beat: just echo out into it
            style = "echo"
            Grid(startCap.toDouble(), loopBeatFrames, startCap.toDouble(), loopBpm, 0.0)
        }
        val ratio = loopBeatFrames / g.beatFrames         // > 1: new song is faster
        val close = abs(ln(ratio)) < 0.06
        if (!close && style == "blend") style = "echo"
        newRate = if (close) ratio else 1.0
        bBeatFrames = g.beatFrames
        // next loop bar line (scratch gets one extra bar to scratch in)
        val framesToWrap = ((loopLen - (loopPos % loopLen)) / loopRate)
        var startIn = framesToWrap.toLong()
        if (style == "scratch") {
            scratchFromClock = outClock + startIn
            startIn += (loopLen / loopRate).toLong()
        }
        mixStartClock = outClock + startIn
        soundReported = false
        out("dbg in ${startIn * 1000 / SR}ms loop=${loopLen * 1000 / SR}ms")
        // latest beat of the new song that will already be captured by then, with 60 ms to spare
        val capAtStart = capFrames + startIn - SR * 6 / 100
        val anchor = if (g.score > 0) g.downbeat else g.beat0
        val beats = floor((capAtStart - anchor) / g.beatFrames)
        bPos = (anchor + beats * g.beatFrames).roundToLong()
        echoLen = min(echo.size / 2 - 1, (g.beatFrames * 0.75).toInt())
        echoIdx = 0; echo.fill(0f)
        lpB.fill(0f)
        mode = Mode.MIX
        arrivedAtCap = -1
        out("mixing $style ${"%.1f".format(loopBpm)} ${"%.1f".format(g.bpm)}")
    }

    /** Both decks: the old song's loop and the new song from the ring, per the chosen style. */
    private fun mixInBlock(o: ShortArray) {
        val bar = (4 * bBeatFrames)
        for (i in 0 until BLOCK) {
            val clock = outClock + i
            val t = clock - mixStartClock                       // frames since the new song came in (<0: not yet)
            // rate: the loop switches to the new tempo on the bar line where the new song comes in
            val rate = if (t >= 0) newRate else loopRate
            var aLowG: Float; var aHighG: Float; var bLowG: Float; var bHighG: Float; var send = 0f
            when (style) {
                "echo" -> {
                    // the old song's last half beat into the echo, then only its echoes; new song full on the bar
                    val half = bBeatFrames / 2
                    // 1: the old song's last half beat still heard (highs only) and sent into the echo; then only echoes
                    val inSend = t in 0..half.toLong()
                    aLowG = if (t < 0) loopLowGain else 0f
                    aHighG = if (t < 0 || inSend) 1f else 0f
                    send = if (inSend) 1f else 0f
                    bLowG = if (t >= 0) 1f else 0f; bHighG = bLowG
                }
                "scratch" -> {
                    aLowG = loopLowGain; aHighG = 1f
                    if (t >= 0) { aLowG = 0f; aHighG = 0f }
                    bLowG = if (t >= 0) 1f else 0f; bHighG = bLowG
                }
                else -> {
                    // blend over 4 bars: highs of the new song in over 2 bars, bass swap on bar 3, old highs out
                    val tt = t / bar
                    bHighG = if (t < 0) 0f else min(1.0, tt / 2).toFloat()
                    bLowG = if (tt < 2) 0f else min(1.0, (tt - 2) * 4).toFloat()
                    aLowG = if (tt < 2) loopLowGain else max(0.0, loopLowGain - (tt - 2) * 2).toFloat()
                    aHighG = if (tt < 2) 1f else max(0.0, 1 - (tt - 2) / 2).toFloat()
                }
            }
            // scratch: in the bar before the drop, baby scratches on the loop's first beat, then let it ride
            var pos = loopPos
            var scratching = false
            if (style == "scratch" && clock >= scratchFromClock && t < 0) {
                val beatOut = loopLen / 4.0 / loopRate
                val inBar = (clock - scratchFromClock).toDouble()
                val beatIdx = (inBar / beatOut).toInt()
                if (beatIdx < 3) {
                    val ph = (inBar % beatOut) / beatOut      // 0..1 within the beat: forward, back, forward, back
                    val stroke = loopLen / 16.0
                    val q = (ph * 4) % 1.0
                    val forward = ((ph * 4).toInt() % 2) == 0
                    pos = if (forward) q * stroke else (1 - q) * stroke
                    scratching = true
                    loopPos = loopLen * 3.0 / 4    // after the scratches, ride from the bar's last beat into the drop
                }
            }
            for (ch in 0..1) {
                val a = loopSample(pos, ch)
                lpA[ch] += lpAlpha * (a - lpA[ch])
                val aLow = lpA[ch]; val aHigh = a - aLow
                var b = 0f
                if (t >= 0 && bPos < capFrames) {
                    b = sample(bPos, ch)
                }
                lpB[ch] += lpAlpha * (b - lpB[ch])
                val bLow = lpB[ch]; val bHigh = b - bLow
                // echo: delay line fed by the old song's send, 55 % feedback
                val ei = 2 * echoIdx + ch
                val wet = echo[ei]
                echo[ei] = (a * send + wet * 0.55f)
                val v = aLow * aLowG + aHigh * aHighG + bLow * bLowG + bHigh * bHighG + wet
                o[2 * i + ch] = clip(v)
            }
            echoIdx = (echoIdx + 1) % max(1, echoLen)
            if (!scratching) loopPos += rate
            if (t >= 0 && bPos < capFrames) bPos++
        }
        val t = outClock + BLOCK - mixStartClock
        val done = when (style) { "echo" -> t > 2 * bar; "scratch" -> t > bar / 4; else -> t > 4 * bar }
        if (done) {
            mode = Mode.PASS
            outPos = bPos
            lpA.fill(0f)
            out("mixed")
        }
    }
}

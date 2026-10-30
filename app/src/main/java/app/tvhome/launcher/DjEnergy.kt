package app.tvhome.launcher

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * A song's energy measured from its sound, not guessed from its BPM: Deezer's free 30-second preview is decoded on
 * the TV and four things are measured, much as Spotify defined "energy" before closing it to new apps:
 *   loudness   how loud it is on average (dBFS)
 *   punch      strong hits per second (bass and full-band onsets)
 *   brightness share of the sound above ~3 kHz (hi-hats, shakers, bright synths)
 *   drive      how little the loudness swings (busy, compressed songs feel more energetic)
 * combined into 0..1. Measured once per song and kept in prefs "dj_energy". Worker threads only.
 */
internal object DjEnergy {
    private const val TAG = "TvDj"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_energy", Context.MODE_PRIVATE)

    /** The measured energy, or null when this song hasn't been measured (or has no preview). */
    fun of(ctx: Context, uri: String): Double? = prefs(ctx).getFloat(uri, -1f).takeIf { it >= 0f }?.toDouble()

    fun known(ctx: Context, uri: String) = prefs(ctx).contains(uri)

    /** Measure a song (once); -1 is stored when it has no preview so it isn't tried again. */
    fun measure(ctx: Context, t: DjSet.Track): Double? {
        if (known(ctx, t.uri)) return of(ctx, t.uri)
        val e = try {
            preview(t)?.let { analyze(it) }
        } catch (e: Exception) {
            Log.w(TAG, "energy ${t.title}: $e"); return null       // network trouble: try again another time
        }
        prefs(ctx).edit().putFloat(t.uri, (e ?: -1.0).toFloat()).apply()
        Log.i(TAG, "energy of ${t.title}: ${e?.let { "%.2f".format(it) }}")
        return e
    }

    private fun preview(t: DjSet.Track): String? {
        val a = t.artist.split(", ", " & ", " feat").first()
        val q = URLEncoder.encode("$a ${t.title.substringBefore(" - ").substringBefore(" (")}", "UTF-8")
        val hits = JSONObject(URL("https://api.deezer.com/search?q=$q&limit=1").readText()).getJSONArray("data")
        return if (hits.length() == 0) null else hits.getJSONObject(0).optString("preview").takeIf { it.startsWith("http") }
    }

    private fun norm(v: Double, lo: Double, hi: Double) = ((v - lo) / (hi - lo)).coerceIn(0.0, 1.0)

    /** Decode the preview (streamed) and measure it. */
    private fun analyze(url: String): Double? {
        val ex = MediaExtractor()
        ex.setDataSource(url, HashMap())
        val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
        val fmt = ex.getTrackFormat(ti)
        ex.selectTrack(ti)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val frame = 1024
        val frameRms = ArrayList<Double>(1500); val flux = ArrayList<Double>(1500)
        var fill = 0; var sumSq = 0.0; var hiSq = 0.0; var lowSq = 0.0
        var totalSq = 0.0; var totalHi = 0.0
        var lp3k = 0.0; var lp150 = 0.0; var prevLow = 0.0; var prevAll = 0.0
        val info = MediaCodec.BufferInfo()
        var inputDone = false; var done = false
        try {
            while (!done) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    sr = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (oi >= 0) {
                    val buf = codec.getOutputBuffer(oi)!!.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                    val a3k = 1 - exp(-2 * Math.PI * 3000.0 / sr); val a150 = 1 - exp(-2 * Math.PI * 150.0 / sr)
                    while (buf.remaining() >= ch) {
                        var m = 0.0
                        for (c in 0 until ch) m += buf.get()
                        m /= ch
                        lp3k += a3k * (m - lp3k); lp150 += a150 * (m - lp150)
                        val hi = m - lp3k
                        sumSq += m * m; hiSq += hi * hi; lowSq += lp150 * lp150
                        if (++fill == frame) {
                            val r = sqrt(sumSq / frame); val l = sqrt(lowSq / frame)
                            frameRms.add(r)
                            flux.add(max(0.0, l - prevLow) + 0.5 * max(0.0, r - prevAll))
                            prevLow = l; prevAll = r
                            totalSq += sumSq; totalHi += hiSq
                            fill = 0; sumSq = 0.0; hiSq = 0.0; lowSq = 0.0
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release(); ex.release()
        }
        if (frameRms.size < 200) return null
        val seconds = frameRms.size * frame.toDouble() / sr
        // loudness: mean level of the louder 80 % of the clip (fade-ins don't count)
        val sorted = frameRms.sorted()
        val body = sorted.subList(sorted.size / 5, sorted.size)
        val loudDb = 20 * log10(max(1.0, body.average()) / 32768)
        // punch: onsets that stand clearly above the local average, per second
        var onsets = 0
        for (i in 4 until flux.size - 1) {
            val local = (i - 4 until i).sumOf { flux[it] } / 4
            if (flux[i] > local * 1.8 + 60 && flux[i] >= flux[i - 1] && flux[i] >= flux[i + 1]) onsets++
        }
        val onsetRate = onsets / seconds
        val bright = if (totalSq > 0) totalHi / totalSq else 0.0
        val swingDb = 20 * log10(max(1.0, sorted[sorted.size * 95 / 100]) / max(1.0, sorted[sorted.size / 10]))
        val e = 0.35 * norm(loudDb, -24.0, -8.0) + 0.30 * norm(onsetRate, 1.5, 6.0) +
            0.20 * norm(bright, 0.03, 0.22) + 0.15 * (1 - norm(swingDb, 4.0, 16.0))
        Log.i(TAG, "energy features: loud ${"%.1f".format(loudDb)} dB, punch ${"%.1f".format(onsetRate)}/s, bright ${"%.2f".format(bright)}, swing ${"%.1f".format(swingDb)} dB")
        return e
    }
}

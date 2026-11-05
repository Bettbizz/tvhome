package app.tvhome.launcher

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Mixtape recorder: the AI DJ's mix as it plays (voice drops included, from MixTap) saved as an .m4a (AAC 192 kbps)
 * with a tracklist (.txt: the time each song comes in), to download on the phone (AI DJ > Mixtape) and share. While
 * recording it's written as ADTS AAC, which survives the TV going off; on stop it's rewrapped as .m4a, which phones and
 * WhatsApp play as music. Stops by itself after 3 hours, with 10 minutes of nothing, or under 300 MB free.
 */
internal object MixRecorder {
    private const val TAG = "TvDj"
    private const val MAX_MS = 3 * 3600_000L
    @Volatile var recording = false; private set
    @Volatile private var stopAsked = false
    @Volatile private var frames = 0L                      // stereo frames recorded (48 kHz)

    fun seconds(): Long = if (recording) frames / 48000 else 0

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: ctx.filesDir, "mixes").apply { mkdirs() }

    /** The finished mixes, newest first: name and size in bytes. */
    fun list(ctx: Context): List<Pair<String, Long>> =
        (dir(ctx).listFiles { f -> f.name.endsWith(".m4a") } ?: emptyArray()).sortedByDescending { it.lastModified() }.map { it.name to it.length() }

    fun file(ctx: Context, name: String): File? =
        File(dir(ctx), File(name).name).takeIf { it.exists() && (it.name.endsWith(".m4a") || it.name.endsWith(".txt")) }

    fun delete(ctx: Context, name: String) {
        file(ctx, name)?.delete()
        file(ctx, name.removeSuffix(".m4a") + ".txt")?.delete()
    }

    fun stop(ctx: Context) { if (recording) stopAsked = true }

    fun start(ctx: Context) {
        synchronized(this) { if (recording) return; recording = true; stopAsked = false; frames = 0 }
        val app = ctx.applicationContext
        Thread { try { record(app) } catch (e: Exception) { Log.w(TAG, "mixtape: $e") } finally { recording = false } }.start()
    }

    private fun record(app: Context) {
        val base = "Bizzfy Mix " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())
        val raw = File(dir(app), "$base.aac")
        val tracks = StringBuilder("$base\n\n")
        val pcm = MixTap.subscribe()
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        Log.i(TAG, "mixtape: recording $base")
        DjSet.say("Recording the mix")
        val info = MediaCodec.BufferInfo()
        var lastSong: String? = null
        var lastSound = System.currentTimeMillis()
        var checkedAt = 0L
        FileOutputStream(raw).use { out ->
            try {
                while (!stopAsked) {
                    val buf = MixTap.take(pcm, 1000)
                    val now = System.currentTimeMillis()
                    if (buf == null) {
                        if (now - lastSound > 600_000) { Log.i(TAG, "mixtape: 10 minutes without the mix, stopping"); break }
                        continue
                    }
                    lastSound = now
                    // the tracklist: each song when it becomes the one you hear most
                    if (now - checkedAt > 1000) {
                        checkedAt = now
                        DjSet.heard()?.first?.let { t ->
                            if (t.uri != lastSong) {
                                lastSong = t.uri
                                val s = frames / 48000
                                tracks.append("%d:%02d:%02d  %s - %s\n".format(s / 3600, s / 60 % 60, s % 60, t.artist, t.title))
                            }
                        }
                        if (frames * 1000 / 48000 > MAX_MS) { Log.i(TAG, "mixtape: 3 hours, stopping"); break }
                        if (dir(app).usableSpace < 300_000_000L) { Log.w(TAG, "mixtape: storage nearly full, stopping"); break }
                    }
                    var off = 0
                    while (off < buf.size) {
                        val i = enc.dequeueInputBuffer(20_000)
                        if (i < 0) continue
                        val ib = enc.getInputBuffer(i)!!
                        ib.clear()
                        val len = minOf(ib.remaining() / 4 * 4, buf.size - off)
                        ib.put(buf, off, len)
                        enc.queueInputBuffer(i, 0, len, frames * 1_000_000L / 48000, 0)
                        frames += len / 4
                        off += len
                    }
                    while (true) {
                        val o = enc.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val ob = enc.getOutputBuffer(o)!!
                            val frame = ByteArray(info.size)
                            ob.position(info.offset); ob.get(frame)
                            out.write(adts(frame.size)); out.write(frame)
                        }
                        enc.releaseOutputBuffer(o, false)
                    }
                }
            } finally {
                MixTap.unsubscribe(pcm)
                try { enc.stop(); enc.release() } catch (_: Exception) {}
            }
        }
        val secs = frames / 48000
        if (secs < 20) { raw.delete(); Log.i(TAG, "mixtape: under 20 s, not kept"); return }
        File(dir(app), "$base.txt").writeText(tracks.toString())
        val m4a = File(dir(app), "$base.m4a")
        if (rewrap(raw, m4a)) raw.delete() else Log.w(TAG, "mixtape: kept as .aac (couldn't rewrap)")
        Log.i(TAG, "mixtape: saved $base (${secs / 60} min, ${m4a.length() / 1_000_000} MB)")
        DjSet.say("Mix saved: ${secs / 60} min. Download it on the phone (AI DJ › Mixtape)")
    }

    /** ADTS AAC into an .m4a (MP4), frame for frame (no re-encoding). */
    private fun rewrap(src: File, dst: File): Boolean = try {
        val ex = MediaExtractor().apply { setDataSource(src.path) }
        ex.selectTrack(0)
        val mux = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val t = mux.addTrack(ex.getTrackFormat(0))
        mux.start()
        val bb = java.nio.ByteBuffer.allocate(1 shl 16)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val n = ex.readSampleData(bb, 0)
            if (n < 0) break
            info.set(0, n, ex.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            mux.writeSampleData(t, bb, info)
            ex.advance()
        }
        mux.stop(); mux.release(); ex.release()
        dst.length() > 0
    } catch (e: Exception) { Log.w(TAG, "mixtape rewrap: $e"); dst.delete(); false }

    /** The 7-byte ADTS header in front of each AAC frame (AAC LC, 48 kHz, stereo). */
    private fun adts(len: Int): ByteArray {
        val full = len + 7
        return byteArrayOf(0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (3 shl 2)).toByte(), ((2 shl 6) or (full shr 11)).toByte(),
            ((full shr 3) and 0xFF).toByte(), (((full and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte())
    }
}

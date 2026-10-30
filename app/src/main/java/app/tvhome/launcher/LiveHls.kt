package app.tvhome.launcher

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket

/**
 * The AI DJ's mix as HLS, the live format iPhones play natively (Safari won't play an endless AAC stream): the
 * engine's finished output (PCM on 127.0.0.1:8766, see DjEngine.tapServer) is encoded to 128 kbps AAC and cut into
 * ~2 s "packed audio" segments (ADTS frames behind an ID3 timestamp, as Apple's HLS spec asks), the last few kept in
 * memory and listed in a live playlist that the phone keeps re-reading. It runs while someone is listening and stops
 * 30 s after the last request.
 */
internal object LiveHls {
    private const val TAG = "TvDj"
    private const val FRAMES_PER_SEGMENT = 94          // 94 x 1024 samples at 48 kHz = 2.005 s
    private const val KEEP = 8                         // segments kept (the playlist lists the last 5)

    private class Segment(val seq: Long, val data: ByteArray, val seconds: Double)

    private val segments = ArrayDeque<Segment>()
    @Volatile private var running = false
    @Volatile private var lastRequest = 0L
    private val lock = java.lang.Object()

    /** The live playlist (starting the encoder if it isn't running); null if the AI DJ isn't playing. */
    fun playlist(): String? {
        lastRequest = System.currentTimeMillis()
        if (!running) start()
        // the first time, wait until there's something to list (a few seconds)
        val until = System.currentTimeMillis() + 9000
        synchronized(lock) {
            while (running && segments.size < 3 && System.currentTimeMillis() < until) lock.wait(500)
            if (segments.isEmpty()) return null
            val list = segments.toList().takeLast(5)
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:${list.first().seq}\n")
            for (s in list) sb.append("#EXTINF:${"%.3f".format(java.util.Locale.US, s.seconds)},\nseg${s.seq}.aac\n")
            return sb.toString()
        }
    }

    /** One segment by its number, or null when it's gone (too old) or not made yet. */
    fun segment(seq: Long): ByteArray? {
        lastRequest = System.currentTimeMillis()
        synchronized(lock) { return segments.firstOrNull { it.seq == seq }?.data }
    }

    private fun start() {
        synchronized(lock) { if (running) return; running = true; segments.clear() }
        Thread {
            try { encode() } catch (e: Exception) { Log.w(TAG, "hls: $e") }
            synchronized(lock) { running = false; lock.notifyAll() }
            Log.i(TAG, "hls: stopped")
        }.start()
    }

    private fun encode() {
        val pcm = try { Socket("127.0.0.1", 8766) } catch (e: Exception) { Log.i(TAG, "hls: the AI DJ isn't playing"); return }
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        Log.i(TAG, "hls: started")
        val info = MediaCodec.BufferInfo()
        val buf = ByteArray(4096)
        var pts = 0L
        var seq = 0L
        var frameNo = 0L                                 // AAC frames so far (for the segments' timestamps)
        var cur = ByteArrayOutputStream(); var curFrames = 0; var curStart = 0L
        try {
            val inp = DataInputStream(pcm.getInputStream())
            while (System.currentTimeMillis() - lastRequest < 30_000) {
                inp.readFully(buf)
                var off = 0
                while (off < buf.size) {
                    val i = enc.dequeueInputBuffer(20_000)
                    if (i < 0) continue
                    val ib = enc.getInputBuffer(i)!!
                    ib.clear()
                    val len = minOf(ib.remaining() / 4 * 4, buf.size - off)
                    ib.put(buf, off, len)
                    enc.queueInputBuffer(i, 0, len, pts, 0)
                    pts += len / 4 * 1_000_000L / 48000
                    off += len
                }
                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val ob = enc.getOutputBuffer(o)!!
                        val frame = ByteArray(info.size)
                        ob.position(info.offset); ob.get(frame)
                        if (curFrames == 0) { cur = ByteArrayOutputStream(); cur.write(id3(curStart)) }
                        cur.write(adts(frame.size)); cur.write(frame)
                        curFrames++; frameNo++
                        if (curFrames == FRAMES_PER_SEGMENT) {
                            val s = Segment(seq++, cur.toByteArray(), curFrames * 1024 / 48000.0)
                            synchronized(lock) {
                                segments.addLast(s)
                                while (segments.size > KEEP) segments.removeFirst()
                                lock.notifyAll()
                            }
                            curFrames = 0; curStart = frameNo * 1024 * 90000 / 48000
                        }
                    }
                    enc.releaseOutputBuffer(o, false)
                }
            }
        } finally {
            try { enc.stop(); enc.release() } catch (_: Exception) {}
            try { pcm.close() } catch (_: Exception) {}
        }
    }

    /** The 7-byte ADTS header in front of each AAC frame (AAC LC, 48 kHz, stereo). */
    private fun adts(len: Int): ByteArray {
        val full = len + 7
        return byteArrayOf(0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (3 shl 2)).toByte(), ((2 shl 6) or (full shr 11)).toByte(),
            ((full shr 3) and 0xFF).toByte(), (((full and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte())
    }

    /** The ID3 tag HLS packed audio starts with: the segment's first timestamp (90 kHz clock, 33 bits). */
    private fun id3(ts90k: Long): ByteArray {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray() + 0.toByte()
        val ts = ByteArray(8) { ((ts90k and 0x1FFFFFFFFL) shr (8 * (7 - it))).toByte() }
        val frameData = owner + ts
        fun syncsafe(n: Int) = byteArrayOf(((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte())
        val frame = "PRIV".toByteArray() + syncsafe(frameData.size) + byteArrayOf(0, 0) + frameData
        return "ID3".toByteArray() + byteArrayOf(4, 0, 0) + syncsafe(frame.size) + frame
    }
}

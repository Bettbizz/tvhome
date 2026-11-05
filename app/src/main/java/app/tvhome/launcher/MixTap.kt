package app.tvhome.launcher

import android.util.Log
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The engine's finished mix (48 kHz 16-bit stereo PCM on 127.0.0.1:8766, one listener at a time: DjEngine.tapServer)
 * shared out to everyone who wants it: the phone's live stream, its HLS version and the mixtape recorder. One
 * connection to the engine while anyone listens; it reconnects when a set restarts (a recording goes on through it).
 */
internal object MixTap {
    private const val TAG = "TvDj"
    const val BLOCK = 4096                                  // 1024 stereo frames, ~21 ms
    private val subs = CopyOnWriteArrayList<ArrayBlockingQueue<ByteArray>>()
    @Volatile var connected = false; private set
    @Volatile private var running = false

    /** A queue of PCM blocks (dropped when the reader falls 4 s behind). Unsubscribe when done. */
    fun subscribe(): BlockingQueue<ByteArray> {
        val q = ArrayBlockingQueue<ByteArray>(200)
        subs.add(q)
        synchronized(this) { if (!running) { running = true; Thread { run() }.start() } }
        return q
    }

    fun unsubscribe(q: BlockingQueue<ByteArray>) { subs.remove(q) }

    /** Wait (up to ms) for the engine's mix; false when the AI DJ isn't playing. */
    fun waitConnected(ms: Long): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!connected && System.currentTimeMillis() < until) Thread.sleep(100)
        return connected
    }

    private fun run() {
        try {
            while (subs.isNotEmpty()) {
                val s = try { Socket("127.0.0.1", 8766) } catch (_: Exception) { null }
                if (s == null) { Thread.sleep(2000); continue }
                connected = true
                Log.i(TAG, "mix tap: connected (${subs.size} listening)")
                try {
                    val inp = DataInputStream(s.getInputStream())
                    while (subs.isNotEmpty()) {
                        val b = ByteArray(BLOCK)
                        inp.readFully(b)
                        for (q in subs) q.offer(b)
                    }
                } catch (_: Exception) {
                } finally {
                    connected = false
                    try { s.close() } catch (_: Exception) {}
                }
            }
        } finally {
            connected = false
            synchronized(this) { running = false; if (subs.isNotEmpty()) { running = true; Thread { run() }.start() } }
            Log.i(TAG, "mix tap: closed")
        }
    }

    /** One PCM block from a queue, or null after ms with none (the set paused or stopped). */
    fun take(q: BlockingQueue<ByteArray>, ms: Long): ByteArray? = q.poll(ms, TimeUnit.MILLISECONDS)
}

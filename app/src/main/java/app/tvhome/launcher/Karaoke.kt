package app.tvhome.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.View

/**
 * Karaoke night: while the AI DJ plays, the TV shows the song's lyrics in time (LRCLIB's synced lyrics, the line
 * being sung bright, the next one dim), the engine takes most of the singer out of the music (DjEngine "karaoke"),
 * songs play to their end and the DJ doesn't talk over the singers. On and off from the phone (AI DJ card) or Back on
 * the remote.
 */
internal object Karaoke {
    private const val TAG = "TvDj"
    @Volatile var on = false; private set
    private val main = Handler(Looper.getMainLooper())
    private var view: KaraokeView? = null

    fun set(ctx: Context, enable: Boolean) {
        main.post {
            if (enable == on) return@post
            on = enable
            DjSet.setKaraoke(enable)
            Log.i(TAG, "karaoke ${if (enable) "on" else "off"}")
            if (enable) {
                val v = KaraokeView(ctx.applicationContext)
                if (InputSwitchService.showOverlay(v)) view = v
            } else {
                view?.let { InputSwitchService.removeOverlay(it) }
                view = null
            }
        }
    }

    // the lyrics of the song heard, looked up once per song
    @Volatile var lyricsFor: String? = null
    @Volatile var lyrics: List<Pair<Long, String>> = emptyList()
    @Volatile var looking = false

    fun lyricsOf(t: DjSet.Track, durationMs: Long): List<Pair<Long, String>>? {
        if (lyricsFor == t.uri) return lyrics
        if (!looking) {
            looking = true
            Thread {
                val l = DjLyrics.synced(t, durationMs)
                lyrics = l; lyricsFor = t.uri; looking = false
                Log.i(TAG, "karaoke: ${l.size} lyric lines for ${t.title}")
            }.start()
        }
        return null
    }
}

/** The karaoke screen: the song on top, the line being sung large in the middle, the lines around it dim. */
class KaraokeView(ctx: Context) : View(ctx) {
    private val sp = resources.displayMetrics.scaledDensity
    private fun text(color: String, size: Float, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = Color.parseColor(color); textSize = size * sp; textAlign = Paint.Align.CENTER
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val kicker = text("#3FA08C", 18f, bold = true).apply { letterSpacing = 0.3f }
    private val song = text("#8B95A5", 26f, bold = true)
    private val nowP = text("#FFFFFF", 54f, bold = true)
    private val nextP = text("#6B7280", 34f)
    private val prevP = text("#3A4150", 30f)
    private val noteP = text("#5B6472", 24f)
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3FA08C") }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1C222B") }

    private val frame = object : Runnable {
        override fun run() { if (isAttachedToWindow) { invalidate(); postDelayed(this, 80) } }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); setBackgroundColor(Color.BLACK); post(frame) }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(frame) }

    private fun fit(s: String, p: TextPaint, w: Float) = TextUtils.ellipsize(s, p, w, TextUtils.TruncateAt.END).toString()

    /** A long line in two rows (at a space near the middle) so it stays big. */
    private fun rows(s: String, p: TextPaint, w: Float): List<String> {
        if (p.measureText(s) <= w) return listOf(s)
        val mid = s.length / 2
        val cut = (0..mid).map { mid - it }.firstOrNull { it > 0 && s[it] == ' ' } ?: (mid until s.length).firstOrNull { s[it] == ' ' } ?: return listOf(fit(s, p, w))
        return listOf(fit(s.substring(0, cut), p, w), fit(s.substring(cut + 1), p, w))
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val tw = w * 0.86f
        cv.drawText("KARAOKE  ·  BACK TO STOP", w / 2, h * 0.08f, kicker)
        val heard = DjSet.heard()
        if (heard == null) { cv.drawText("Start the AI DJ to sing along", w / 2, h * 0.5f, noteP); return }
        val (t, pos) = heard
        cv.drawText(fit("${t.title}  —  ${t.artist}", song, tw), w / 2, h * 0.08f + song.textSize * 1.5f, song)
        val lines = Karaoke.lyricsOf(t, DjSet.durationOf(t))
        when {
            lines == null -> { cv.drawText("Finding the lyrics…", w / 2, h * 0.5f, noteP); return }
            lines.isEmpty() -> { cv.drawText("No synced lyrics for this song: sing it your way", w / 2, h * 0.5f, noteP); return }
        }
        val i = lines!!.indexOfLast { it.first <= pos }
        val cur = lines.getOrNull(i)
        val nextLine = lines.getOrNull(i + 1)
        // the line being sung, with a bar showing how far through it the song is
        val nowRows = rows(cur?.second?.ifBlank { "♪" } ?: "♪", nowP, tw)
        val cy = h * 0.5f
        cv.drawText(fit(lines.getOrNull(i - 1)?.second ?: "", prevP, tw), w / 2, cy - nowP.textSize * 1.6f, prevP)
        nowRows.forEachIndexed { k, r -> cv.drawText(r, w / 2, cy + k * nowP.textSize * 1.15f, nowP) }
        val after = cy + (nowRows.size - 1) * nowP.textSize * 1.15f
        if (cur != null && nextLine != null) {
            val f = ((pos - cur.first).toFloat() / (nextLine.first - cur.first).coerceAtLeast(1)).coerceIn(0f, 1f)
            val bw = w * 0.3f; val by = after + nowP.textSize * 0.55f
            cv.drawRoundRect(w / 2 - bw / 2, by, w / 2 + bw / 2, by + 6 * sp, 3 * sp, 3 * sp, track)
            cv.drawRoundRect(w / 2 - bw / 2, by, w / 2 - bw / 2 + bw * f, by + 6 * sp, 3 * sp, 3 * sp, bar)
        }
        cv.drawText(fit(nextLine?.second ?: "", nextP, tw), w / 2, after + nowP.textSize * 1.9f, nextP)
        cv.drawText(fit(lines.getOrNull(i + 2)?.second ?: "", prevP, tw), w / 2, after + nowP.textSize * 1.9f + nextP.textSize * 1.5f, prevP)
    }
}

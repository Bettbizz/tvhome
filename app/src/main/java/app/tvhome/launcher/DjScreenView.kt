package app.tvhome.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Screensaver face "DJ decks" (option 4): the AI DJ's two decks drawn like a DJ console, in the screensaver's dark
 * theme. Each deck has a platter that turns while its song plays, the song, artist, BPM and time left; the mixer in
 * the middle shows each deck's level meter and channel fader and the crossfader, all following the live mix. With
 * no DJ set running, deck A shows what's playing and deck B waits.
 */
class DjScreenView(ctx: Context) : View(ctx) {
    private val dens = resources.displayMetrics.density
    private fun dp(v: Float) = v * dens
    private fun paint(color: String, block: Paint.() -> Unit = {}) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.parseColor(color); block() }
    private fun text(color: String, sp: Float, bold: Boolean = false, track: Float = 0f) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.parseColor(color); textSize = sp * resources.displayMetrics.scaledDensity
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = track
        }

    // dim greys on black like the clock faces; deck A teal, deck B blue
    private val panel = paint("#0D1015")
    private val panelEdge = paint("#1C2129") { style = Paint.Style.STROKE; strokeWidth = dp(1.5f) }
    private val platter = paint("#14181F")
    private val groove = paint("#1E242D") { style = Paint.Style.STROKE; strokeWidth = dp(1f) }
    private val rim = paint("#2A303A") { style = Paint.Style.STROKE; strokeWidth = dp(3f) }
    private val accentA = "#3E8E7E"; private val accentB = "#4F8FB8"
    private val track = paint("#1A1F27")
    private val knob = paint("#6B7280")
    private val knobLine = paint("#0D1015") { strokeWidth = dp(2f) }
    private val header = text("#6E7684", 15f, track = 0.32f)
    private val titleP = text("#D1D5DB", 24f, bold = true)
    private val artistP = text("#7B8494", 18f)
    private val smallP = text("#6E7684", 14f, track = 0.15f)
    private val bpmP = text("#9CA3AF", 16f, bold = true)
    private val labelP = text("#0D1015", 22f, bold = true).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    private val frame = object : Runnable {
        override fun run() { if (isAttachedToWindow) { invalidate(); postOnAnimationDelayed(this, 33) } }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(frame) }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(frame) }

    private class Show(val title: String?, val artist: String?, val bpm: Double?, val pos: Long, val dur: Long,
                       val playing: Boolean, val gain: Float, val level: Float)

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val dj = DjSet.running
        val (a, b, xf) = if (dj) {
            val (da, db, x) = DjSet.decksForScreen()
            Triple(Show(da.title, da.artist, da.bpm, da.progressMs, da.durationMs, da.playing, da.gain, da.level),
                Show(db.title, db.artist, db.bpm, db.progressMs, db.durationMs, db.playing, db.gain, db.level), x)
        } else {
            val np = MusicWatcher.latest
            Triple(Show(np?.title, np?.artist, null, 0, 0, np?.playing == true, 1f, if (np?.playing == true) 0.5f else 0f),
                Show(null, null, null, 0, 0, false, 0f, 0f), 0f)
        }

        // console body
        val m = dp(40f)
        rect.set(m, h * 0.12f, w - m, h - m)
        cv.drawRoundRect(rect, dp(28f), dp(28f), panel)
        cv.drawRoundRect(rect, dp(28f), dp(28f), panelEdge)
        cv.drawText("BIZZFY  AI DJ", m + dp(8f), h * 0.12f - dp(18f), header)
        val clock = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date())
        header.textAlign = Paint.Align.RIGHT
        cv.drawText(if (dj) "LIVE MIX  ·  $clock" else clock, w - m - dp(8f), h * 0.12f - dp(18f), header)
        header.textAlign = Paint.Align.LEFT

        val top = rect.top; val bottom = rect.bottom
        deck(cv, a, "A", accentA, rect.left, w * 0.38f, top, bottom)
        deck(cv, b, "B", accentB, w * 0.62f, rect.right, top, bottom)
        mixer(cv, a, b, xf, w * 0.38f, w * 0.62f, top, bottom)

        val foot = when {
            dj && DjSet.next != null -> "NEXT  ·  ${DjSet.next?.title}"
            dj -> "CHOOSING THE NEXT SONG…"
            else -> "AI DJ IS OFF  ·  MENU › AI DJ TO START A SET"
        }
        smallP.textAlign = Paint.Align.CENTER
        cv.drawText(TextUtils.ellipsize(foot, smallP, w * 0.6f, TextUtils.TruncateAt.END).toString(), w / 2, bottom - dp(22f), smallP)
        smallP.textAlign = Paint.Align.LEFT
    }

    private fun deck(cv: Canvas, s: Show, letter: String, accent: String, x0: Float, x1: Float, top: Float, bottom: Float) {
        val cx = (x0 + x1) / 2
        val r = min((x1 - x0) * 0.32f, (bottom - top) * 0.27f)
        val cy = top + dp(36f) + r
        // platter: grooves, rim, a label that turns at 33 1/3 rpm while the song plays
        cv.drawCircle(cx, cy, r, platter)
        var gr = r * 0.42f
        while (gr < r * 0.96f) { cv.drawCircle(cx, cy, gr, groove); gr += dp(5f) }
        cv.drawCircle(cx, cy, r, rim)
        val label = paint(accent) { alpha = if (s.playing) 230 else 90 }
        cv.drawCircle(cx, cy, r * 0.33f, label)
        val ang = if (s.playing) (SystemClock.uptimeMillis() % 1800L) / 1800.0 * 2 * Math.PI else 0.0
        cv.drawLine(cx + (cos(ang) * r * 0.12f).toFloat(), cy + (sin(ang) * r * 0.12f).toFloat(),
            cx + (cos(ang) * r * 0.31f).toFloat(), cy + (sin(ang) * r * 0.31f).toFloat(), knobLine)
        cv.drawText(letter, cx, cy + labelP.textSize * 0.35f, labelP)
        // the stylus on the edge of the record
        val arm = paint(if (s.playing) "#8B95A5" else "#3A4150") { strokeWidth = dp(4f); strokeCap = Paint.Cap.ROUND }
        cv.drawLine(cx + r * 1.05f, cy - r * 0.95f, cx + r * 0.55f, cy - r * 0.15f, arm)

        // song, artist, BPM, time left, progress
        val tx = x0 + dp(36f); val tw = x1 - x0 - dp(72f)
        var y = cy + r + dp(48f)
        val title = s.title ?: if (letter == "B") "Waiting for the next song" else "Nothing playing"
        cv.drawText(TextUtils.ellipsize(title, titleP, tw, TextUtils.TruncateAt.END).toString(), tx, y, titleP)
        y += dp(30f)
        cv.drawText(TextUtils.ellipsize(s.artist ?: "", artistP, tw * 0.7f, TextUtils.TruncateAt.END).toString(), tx, y, artistP)
        bpmP.textAlign = Paint.Align.RIGHT
        bpmP.color = Color.parseColor(if (s.bpm != null) accent else "#4B5563")
        cv.drawText(s.bpm?.let { "${it.toInt()} BPM" } ?: "— BPM", tx + tw, y, bpmP)
        bpmP.textAlign = Paint.Align.LEFT
        y += dp(22f)
        rect.set(tx, y, tx + tw, y + dp(6f))
        cv.drawRoundRect(rect, dp(3f), dp(3f), track)
        if (s.dur > 0) {
            val f = (s.pos.toFloat() / s.dur).coerceIn(0f, 1f)
            rect.set(tx, y, tx + tw * f, y + dp(6f))
            cv.drawRoundRect(rect, dp(3f), dp(3f), paint(accent))
            val left = ((s.dur - s.pos) / 1000).coerceAtLeast(0)
            smallP.textAlign = Paint.Align.RIGHT
            cv.drawText("-${left / 60}:${"%02d".format(left % 60)}", tx + tw, y + dp(28f), smallP)
            smallP.textAlign = Paint.Align.LEFT
            val el = s.pos / 1000
            cv.drawText("${el / 60}:${"%02d".format(el % 60)}", tx, y + dp(28f), smallP)
        }
    }

    private fun mixer(cv: Canvas, a: Show, b: Show, xf: Float, x0: Float, x1: Float, top: Float, bottom: Float) {
        val cx = (x0 + x1) / 2
        val mTop = top + dp(48f); val mBot = bottom - dp(150f)
        // level meters (segments) and channel faders for A (left) and B (right)
        for ((i, s) in listOf(a, b).withIndex()) {
            val mx = cx + (if (i == 0) -1 else 1) * dp(64f)
            val segs = 16
            val segH = (mBot - mTop) / segs
            val lit = (s.level * segs * 1.6f).toInt().coerceAtMost(segs)
            for (k in 0 until segs) {
                val on = k < lit
                val col = when { k >= segs - 2 -> "#B4534A"; k >= segs - 5 -> "#B8923E"; else -> if (i == 0) accentA else accentB }
                val p = paint(if (on) col else "#181C23")
                rect.set(mx - dp(9f), mBot - (k + 1) * segH + dp(2f), mx + dp(9f), mBot - k * segH)
                cv.drawRoundRect(rect, dp(2f), dp(2f), p)
            }
            // fader: track and a knob at the deck's gain
            val fx = cx + (if (i == 0) -1 else 1) * dp(24f)
            rect.set(fx - dp(3f), mTop, fx + dp(3f), mBot)
            cv.drawRoundRect(rect, dp(3f), dp(3f), track)
            val ky = mBot - (mBot - mTop) * s.gain
            rect.set(fx - dp(16f), ky - dp(9f), fx + dp(16f), ky + dp(9f))
            cv.drawRoundRect(rect, dp(4f), dp(4f), knob)
            cv.drawLine(fx - dp(12f), ky, fx + dp(12f), ky, knobLine)
            smallP.textAlign = Paint.Align.CENTER
            cv.drawText(if (i == 0) "A" else "B", fx, mBot + dp(26f), smallP)
        }
        // crossfader
        val cy = bottom - dp(84f)
        val half = (x1 - x0) * 0.32f
        rect.set(cx - half, cy - dp(3f), cx + half, cy + dp(3f))
        cv.drawRoundRect(rect, dp(3f), dp(3f), track)
        val kx = cx - half + 2 * half * xf
        rect.set(kx - dp(12f), cy - dp(16f), kx + dp(12f), cy + dp(16f))
        cv.drawRoundRect(rect, dp(4f), dp(4f), knob)
        cv.drawLine(kx, cy - dp(12f), kx, cy + dp(12f), knobLine)
        cv.drawText("CROSSFADER", cx, cy + dp(40f), smallP)
        smallP.textAlign = Paint.Align.LEFT
    }
}

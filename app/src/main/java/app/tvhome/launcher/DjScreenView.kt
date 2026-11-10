package app.tvhome.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Screensaver face "DJ decks" (option 4): the analog clock face doubled, one dial per AI DJ deck, in the clock's own
 * dim greys on black, with the date and the time (as on the digital clock face) above them. On each dial the thick hand is how far through its song the deck is (a full turn is the whole
 * song) and the thin coloured hand sweeps once per bar at the song's tempo. Under it: song, artist, BPM and time
 * left. A deck fading out dims and the one fading in brightens; a thin crossfader sits between them. With no DJ set
 * running, the left dial shows what's playing and the right one waits.
 */
class DjScreenView(ctx: Context) : View(ctx) {
    private val dens = resources.displayMetrics.density
    private fun dp(v: Float) = v * dens
    private fun paint(color: String, block: Paint.() -> Unit = {}) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.parseColor(color); strokeCap = Paint.Cap.ROUND; block() }
    private fun text(color: String, sp: Float, bold: Boolean = false, track: Float = 0f) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.parseColor(color); textSize = sp * resources.displayMetrics.scaledDensity
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = track; textAlign = Paint.Align.CENTER
        }

    // the analog clock's colours (InputSwitchService.AnalogClockView)
    private val dial = paint("#30363F") { style = Paint.Style.STROKE; strokeWidth = dp(3f) }
    private val tick = paint("#3A4150")
    private val songHand = paint("#5B6472") { strokeWidth = dp(8f) }
    private val dot = paint("#6B7280")
    private val accent = arrayOf("#3E8E7E", "#4F7FA8")
    private val kicker = text("#6E7684", 21f, track = 0.32f)
    private val titleP = text("#8B95A5", 24f, bold = true)
    private val artistP = text("#6B7280", 19f)
    private val infoP = text("#5B6472", 16f, track = 0.12f)
    private val riddimP = text("#3E8E7E", 17f, bold = true, track = 0.14f)
    private val nextP = text("#4B5563", 16f, track = 0.15f)
    // the digital clock face's time: bold, dim grey
    private val timeP = text("#4B5563", 64f, bold = true)
    private val fader = paint("#262B33") { strokeWidth = dp(3f) }
    private val hubFill = paint("#000000")
    private val hubRing = paint("#30363F") { style = Paint.Style.STROKE; strokeWidth = dp(2f) }
    private val bpmBig = text("#8B95A5", 26f, bold = true)
    private val bpmSmall = text("#5B6472", 11f, track = 0.2f)
    // the time-left ring on the dial's border
    private val ringP = paint("#3E8E7E") { style = Paint.Style.STROKE; strokeWidth = dp(5f); strokeCap = Paint.Cap.BUTT }
    private val ringBox = android.graphics.RectF()

    private val frame = object : Runnable {
        override fun run() { if (isAttachedToWindow) { invalidate(); postOnAnimationDelayed(this, 33) } }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(frame) }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(frame) }

    private class Show(val title: String?, val artist: String?, val bpm: Double?, val pos: Long, val dur: Long,
                       val playing: Boolean, val gain: Float, val beatBpm: Double = 0.0, val downbeatAt: Long = 0L,
                       val riddim: String? = null, val outAt: Long = 0L)

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val dj = DjSet.running
        val shows: List<Show>
        val xf: Float
        if (dj) {
            val (da, db, x) = DjSet.decksForScreen()
            shows = listOf(da, db).map { Show(it.title, it.artist, it.bpm, it.progressMs, it.durationMs, it.playing, it.gain, it.beatBpm, it.downbeatAt, it.riddim, it.outAtMs) }
            xf = x
        } else {
            val np = MusicWatcher.latest
            shows = listOf(Show(np?.title, np?.artist, null, 0, 0, np?.playing == true, 1f), Show(null, null, null, 0, 0, false, 0f))
            xf = 0f
        }

        // date on top, like the clock faces
        val date = android.text.format.DateFormat.getLongDateFormat(context).format(java.util.Date()).uppercase()
        cv.drawText(if (dj) "$date  ·  AI DJ" else date, w / 2, h * 0.08f, kicker)
        cv.drawText(android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date()), w / 2, h * 0.08f + timeP.textSize * 1.05f, timeP)

        val r = min(w * 0.16f, h * 0.24f)
        val cy = h * 0.49f
        val centers = listOf(w * 0.29f, w * 0.71f)
        for (i in 0..1) drawDeck(cv, shows[i], i, centers[i], cy, r, w * 0.36f)

        // crossfader between the dials
        val fx0 = w * 0.44f; val fx1 = w * 0.56f
        cv.drawLine(fx0, cy, fx1, cy, fader)
        cv.drawCircle(fx0 + (fx1 - fx0) * xf, cy, dp(6f), dot)

        val foot = when {
            dj && DjSet.next != null -> "NEXT  ·  ${DjSet.next?.title}"
            dj -> ""
            else -> "AI DJ IS OFF  ·  MENU › AI DJ"
        }
        if (foot.isNotEmpty()) cv.drawText(TextUtils.ellipsize(foot, nextP, w * 0.6f, TextUtils.TruncateAt.END).toString(), w / 2, h * 0.95f, nextP)

        // party requests: the guests' page as a QR code in the corner while a set plays (Party)
        // (top right, clear of the decks' song names, which ran under it bottom right), with the address to type: a
        // scanner app's own browser may not be allowed onto the home network, Chrome is
        if (dj) qr()?.let { q ->
            val side = h * 0.17f
            val x = w - side - w * 0.04f; val y = h * 0.05f
            qrBox.set(x, y, x + side, y + side)
            cv.drawBitmap(q, null, qrBox, qrPaint)
            cv.drawText("REQUEST A SONG", x + side / 2, y + side + infoP.textSize * 1.6f, infoP)
            qrFor?.let { cv.drawText(it.removePrefix("http://"), x + side / 2, y + side + infoP.textSize * 3.0f, infoP) }
        }
    }

    private val qrBox = android.graphics.RectF()
    private val qrPaint = Paint().apply { isFilterBitmap = false; alpha = 230 }
    private var qrFor: String? = null
    private var qrBmp: android.graphics.Bitmap? = null
    private var qrCheckedAt = 0L

    /** The party page's QR code (dim grey on black, like the rest of the face), made again if the address changes. */
    private fun qr(): android.graphics.Bitmap? {
        val now = SystemClock.uptimeMillis()
        if (now - qrCheckedAt < 30_000 && qrFor != null) return qrBmp
        qrCheckedAt = now
        val url = Party.url() ?: return qrBmp
        if (url == qrFor) return qrBmp
        qrBmp = try {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0,
                mapOf(com.google.zxing.EncodeHintType.MARGIN to 2))
            val b = android.graphics.Bitmap.createBitmap(m.width, m.height, android.graphics.Bitmap.Config.ARGB_8888)
            for (yy in 0 until m.height) for (xx in 0 until m.width) b.setPixel(xx, yy, if (m.get(xx, yy)) Color.BLACK else Color.parseColor("#8B95A5"))
            b
        } catch (_: Exception) { null }
        qrFor = url
        return qrBmp
    }

    private fun drawDeck(cv: Canvas, s: Show, i: Int, cx: Float, cy: Float, r: Float, textW: Float) {
        // a deck fading out dims, the one coming in brightens
        val a = (70 + 185 * s.gain.coerceIn(0f, 1f)).toInt()
        dial.alpha = a; tick.alpha = a; songHand.alpha = a; dot.alpha = a
        cv.drawCircle(cx, cy, r, dial)
        // time left before the next song starts coming in: a full ring that empties clockwise from 12 o'clock
        if (s.outAt > 0 && s.dur > 0) {
            val gone = (s.pos.toDouble() / s.outAt).coerceIn(0.0, 1.0).toFloat()
            if (gone < 1f) {
                ringP.color = Color.parseColor(accent[i]); ringP.alpha = a
                ringBox.set(cx - r, cy - r, cx + r, cy + r)
                cv.drawArc(ringBox, -90f + 360f * gone, 360f * (1f - gone), false, ringP)
            }
        }
        for (k in 0 until 12) {
            val ang = Math.toRadians(k * 30.0)
            val quarter = k % 3 == 0
            val inner = if (quarter) r * 0.84f else r * 0.90f
            tick.strokeWidth = dp(if (quarter) 4f else 2f)
            cv.drawLine(cx + sin(ang).toFloat() * inner, cy - cos(ang).toFloat() * inner,
                cx + sin(ang).toFloat() * r * 0.97f, cy - cos(ang).toFloat() * r * 0.97f, tick)
        }
        // thick hand: how far through the song
        if (s.dur > 0) {
            val pa = Math.toRadians(360.0 * (s.pos.toDouble() / s.dur).coerceIn(0.0, 1.0))
            cv.drawLine(cx, cy, cx + sin(pa).toFloat() * r * 0.62f, cy - cos(pa).toFloat() * r * 0.62f, songHand)
        }
        // thin hand: once round per bar, pointing straight up on each real downbeat as the engine hears it, so two
        // hands moving together means the beats are together (without a measurement: the song's BPM, a record's
        // 33 rpm without either)
        if (s.playing) {
            val bpm = if (s.beatBpm > 0) s.beatBpm else s.bpm ?: 0.0
            val period = if (bpm > 0) 4 * 60000.0 / bpm else 1800.0
            val since = if (s.downbeatAt > 0) SystemClock.uptimeMillis() - s.downbeatAt else SystemClock.uptimeMillis()
            val ba = 2 * Math.PI * (Math.floorMod(since, period.toLong()) / period)
            val beat = paint(accent[i]) { strokeWidth = dp(2f); alpha = a }
            cv.drawLine(cx - sin(ba).toFloat() * r * 0.12f, cy + cos(ba).toFloat() * r * 0.12f,
                cx + sin(ba).toFloat() * r * 0.88f, cy - cos(ba).toFloat() * r * 0.88f, beat)
        }
        // the hub: the deck's BPM on a small dark disc where the hands meet
        val hubR = r * 0.2f
        cv.drawCircle(cx, cy, hubR, hubFill)
        hubRing.alpha = a; cv.drawCircle(cx, cy, hubR, hubRing)
        bpmBig.alpha = a; bpmSmall.alpha = a
        // the tempo as heard now (after any speed change), to a tenth, so two matched decks show the same number
        cv.drawText(if (s.beatBpm > 0) "%.1f".format(s.beatBpm) else s.bpm?.let { "${it.roundToInt()}" } ?: "—", cx, cy + bpmBig.textSize * 0.3f, bpmBig)
        cv.drawText("BPM", cx, cy + bpmBig.textSize * 0.3f + bpmSmall.textSize * 1.25f, bpmSmall)

        // song, artist and time left under the dial
        titleP.alpha = a; artistP.alpha = a; infoP.alpha = a
        var y = cy + r + dp(52f)
        val title = s.title?.takeIf { it.isNotBlank() } ?: if (s.playing || s.dur > 0) "Unknown song" else if (i == 1) "—" else "Nothing playing"
        cv.drawText(TextUtils.ellipsize(title, titleP, textW, TextUtils.TruncateAt.END).toString(), cx, y, titleP)
        y += dp(30f)
        s.artist?.let { cv.drawText(TextUtils.ellipsize(it, artistP, textW, TextUtils.TruncateAt.END).toString(), cx, y, artistP) }
        y += dp(28f)
        // the riddim (when the song is on one), in the deck's colour, then the time left
        s.riddim?.let {
            riddimP.color = Color.parseColor(accent[i]); riddimP.alpha = a
            cv.drawText(TextUtils.ellipsize(it.uppercase(), riddimP, textW, TextUtils.TruncateAt.END).toString(), cx, y, riddimP)
            y += dp(26f)
        }
        val info = if (s.dur > 0) ((s.dur - s.pos) / 1000).coerceAtLeast(0).let { "-${it / 60}:${"%02d".format(it % 60)}" } else ""
        if (info.isNotEmpty()) cv.drawText(info, cx, y, infoP)
    }
}

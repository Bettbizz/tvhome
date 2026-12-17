package app.tvhome.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The "Orbit" screensaver face: the Orbit home screen reduced to a slow clock. Same palette as the dial
 * (#0c0d11 background, warm accent glow, three orbit rings, ticks that drift round, the five pills) with the
 * time in the middle. It is an extra choice in Settings > Screensaver style; the analog, digital, now-playing
 * and DJ faces are untouched.
 */
internal class OrbitScreensaverView(context: Context) : View(context) {

    private val bg = 0xFF0C0D11.toInt()
    private val fg = 0xFFF3F1EC.toInt()
    private val muted = 0xFF8A8F99.toInt()
    private val accent = 0xFFFFB547.toInt()
    private val items = listOf(
        "Live 24/7" to 0xFFFFB547.toInt(),
        "Movies" to 0xFF7CA6FF.toInt(),
        "Series" to 0xFFFF7A6B.toInt(),
        "Apps" to 0xFF7CF2C1.toInt(),
        "Radio" to 0xFFC79BFF.toInt()
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mono = Typeface.MONOSPACE
    private val heavy = Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private val density = resources.displayMetrics.density
    private var lastMinute = -1

    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            invalidate()
            postOnAnimationDelayed(this, 50)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(ticker)
    }

    private fun alpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).roundToInt() shl 24)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f

        // Background + warm radial glow, like the dial
        canvas.drawColor(bg)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, h * 0.72f,
            intArrayOf(alpha(accent, 0.16f), alpha(accent, 0.05f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // Three faint concentric orbit rings
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, density)
        val rings = listOf(0.37f to 0.14f, 0.48f to 0.10f, 0.60f to 0.07f)
        for ((r, a) in rings) {
            paint.color = alpha(accent, a)
            canvas.drawCircle(cx, cy, h * r, paint)
        }

        // Lens ring around the clock
        paint.color = alpha(accent, 0.55f)
        canvas.drawCircle(cx, cy, h * 0.20f, paint)

        // Tick ring, drifting slowly so the screen stays alive without being busy
        val spin = (android.os.SystemClock.uptimeMillis() / 1000f) * 4f   // degrees, one turn every 90 s
        val itemRadius = h * 0.37f
        paint.style = Paint.Style.FILL
        var deg = 0
        while (deg < 360) {
            val angle = deg - spin
            val major = deg % 30 == 0
            val len = h * if (major) 0.022f else 0.012f
            val thick = h * if (major) 0.0032f else 0.0022f
            paint.color = if (major) accent else alpha(accent, 0.30f)
            canvas.save()
            canvas.rotate(angle, cx, cy)
            canvas.drawRect(cx + itemRadius, cy - thick / 2f, cx + itemRadius + len, cy + thick / 2f, paint)
            canvas.restore()
            deg += 10
        }

        // The five items as quiet pills, each in its own accent
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = medium
        textPaint.textSize = h * 0.028f
        val pillH = h * 0.062f
        val fm = textPaint.fontMetrics
        for ((k, item) in items.withIndex()) {
            val rad = Math.toRadians((k * 72f - 90f).toDouble())
            val px = cx + itemRadius * cos(rad).toFloat()
            val py = cy + itemRadius * sin(rad).toFloat()
            val textW = textPaint.measureText(item.first)
            val pillW = max(h * 0.19f, textW + h * 0.045f)
            val rect = RectF(px - pillW / 2f, py - pillH / 2f, px + pillW / 2f, py + pillH / 2f)
            paint.style = Paint.Style.FILL
            paint.color = 0xFF121419.toInt()
            canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = max(1f, density)
            paint.color = alpha(item.second, 0.30f)
            val inset = paint.strokeWidth / 2f
            canvas.drawRoundRect(RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset),
                pillH / 2f, pillH / 2f, paint)
            textPaint.color = 0xFF6F7175.toInt()
            canvas.drawText(item.first, px, py - (fm.ascent + fm.descent) / 2f, textPaint)
        }

        // Clock in the middle: kicker, time, date
        val cal = Calendar.getInstance()
        val minute = cal.get(Calendar.MINUTE)
        if (minute != lastMinute) {
            lastMinute = minute
        }
        val hh = "%02d".format(cal.get(Calendar.HOUR_OF_DAY))
        val mm = "%02d".format(minute)
        val date = java.text.SimpleDateFormat("EEEE, d MMMM", java.util.Locale.getDefault())
            .format(cal.time).uppercase()

        textPaint.typeface = mono
        textPaint.textSize = h * 0.022f
        textPaint.letterSpacing = 0.18f
        textPaint.color = accent
        canvas.drawText("HOME · BIZZFY TV", cx, cy - h * 0.105f, textPaint)

        textPaint.letterSpacing = 0f
        textPaint.typeface = heavy
        textPaint.textSize = h * 0.155f
        textPaint.color = fg
        val timeFm = textPaint.fontMetrics
        canvas.drawText("$hh:$mm", cx, cy - (timeFm.ascent + timeFm.descent) / 2f + h * 0.012f, textPaint)

        textPaint.typeface = mono
        textPaint.textSize = h * 0.020f
        textPaint.letterSpacing = 0.14f
        textPaint.color = muted
        canvas.drawText(date, cx, cy + h * 0.105f, textPaint)
    }
}

package app.tvhome.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import kotlin.math.min

/**
 * The opening logo: a short animated Bizzfy mark, shown once per launcher process (a real cold start -
 * at boot, or the first time Home is drawn after the app was killed), drawn straight over the home UI
 * and faded out after ~2.4 s.
 *
 * The mark is the brand's two arcs + dot: the arcs sweep in from the left in the blue-to-green brand
 * gradient, the dot pops in, a sparkle flashes at the right tip, then the "Bizzfy TV" wordmark rises
 * with a thin accent line under it. Everything is Canvas drawing, so it needs no image assets and sits
 * cleanly on black; the whole view (black background included) fades out to reveal the home screen.
 *
 * Any remote press finishes it immediately ([finishNow]), and MainActivity swallows keys while it is up
 * so a press cannot leak through to a tile behind it. [onDone] runs once the view has removed itself.
 */
class LaunchLogoView(context: Context, private val onDone: () -> Unit) : View(context) {

    private val blue = Color.parseColor("#2F7BFF")
    private val green = Color.parseColor("#6FE04A")

    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val word = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        letterSpacing = 0.02f
    }

    private val arc = RectF()
    private val splashPath = Path()
    private var t = 0f
    private var finished = false

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400L
        addUpdateListener { a ->
            t = a.animatedValue as Float
            // The fade-out takes the black background with it, revealing the home screen underneath
            alpha = 1f - seg(t, 0.88f, 1f)
            invalidate()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = finish()
        })
    }

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        isFocusable = false
    }

    /** Show it. Call after the view is attached. */
    fun start() {
        if (!animator.isStarted) animator.start()
    }

    /** Any remote press (or a touchpad tap) skips straight to the end. */
    fun finishNow() {
        if (finished) return
        if (animator.isRunning) animator.end() else finish()
    }

    private fun finish() {
        if (finished) return
        finished = true
        (parent as? android.view.ViewGroup)?.removeView(this)
        onDone()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (!finished) animator.cancel()
    }

    // --- animation helpers -------------------------------------------------

    /** How far p is through the [a]..[b] slice of the timeline, clamped to 0..1. */
    private fun seg(p: Float, a: Float, b: Float): Float = ((p - a) / (b - a)).coerceIn(0f, 1f)

    /** Decelerating ease (no overshoot). */
    private fun easeOut(x: Float): Float = 1f - (1f - x) * (1f - x)

    /** Quick pop: rises to 1 with a small overshoot then settles. */
    private fun pop(x: Float): Float {
        val back = 1.9f
        val u = x - 1f
        return (u * u * ((back + 1f) * u + back) + 1f).coerceAtLeast(0f)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val unit = min(w, h)
        val cx = w / 2f
        val markCy = h / 2f - unit * 0.10f

        val outerR = unit * 0.115f
        val innerR = outerR * 0.60f
        val reveal = (1f - seg(t, 0.88f, 1f))

        // Soft brand glow behind the mark
        val glowIn = easeOut(seg(t, 0.02f, 0.34f))
        if (glowIn > 0f) {
            val gr = unit * 0.42f
            glow.shader = RadialGradient(
                cx, markCy, gr,
                intArrayOf(Color.argb((44 * glowIn * reveal).toInt(), 60, 140, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, markCy, gr, glow)
        }

        // The two arcs sweep in from the left
        val a = easeOut(seg(t, 0.06f, 0.44f))
        if (a > 0f) {
            mark.strokeWidth = unit * 0.017f
            mark.shader = LinearGradient(cx - outerR, 0f, cx + outerR, 0f, blue, green, Shader.TileMode.CLAMP)
            mark.alpha = (255 * min(1f, a * 2.2f) * reveal).toInt()
            for (r in floatArrayOf(outerR, innerR)) {
                arc.set(cx - r, markCy - r, cx + r, markCy + r)
                canvas.drawArc(arc, 187f, 166f * a, false, mark)
            }
        }

        // The dot pops at the arcs' centre
        val d = pop(seg(t, 0.38f, 0.56f))
        if (d > 0f) {
            solid.color = green
            solid.alpha = (255 * reveal).toInt()
            canvas.drawCircle(cx, markCy, unit * 0.022f * d, solid)
        }

        // Sparkle at the right tip
        val s = seg(t, 0.50f, 0.68f)
        if (s > 0f) {
            val twinkle = if (s < 0.6f) s / 0.6f else 1f - (s - 0.6f) / 0.4f * 0.25f
            solid.color = Color.WHITE
            solid.alpha = (230 * twinkle * reveal).toInt()
            val sx = cx + outerR * 0.94f
            val sy = markCy - outerR * 0.62f
            sparkle(canvas, sx, sy, unit * 0.030f * twinkle, solid)
        }

        // Wordmark: "Bizzfy" in white, "TV" in brand green, rising into place
        val wp = easeOut(seg(t, 0.46f, 0.70f))
        val wordSize = unit * 0.082f
        word.textSize = wordSize
        val baseY = markCy + outerR + unit * 0.16f + (1f - wp) * unit * 0.035f
        val w1 = word.measureText("Bizzfy")
        val gap = wordSize * 0.26f
        val w2 = word.measureText("TV")
        val total = w1 + gap + w2
        if (wp > 0f) {
            word.alpha = (255 * wp * reveal).toInt()
            word.color = Color.WHITE
            canvas.drawText("Bizzfy", cx - total / 2f, baseY, word)
            word.color = green
            canvas.drawText("TV", cx - total / 2f + w1 + gap, baseY, word)
        }

        // Thin accent line growing from the middle
        val lp = easeOut(seg(t, 0.58f, 0.78f))
        if (lp > 0f) {
            val half = total * 0.46f * lp
            solid.shader = LinearGradient(cx - half, 0f, cx + half, 0f, blue, green, Shader.TileMode.CLAMP)
            solid.alpha = (200 * lp * reveal).toInt()
            val ly = baseY + unit * 0.052f
            canvas.drawRoundRect(cx - half, ly, cx + half, ly + unit * 0.006f, unit * 0.003f, unit * 0.003f, solid)
        }
    }

    /** A four-point twinkle: concave star, drawn filled. */
    private fun sparkle(canvas: Canvas, x: Float, y: Float, r: Float, paint: Paint) {
        val k = r * 0.16f
        splashPath.reset()
        splashPath.moveTo(x, y - r)
        splashPath.quadTo(x + k, y - k, x + r, y)
        splashPath.quadTo(x + k, y + k, x, y + r)
        splashPath.quadTo(x - k, y + k, x - r, y)
        splashPath.quadTo(x - k, y - k, x, y - r)
        splashPath.close()
        canvas.drawPath(splashPath, paint)
    }
}

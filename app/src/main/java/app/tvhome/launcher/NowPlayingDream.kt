package app.tvhome.launcher

import android.graphics.Color
import android.graphics.Typeface
import android.service.dreams.DreamService
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The TV's screensaver (a "dream"): when the TV goes idle it shows the song playing on Spotify — big title, artist
 * and moving bars — instead of a blank screen. Falls back to a clock when nothing is playing. Set as the active
 * screensaver through adb (settings secure screensaver_components).
 */
class NowPlayingDream : DreamService() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var kicker: TextView
    private var bars: List<android.view.View> = emptyList()

    private val listener: (TvSystem.NowPlaying?) -> Unit = { render(it) }
    private val tick = object : Runnable {
        override fun run() {
            bars.forEach { it.animate().scaleY((0.2 + Math.random() * 0.8).toFloat()).setDuration(260).start() }
            main.postDelayed(this, 280)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = false

        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        kicker = TextView(this).apply {
            setTextColor(Color.parseColor("#7DD3FC")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.2f
        }
        title = TextView(this).apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            typeface = Typeface.DEFAULT_BOLD; maxLines = 2
        }
        artist = TextView(this).apply {
            setTextColor(Color.parseColor("#B3FFFFFF")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); maxLines = 1
        }
        val barRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
            bars = (0 until 5).map {
                android.view.View(this@NowPlayingDream).apply {
                    setBackgroundColor(Color.parseColor("#22C55E")); pivotY = dp(36).toFloat()
                }
            }
            bars.forEachIndexed { i, b -> addView(b, LinearLayout.LayoutParams(dp(6), dp(36)).apply { if (i > 0) leftMargin = dp(5) }) }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.START
            setPadding(dp(64), dp(64), dp(64), dp(64))
            addView(barRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(28) })
            addView(kicker); addView(title); addView(artist)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0A0D14")); addView(col)
        }
        setContentView(root)
        MusicWatcher.start(this)
        MusicWatcher.addListener(listener)
    }

    private fun render(np: TvSystem.NowPlaying?) {
        if (np != null && np.playing) {
            kicker.text = "NOW PLAYING · ${WatchListen.appLabel(this, np.pkg).uppercase()}"
            title.text = np.title ?: WatchListen.appLabel(this, np.pkg)
            artist.text = np.artist ?: ""
            bars.forEach { it.visibility = android.view.View.VISIBLE }
            main.removeCallbacks(tick); main.post(tick)
        } else {
            // Nothing playing: a simple clock
            kicker.text = "BIZZFY TV"
            title.text = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date())
            artist.text = android.text.format.DateFormat.getLongDateFormat(this).format(java.util.Date())
            bars.forEach { it.visibility = android.view.View.GONE }
            main.removeCallbacks(tick)
            main.postDelayed({ render(MusicWatcher.latest) }, 30_000)
        }
    }

    override fun onDetachedFromWindow() {
        MusicWatcher.removeListener(listener)
        main.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }
}

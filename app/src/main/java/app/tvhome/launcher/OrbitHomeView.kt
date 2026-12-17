package app.tvhome.launcher

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** One of the five things on the Orbit dial. Accent is the item's own colour (#ffb547, #7ca6ff...). */
internal class OrbitItem(val label: String, val accent: Int)

/** One card in the "Trending now" strip under the Continue row. */
internal class OrbitTrend(val title: String, val imageUrl: String?)

/** One live (or just finished) match in the scores line under Continue. */
internal class OrbitScore(
    val league: String,
    val badge: String?,
    val home: String,
    val away: String,
    val homeLogo: String?,
    val awayLogo: String?,
    val homeScore: Int,
    val awayScore: Int,
    val minute: String,
    val kickoff: String,
    val live: Boolean,
    val upcoming: Boolean
)

/** One tile in the Apps view grid. */
internal class OrbitApp(
    val label: String,
    val category: String,
    val used: String,
    val accent: Int,
    val pkg: String,
    val favorite: Boolean = false
)

/** What the top-left PiP card shows: the streaming app the viewer just left, what was playing and how far in. */
internal class OrbitPip(
    val appLabel: String,
    val title: String,
    val timeText: String,
    val percent: Int,
    val imageUrl: String?,
    val icon: android.graphics.drawable.Drawable?
)

/**
 * The "Orbit" home style: docs/designs/orbit.html and updatedorbit.html rebuilt with Android views.
 *
 * Two views share the screen, as in the design:
 *  - the dial (left: hub, continue row, 3-card trending strip; right: spinning dial), and
 *  - the Apps view (left: focused app name and Open/Back; right: 4-column grid of every installed app).
 *
 * Nothing here knows about apps or channels: the launcher sets the items, metas, trending, continue row and apps,
 * and receives callbacks, so the same wiring the other home styles use runs from this screen too.
 */
internal class OrbitHomeView(context: Context) : FrameLayout(context) {

    companion object {
        val BG = 0xFF0C0D11.toInt()
        val FG = 0xFFF3F1EC.toInt()
        val MUTED = 0xFF8A8F99.toInt()
        val SCORE_LIVE = 0xFFFF5A52.toInt()
        private const val STATUS_MS = 2400L
        private const val TREND_MS = 10_000L
        private const val SCORE_MS = 5_000L
        private const val SCORE_ROWS = 4
        private const val GRID_COLS = 4
        private const val GRID_ROWS = 3
        private val EASE = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)

        /**
         * True while the PiP card is actually playing a stream. The in-app screensaver checks this and stays
         * away: a clock over a video you are still watching is worse than no screensaver.
         */
        @Volatile var pipPlaying = false
    }

    // Dial layer
    private val dialLayer = FrameLayout(context)
    private val dial = OrbitDialView(context)
    private val hub = LinearLayout(context)
    private val kicker = TextClock(context)
    private val counter = TextView(context)
    private val title = TextView(context)
    private val meta = TextView(context)
    private val contBlock = LinearLayout(context)
    private val contLabel = TextView(context)
    private val contBar = LinearLayout(context)
    private val contFill = View(context)
    private val contRest = View(context)
    private val contTime = TextView(context)

    // Live scores (Option A): up to four rows under the Continue row — two for matches playing now
    // (they fall back to finished ones when nothing is live), one for finished, one for what is next.
    private val scoreBlock = LinearLayout(context)
    private val scoreDot = View(context)
    private val scoreHead = TextView(context)
    private val scoreRows = ArrayList<ScoreRow>()
    private val scoreTicks = ArrayList<Runnable>()
    private var anyLive = false
    private val trendBlock = LinearLayout(context)
    private val trendKicker = TextView(context)
    private val bleedPanel = FrameLayout(context)
    private val featureImage = ImageView(context)
    private val featureScrim = View(context)
    private val featureLabel = TextView(context)
    private val featureDots = LinearLayout(context)
    private val featureDotViews = ArrayList<View>()
    private val hint = TextView(context)
    // The accent ring around the Continue block while it has the highlight (drawn over the hub, so the
    // text keeps the 6% left edge it shares with the title above it).
    private val contFocusRing = View(context)
    private var contFocused = false
    private var trendFocused = false
    private var continueActionable = false

    // PiP card (top-left of the dial layer, only while a streaming app was just playing)
    private val pipRoot = FrameLayout(context)
    private val pipVideo = androidx.media3.ui.PlayerView(context)
    private var pipPlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private val pipImage = ImageView(context)
    private val pipScrim = View(context)
    private val pipFrame = View(context)

    private val pipTag = TextView(context)
    private val pipMeta = TextView(context)
    private val pipBarTrack = View(context)
    private val pipBarFill = View(context)
    private var pipShown = false
    private var pipFocused = false
    private var pipTitle = ""
    private var pipFallbackDurationMs = 0L
    private var pipLive = false
    // Fullscreen PiP: the same card (and the same ExoPlayer) grows to fill the screen, then shrinks
    // back. Nothing is rebuilt, so the picture never stops.
    private var pipExpanded = false
    private var pipRectAnim: ValueAnimator? = null
    private var pipCardL = 0
    private var pipCardT = 0
    private var pipCardW = 0
    private var pipCardH = 0
    private var pipTagVis = View.VISIBLE
    private var pipMetaVis = View.VISIBLE
    private var pipScrimVis = View.VISIBLE
    private var pipBarTrackVis = View.VISIBLE
    private var pipBarFillVis = View.VISIBLE
    private val pipTick = object : Runnable {
        override fun run() {
            val p = pipPlayer ?: return
            if (!pipShown) return
            val pos = runCatching { p.currentPosition }.getOrDefault(0L)
            val raw = runCatching { p.duration }.getOrDefault(0L)
            val dur = when {
                pipLive -> 0L
                raw > 0L && raw != androidx.media3.common.C.TIME_UNSET -> raw
                else -> pipFallbackDurationMs
            }
            applyPipProgress(pos, dur)
            handler.postDelayed(this, 1_000L)
        }
    }

    // Apps layer
    private val appsView = FrameLayout(context)
    private val appsGlow = OrbitGlowView(context)
    private val appsHub = LinearLayout(context)
    private val apKicker = TextView(context)
    private val apCount = TextView(context)
    private val apName = TextView(context)
    private val apCat = TextView(context)
    private val apOpen = TextView(context)
    private val apBack = TextView(context)
    private val apUsed = TextView(context)
    private val gridWrap = FrameLayout(context)
    private val gridInner = FrameLayout(context)
    private val appsHint = TextView(context)

    // Settings layer
    private val settingsView = FrameLayout(context)
    private val setGlow = OrbitGlowView(context)
    private val setHub = LinearLayout(context)
    private val setKicker = TextView(context)
    private val setName = TextView(context)
    private val setSub = TextView(context)
    private val setBack = TextView(context)
    private val setList = LinearLayout(context)
    private val setHint = TextView(context)
    private val setRows = ArrayList<SettingRow>()

    private val status = TextView(context)
    private val handler = Handler(Looper.getMainLooper())

    private val metaByIndex = HashMap<Int, String>()
    private var lastW = 0
    private var lastH = 0
    private var trendVisible = true

    // Trending strip state
    private var trendItems: List<OrbitTrend> = emptyList()
    private var trendStart = 0
    private val trendTick = object : Runnable {
        override fun run() {
            if (isAttachedToWindow && trendItems.size > 1 && !appsOpen && !settingsOpen && !trendFocused) advanceTrend()
            handler.postDelayed(this, TREND_MS)
        }
    }

    // Apps grid state
    private var orbitApps: List<OrbitApp> = emptyList()
    private var orbitMusic: List<OrbitApp> = emptyList()
    private var musicMode = false
    private val tiles = ArrayList<AppTile>()
    private var appsOpen = false
    private var appIndex = 0
    private var visibleTopRow = 0
    private var cellSize = 0
    private var gapX = 0
    private var gapY = 0

    // Settings state
    private var settingsOpen = false
    private var settingsRow = 0
    // The gear in the middle of the dial is a focusable stop, one step past the last item
    private var gearSelected = false

    /** Called with the dial item index on OK / Enter. */
    var onOpen: ((Int) -> Unit)? = null

    /** Called with the dial item index when OK is held down. */
    var onLongPress: ((Int) -> Unit)? = null

    /** Tap/click on one of the three Trending cards (touchscreens / mouse). */
    var onTrendingClick: ((Int) -> Unit)? = null

    /** Called with the app index on OK in the Apps view. */
    var onAppOpen: ((Int) -> Unit)? = null

    /** Called with the app index when OK is held in the Apps view (adds/removes it from Favorites). */
    var onAppLongPress: ((Int) -> Unit)? = null

    /** Called when a Settings row is chosen: (row index, chosen value). */
    var onSettingChange: ((Int, String) -> Unit)? = null

    /** Called when OK is pressed on the focused PiP card (return to the playing app). */
    var onPipReturn: (() -> Unit)? = null

    /** Called when OK is pressed on the focused Continue row (resume whatever it describes). */
    var onContinueOpen: (() -> Unit)? = null

    fun currentIndex(): Int = dial.index
    fun currentLabel(): String = dial.items.getOrNull(dial.index)?.label ?: ""
    fun isAppsOpen(): Boolean = appsOpen
    fun isMusicOpen(): Boolean = musicMode
    fun isSettingsOpen(): Boolean = settingsOpen
    fun appCount(): Int = activeApps().size

    init {
        setBackgroundColor(BG)
        isFocusable = false
        isFocusableInTouchMode = false

        // ---------- Dial layer ----------
        dialLayer.addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        hub.orientation = LinearLayout.VERTICAL
        hub.clipChildren = false
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        kicker.setFormat12Hour("'HOME · 'h:mm")
        kicker.setFormat24Hour("'HOME · 'HH:mm")
        kicker.typeface = Typeface.MONOSPACE
        kicker.letterSpacing = 0.18f
        kicker.maxLines = 1
        counter.typeface = Typeface.MONOSPACE
        counter.letterSpacing = 0.08f
        counter.setTextColor(MUTED)
        counter.gravity = Gravity.END
        topRow.addView(kicker, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(counter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        title.typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        title.setTextColor(FG)
        title.letterSpacing = -0.02f
        title.maxLines = 2
        title.includeFontPadding = false

        meta.setTextColor(MUTED)
        meta.maxLines = 2
        meta.ellipsize = TextUtils.TruncateAt.END

        contBlock.orientation = LinearLayout.VERTICAL
        contLabel.typeface = Typeface.MONOSPACE
        contLabel.setTextColor(Color.argb(217, 0xF3, 0xF1, 0xEC))
        contLabel.maxLines = 1
        contLabel.ellipsize = TextUtils.TruncateAt.END
        contBar.orientation = LinearLayout.HORIZONTAL
        contRest.setBackgroundColor(Color.argb(31, 255, 255, 255))
        contBar.addView(contFill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 58f))
        contBar.addView(contRest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 42f))
        // Design: .bar { border-radius: 2px; overflow: hidden } — clip the fill to the rounded track.
        contBar.clipToOutline = true
        contBar.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dpPx(2).toFloat())
            }
        }
        contTime.typeface = Typeface.MONOSPACE
        contTime.setTextColor(MUTED)
        contTime.maxLines = 2
        contBlock.addView(contLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contBlock.addView(contBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(4)))
        contBlock.addView(contTime, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Live scores (design option A): four quiet rows under Continue, one match each, hidden when empty.
        // Row 1-2 are the matches playing now (they show finished ones when nothing is live); row 3 is
        // finished; row 4 is what is coming up, tagged "next". Crests and league badges come from the feed.
        scoreDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(SCORE_LIVE) }
        scoreHead.typeface = Typeface.MONOSPACE
        scoreHead.letterSpacing = 0.16f
        scoreHead.maxLines = 1
        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(scoreDot, LinearLayout.LayoutParams(dpPx(7), dpPx(7)))
            addView(scoreHead, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        scoreBlock.orientation = LinearLayout.VERTICAL
        // A quiet rounded panel ("rectanglish") so the rows read as one block, not loose text
        scoreBlock.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpPx(12).toFloat()
            setColor(Color.argb(176, 13, 15, 20))
            setStroke(max(1, dpPx(1)), Color.argb(22, 255, 255, 255))
        }
        scoreBlock.addView(headRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        for (i in 0 until SCORE_ROWS) {
            val row = ScoreRow(upcoming = i == 3)
            scoreRows.add(row)
            scoreBlock.addView(row.wrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val tick = object : Runnable {
                override fun run() {
                    if (row.items.size > 1 && !appsOpen && !settingsOpen) {
                        row.index = (row.index + 1) % row.items.size
                        renderScores()
                    }
                    handler.postDelayed(this, SCORE_MS)
                }
            }
            scoreTicks.add(tick)
        }
        scoreBlock.visibility = View.GONE

        // Trending now: the same top-left rectangle the PiP card uses. It shows one trending title at a
        // time, and the PiP card takes the rectangle over whenever a video was actually playing.
        trendKicker.typeface = Typeface.MONOSPACE
        trendKicker.letterSpacing = 0.18f
        trendKicker.maxLines = 1
        trendKicker.text = "TRENDING NOW"
        trendKicker.setShadowLayer(dpPx(4).toFloat(), 0f, dpPx(1).toFloat(), Color.argb(140, 0, 0, 0))
        featureImage.scaleType = ImageView.ScaleType.CENTER_CROP
        featureScrim.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            Color.parseColor("#1A0C0D11"), Color.parseColor("#400C0D11"), Color.parseColor("#D90C0D11")
        ))
        featureLabel.setTextColor(FG)
        featureLabel.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        featureLabel.maxLines = 1
        featureLabel.ellipsize = TextUtils.TruncateAt.END
        featureDots.orientation = LinearLayout.HORIZONTAL
        featureDots.gravity = Gravity.CENTER_VERTICAL
        bleedPanel.addView(featureImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bleedPanel.addView(featureScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bleedPanel.addView(trendKicker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START))
        bleedPanel.addView(featureLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START))
        bleedPanel.addView(featureDots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END))
        bleedPanel.clipToOutline = true
        bleedPanel.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                // The PiP card's rounded rectangle: both share the exact same rectangle
                outline.setRoundRect(0, 0, view.width, view.height, lastH * 0.016f)
            }
        }
        bleedPanel.elevation = dpPx(6).toFloat()
        bleedPanel.setOnClickListener {
            val i = trendStart % (trendItems.size.coerceAtLeast(1))
            if (trendItems.isNotEmpty()) onTrendingClick?.invoke(i)
        }

        hub.addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        hub.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        hub.addView(meta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        hub.addView(contBlock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        hub.addView(scoreBlock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialLayer.addView(bleedPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialLayer.addView(hub, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Sits above the hub, following the Continue block's real bounds (it moves when the progress bar,
        // the scores panel or the trending card changes the column's height).
        contFocusRing.background = GradientDrawable().apply {
            cornerRadius = dpPx(14).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dpPx(2), currentAccent())
        }
        contFocusRing.visibility = View.GONE
        dialLayer.addView(contFocusRing, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        contBlock.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionContinueRing() }
        hub.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionContinueRing() }

        hint.typeface = Typeface.MONOSPACE
        hint.setTextColor(MUTED)
        hint.text = "↑ ↓  switch   ·   OK open   ·   hold OK for more"
        hint.maxLines = 1
        // The dial's bottom-left is the trending panel now: no on-screen key guide there (PiP focus uses the
        // status-style hint only while the card is focused).

        // ---------- PiP card (top-left of the dial layer) ----------
        pipImage.scaleType = ImageView.ScaleType.CENTER_CROP
        pipScrim.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            Color.parseColor("#800C0D11"), Color.parseColor("#1A0C0D11"), Color.parseColor("#E60C0D11")
        ))
        pipTag.typeface = Typeface.MONOSPACE
        pipTag.setTextColor(MUTED)
        pipTag.letterSpacing = 0.12f
        pipTag.maxLines = 1
        pipMeta.setTextColor(FG)
        pipMeta.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        pipMeta.maxLines = 1
        pipMeta.ellipsize = TextUtils.TruncateAt.END
        pipBarTrack.setBackgroundColor(Color.argb(38, 255, 255, 255))
        pipVideo.useController = false
        pipVideo.visibility = View.GONE
        pipRoot.addView(pipVideo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pipRoot.addView(pipImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pipRoot.addView(pipScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pipRoot.addView(pipTag, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        pipRoot.addView(pipMeta, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        pipRoot.addView(pipBarTrack, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 3, Gravity.BOTTOM))
        pipRoot.addView(pipBarFill, FrameLayout.LayoutParams(0, 3, Gravity.BOTTOM or Gravity.START))
        pipRoot.alpha = 0f
        pipRoot.visibility = View.INVISIBLE
        pipRoot.elevation = dpPx(10).toFloat()
        pipRoot.clipToOutline = true
        pipRoot.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, lastH * 0.016f)
            }
        }
        pipRoot.setOnClickListener { if (pipShown) pipActivate() }
        dialLayer.addView(pipRoot, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---------- Apps layer ----------
        appsGlow.setAccent(Color.parseColor("#7cf2c1"))
        appsView.addView(appsGlow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        appsHub.orientation = LinearLayout.VERTICAL
        val apRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        apKicker.typeface = Typeface.MONOSPACE
        apKicker.letterSpacing = 0.18f
        apKicker.maxLines = 1
        apKicker.ellipsize = TextUtils.TruncateAt.END
        apCount.typeface = Typeface.MONOSPACE
        apCount.letterSpacing = 0.08f
        apCount.setTextColor(MUTED)
        apCount.gravity = Gravity.END
        apRow.addView(apKicker, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        apRow.addView(apCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        apName.typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        apName.setTextColor(FG)
        apName.letterSpacing = -0.02f
        apName.maxLines = 2
        apName.ellipsize = TextUtils.TruncateAt.END
        apName.includeFontPadding = false
        apCat.setTextColor(MUTED)
        apCat.maxLines = 1

        apOpen.text = "Open"
        apOpen.gravity = Gravity.CENTER
        apOpen.setTextColor(BG)
        apOpen.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        apOpen.background = GradientDrawable().apply { cornerRadius = 999f; setColor(FG) }
        apBack.text = "Back"
        apBack.gravity = Gravity.CENTER
        apBack.setTextColor(FG)
        apBack.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        apBack.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(Color.TRANSPARENT)
            setStroke(dpPx(1), Color.argb(46, 255, 255, 255))
        }
        val apActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(apOpen)
            addView(apBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dpPx(12)
            })
        }
        apUsed.typeface = Typeface.MONOSPACE
        apUsed.setTextColor(MUTED)
        apUsed.maxLines = 1
        appsHub.addView(apRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsHub.addView(apName, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsHub.addView(apCat, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsHub.addView(apActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsHub.addView(apUsed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsView.addView(appsHub, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        gridWrap.clipChildren = true
        gridWrap.addView(gridInner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appsView.addView(gridWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        appsHint.typeface = Typeface.MONOSPACE
        appsHint.setTextColor(MUTED)
        appsHint.text = "← → ↑ ↓  move   ·   OK open   ·   hold OK favorite   ·   Back returns"
        appsHint.maxLines = 1
        appsView.addView(appsHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM))
        appsView.visibility = View.GONE
        appsView.alpha = 0f

        // ---------- Settings layer (the gear at the centre of the orbit) ----------
        setGlow.setAccent(0xFFFFB547.toInt())
        settingsView.addView(setGlow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setHub.orientation = LinearLayout.VERTICAL
        setKicker.typeface = Typeface.MONOSPACE
        setKicker.letterSpacing = 0.18f
        setKicker.maxLines = 1
        setKicker.text = "HOME · SETTINGS"
        setName.typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        setName.setTextColor(FG)
        setName.letterSpacing = -0.02f
        setName.maxLines = 2
        setName.includeFontPadding = false
        setName.text = "Settings"
        setSub.setTextColor(MUTED)
        setSub.maxLines = 1
        setSub.text = "Home style, trending and updates"
        setBack.text = "Back"
        setBack.gravity = Gravity.CENTER
        setBack.setTextColor(FG)
        setBack.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setBack.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(Color.TRANSPARENT)
            setStroke(dpPx(1), Color.argb(46, 255, 255, 255))
        }
        setHub.addView(setKicker, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setHub.addView(setName, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setHub.addView(setSub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setHub.addView(setBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        settingsView.addView(setHub, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setList.orientation = LinearLayout.VERTICAL
        setRows.add(SettingRow(context, "Home style", "Orbit is the current home style", listOf("Orbit", "Aurora", "Classic"), listOf("orbit", "aurora", "classic")))
        setRows.add(SettingRow(context, "Trending strip", "Shown under Continue", listOf("On", "Off"), listOf("on", "off")))
        setRows.add(SettingRow(context, "Launcher updates", "Checks the main build", listOf("Check now"), listOf("check")))
        setRows.add(SettingRow(context, "More", "Search, TV menu, inputs, launcher settings", listOf("Open"), listOf("more")))
        for ((i, row) in setRows.withIndex()) {
            setList.addView(row.root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) topMargin = dpPx(12)
            })
        }
        settingsView.addView(setList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setHint.typeface = Typeface.MONOSPACE
        setHint.setTextColor(MUTED)
        setHint.text = "↑ ↓  move   ·   ◀ ▶  change   ·   OK choose   ·   Back returns"
        setHint.maxLines = 1
        settingsView.addView(setHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM))
        settingsView.visibility = View.GONE
        settingsView.alpha = 0f

        addView(dialLayer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(appsView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(settingsView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Touch / mouse: tapping the gear at the centre of the dial opens Settings
        dial.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_UP && !appsOpen && !settingsOpen) {
                val hh = v.height.toFloat()
                val dx = ev.x - v.width * 0.70f
                val dy = ev.y - hh * 0.50f
                if (dx * dx + dy * dy <= (hh * 0.06f) * (hh * 0.06f)) openSettings()
            }
            false
        }

        status.typeface = Typeface.MONOSPACE
        status.maxLines = 1
        status.gravity = Gravity.END
        addView(status, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.BOTTOM))

        // The bar starts hidden until the launcher has something real to continue
        contBar.visibility = View.GONE
        contTime.text = "Start a movie, a channel or a song"

        // Size everything from the screen before the first frame; onSizeChanged refines it to the real view size
        val dm = resources.displayMetrics
        if (dm.widthPixels > 0 && dm.heightPixels > 0) applyMetrics(dm.widthPixels, dm.heightPixels)
    }

    // ---------- Launcher API: dial ----------

    /** The five dial items, in order: Live 24/7, Movies, Series, Apps, Radio. */
    fun setItems(items: List<OrbitItem>) {
        dial.items = items
        dial.index = dial.index.coerceIn(0, max(0, items.size - 1))
        gearSelected = false
        dial.gearFocused = false
        applyIndexText(animate = false)
        dial.invalidate()
    }

    /** The meta line under the title for one item (channels on now, installed apps, now playing...). */
    fun setItemMeta(index: Int, text: String?) {
        if (text.isNullOrBlank()) metaByIndex.remove(index) else metaByIndex[index] = text
        if (index == dial.index && !appsOpen && !gearSelected) meta.text = text ?: ""
    }

    /** Turn the dial by one item: -1 = previous (Up / Left), +1 = next (Down / Right). */
    fun step(delta: Int) {
        if (appsOpen || settingsOpen) return
        val n = dial.items.size
        if (n == 0) return
        // The gear at the centre is the last stop of the ring: turning past either end lands on it
        val stops = n + 1
        val from = if (gearSelected) n else dial.index
        val to = ((from + delta) % stops + stops) % stops
        gearSelected = to == n
        if (!gearSelected) {
            dial.index = to
            dial.moveTo(to, animate = true)
        }
        dial.gearFocused = gearSelected
        applyIndexText(animate = true)
    }

    /** True while the gear at the centre of the dial has the highlight. */
    fun isGearSelected(): Boolean = gearSelected

    fun openCurrent() {
        if (gearSelected) openSettings() else onOpen?.invoke(dial.index)
    }

    fun longPressCurrent() {
        if (!gearSelected) onLongPress?.invoke(dial.index)
    }

    /**
     * The Continue row. percent 0 = no progress known, so the bar is hidden and detail is shown on its own.
     * Passing a null title keeps the row as a quiet "nothing yet" line.
     */
    fun setContinue(titleText: String?, detail: String, percent: Int) {
        contLabel.text = if (titleText.isNullOrBlank()) "Continue" else "Continue · $titleText"
        contTime.text = detail
        if (percent in 1..99) {
            contBar.visibility = View.VISIBLE
            (contFill.layoutParams as? LinearLayout.LayoutParams)?.weight = percent.toFloat()
            (contRest.layoutParams as? LinearLayout.LayoutParams)?.weight = (100 - percent).toFloat()
            contFill.requestLayout()
        } else {
            contBar.visibility = View.GONE
        }
        contFill.setBackgroundColor(currentAccent())
        post { layoutDialLayer() }
        post { positionContinueRing() }
    }

    /**
     * Live scores under Continue: rows 1-2 show the matches playing now and fall back to finished ones
     * when nothing is live, row 3 shows finished matches, row 4 shows what is next (tagged "next").
     * Every row rotates its own list every 5 s; an empty block hides itself completely.
     */
    fun setScores(live: List<OrbitScore>, finished: List<OrbitScore>, upcoming: List<OrbitScore>) {
        anyLive = live.isNotEmpty()
        // Rows 1-2 keep live matches pinned: they only ever rotate among live matches, so a finished
        // game can never push a live one off the first two rows. With no live football at all they
        // fall back to finished matches.
        scoreRows[0].set(if (live.isNotEmpty()) live else finished)
        scoreRows[0].index = 0
        scoreRows[1].set(if (live.size > 1) live else finished)
        scoreRows[1].index = if (live.size > 1) 1 % live.size else 0
        scoreRows[2].set(finished)
        scoreRows[3].set(upcoming)
        val any = live.isNotEmpty() || finished.isNotEmpty() || upcoming.isNotEmpty()
        scoreBlock.visibility = if (any) View.VISIBLE else View.GONE
        if (!any) return
        scoreDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (anyLive) SCORE_LIVE else MUTED)
        }
        scoreHead.text = if (anyLive) "LIVE SCORES" else "SCORES"
        scoreHead.setTextColor(if (anyLive) SCORE_LIVE else MUTED)
        renderScores()
        post { layoutDialLayer() }
        // Start each row's own rotation, staggered so the block does not change all at once
        scoreTicks.forEachIndexed { i, tick ->
            handler.removeCallbacks(tick)
            if (scoreRows[i].items.size > 1) handler.postDelayed(tick, SCORE_MS + i * (SCORE_MS / 4))
        }
    }

    /** Paints all four rows, skipping a match already shown by a row above. */
    private fun renderScores() {
        val shown = HashSet<String>()
        for (row in scoreRows) row.render(shown)
    }

    fun showStatus(text: String) {
        status.setTextColor(currentAccent())
        status.text = text
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ status.text = "" }, STATUS_MS)
    }

    // ---------- Launcher API: trending strip ----------

    /** Every trending movie and show; the feature banner cycles one title at a time. */
    fun setTrending(items: List<OrbitTrend>) {
        val same = items.size == trendItems.size && items.indices.all {
            items[it].title == trendItems[it].title && items[it].imageUrl == trendItems[it].imageUrl
        }
        trendItems = items
        if (trendStart >= items.size) trendStart = 0
        // dots: one per title, capped so they fit the banner
        val dotCount = minOf(items.size, 10)
        if (featureDotViews.size != dotCount) {
            featureDots.removeAllViews()
            featureDotViews.clear()
            for (i in 0 until dotCount) {
                val d = View(context)
                d.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(77, 255, 255, 255)) }
                featureDotViews.add(d)
                featureDots.addView(d, LinearLayout.LayoutParams(dpPx(6), dpPx(6)).apply { if (i > 0) leftMargin = dpPx(5) })
            }
        }
        trendBlock.visibility = if (items.isEmpty() || !trendVisible) View.GONE else View.VISIBLE
        updateTrendingVisibility()
        // The launcher re-sends the same list every refresh; don't reload the card art unless it changed.
        if (!same) renderFeature(animate = false)
    }

    /** The "Trending strip" setting in the Settings view. */
    fun setTrendingVisible(visible: Boolean) {
        trendVisible = visible
        trendBlock.visibility = if (visible && trendItems.isNotEmpty()) View.VISIBLE else View.GONE
        updateTrendingVisibility()
    }

    /**
     * One rectangle, two jobs: the top-left card shows the trending title while nothing is playing and the
     * live video when it is. Never both.
     */
    private fun updateTrendingVisibility() {
        val shown = trendVisible && trendItems.isNotEmpty() && !pipShown
        bleedPanel.visibility = if (shown) View.VISIBLE else View.GONE
        if (!shown && trendFocused) {
            trendFocused = false
            restoreHint()
            handler.removeCallbacks(trendTick)
            handler.postDelayed(trendTick, TREND_MS)
        }
        paintTrendFocus()
    }

    // ---------- Launcher API: settings view ----------

    fun openSettings() {
        if (settingsOpen || appsOpen) return
        settingsOpen = true
        settingsRow = 0
        setGlow.setAccent(currentAccent())
        setGlow.invalidate()
        settingsView.visibility = View.VISIBLE
        settingsView.translationY = lastH * 0.03f
        settingsView.alpha = 0f
        settingsView.animate().alpha(1f).translationY(0f).setDuration(600L).setInterpolator(EASE).start()
        dialLayer.animate().alpha(0f).setDuration(500L).setInterpolator(EASE)
            .withEndAction { if (settingsOpen) dialLayer.visibility = View.GONE }.start()
        applySettingsSelection()
        contentDescription = "Settings"
    }

    fun closeSettings() {
        if (!settingsOpen) return
        settingsOpen = false
        dialLayer.visibility = View.VISIBLE
        dialLayer.animate().alpha(1f).setDuration(600L).setInterpolator(EASE).start()
        settingsView.animate().alpha(0f).translationY(lastH * 0.03f).setDuration(500L).setInterpolator(EASE)
            .withEndAction { if (!settingsOpen) settingsView.visibility = View.GONE }.start()
        applyIndexText(animate = false)
        dial.gearFocused = gearSelected
        contentDescription = if (gearSelected) "Orbit home: Settings"
            else "Orbit home, ${dial.index + 1} of ${dial.items.size}: ${currentLabel()}"
    }

    fun settingsMove(dRow: Int) {
        if (!settingsOpen || setRows.isEmpty()) return
        settingsRow = ((settingsRow + dRow) % setRows.size + setRows.size) % setRows.size
        applySettingsSelection()
    }

    /** Left / Right on a row moves between its chips (Home style, Trending strip). */
    fun settingsAdjust(dx: Int) {
        if (!settingsOpen) return
        val row = setRows.getOrNull(settingsRow) ?: return
        if (row.chips.size <= 1) return
        row.selected = ((row.selected + dx) % row.chips.size + row.chips.size) % row.chips.size
        applySettingsSelection()
    }

    /** OK on a row: applies the highlighted chip (or runs the single action on Check now / More). */
    fun settingsActivate() {
        if (!settingsOpen) return
        val row = setRows.getOrNull(settingsRow) ?: return
        onSettingChange?.invoke(settingsRow, row.values[row.selected])
    }

    /** Sync the rows with the launcher's current style and the trending-strip pref. */
    fun setSettingsValues(style: String, trendingOn: Boolean) {
        setRows.getOrNull(0)?.let { r ->
            r.selected = r.values.indexOf(style).coerceAtLeast(0)
            r.valueView.text = when (style) {
                "orbit" -> "Orbit is the current home style"
                "classic" -> "Classic is the current home style"
                else -> "Aurora is the current home style"
            }
        }
        setRows.getOrNull(1)?.let { r ->
            r.selected = if (trendingOn) 0 else 1
            r.valueView.text = if (trendingOn) "Shown under Continue" else "Hidden"
        }
        applySettingsSelection()
    }

    private fun applySettingsSelection() {
        for ((i, row) in setRows.withIndex()) row.paint(i == settingsRow)
    }

    // ---------- Launcher API: PiP card ----------

    fun isPipShown(): Boolean = pipShown
    fun isPipFocused(): Boolean = pipFocused

    /** Show (or update) the top-left card for the streaming app the viewer just left. */
    fun showPip(pip: OrbitPip) = showPip(pip, keepVideo = false)

    private fun showPip(pip: OrbitPip, keepVideo: Boolean) {
        if (!keepVideo) {
            stopPipVideo()
            pipTitle = ""
        }
        pipTag.text = "${pip.appLabel.uppercase()} · PIP"
        pipMeta.text = if (pip.timeText.isBlank()) pip.title else "${pip.title} · ${pip.timeText}"
        val pct = pip.percent.coerceIn(0, 100)
        val showBar = pct in 1..99
        pipBarTrack.visibility = if (showBar) View.VISIBLE else View.GONE
        pipBarFill.visibility = if (showBar) View.VISIBLE else View.GONE
        val accent = currentAccent()
        pipBarFill.setBackgroundColor(accent)
        (pipBarFill.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = ((lastW * 0.20f) * pct / 100f).roundToInt().coerceAtLeast(1)
            pipBarFill.layoutParams = it
        }
        if (!keepVideo) {
            val url = pip.imageUrl
            if (!url.isNullOrEmpty()) {
                pipImage.scaleType = ImageView.ScaleType.CENTER_CROP
                pipImage.setPadding(0, 0, 0, 0)
                pipImage.loadUrl(url, 480)
            } else if (pip.icon != null) {
                pipImage.scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = (lastH * 0.03f).toInt()
                pipImage.setPadding(pad, pad, pad, pad)
                pipImage.setImageDrawable(pip.icon)
            } else {
                pipImage.setImageDrawable(null)
            }
        }
        if (!pipShown) {
            pipShown = true
            pipRoot.animate().cancel()
            pipRoot.visibility = View.VISIBLE
            pipRoot.alpha = 0f
            pipRoot.translationY = -lastH * 0.02f
            pipRoot.scaleX = 0.96f
            pipRoot.scaleY = 0.96f
            pipRoot.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(600L).setInterpolator(EASE).start()
        }
        updateTrendingVisibility()
        paintPipFocus()
    }

    /** PiP card playing the real stream (fed by Bizflix's player) in the top-left rectangle. */
    fun showPipVideo(
        pip: OrbitPip,
        url: String,
        headers: Map<String, String>,
        startMs: Long,
        mime: String,
        durationMs: Long = 0L
    ) {
        pipTitle = pip.title
        pipFallbackDurationMs = durationMs
        pipLive = durationMs <= 0L
        pipVideo.visibility = View.VISIBLE
        pipImage.visibility = View.INVISIBLE
        releasePipPlayer()
        try {
            val factory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(headers)
            val exo = androidx.media3.exoplayer.ExoPlayer.Builder(context)
                .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory))
                .build()
            exo.addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    // Sliding-window live HLS: the card can fall behind the live edge (more likely the
                    // longer it mirrors). Rejoin at the live edge instead of tearing the player down,
                    // which used to leave a permanently black card until the launcher was restarted.
                    if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        runCatching {
                            exo.seekToDefaultPosition()
                            exo.prepare()
                            exo.playWhenReady = true
                        }
                        return
                    }
                    // Stream can't be mirrored (codec/DRM): fall back to the artwork card
                    releasePipPlayer()
                    pipVideo.visibility = View.GONE
                    pipImage.visibility = View.VISIBLE
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    // Nothing left to watch (finished): the screensaver may come back.
                    if (playbackState == androidx.media3.common.Player.STATE_ENDED) pipPlaying = false
                }
            })
            pipPlayer = exo
            pipVideo.player = exo
            val item = androidx.media3.common.MediaItem.Builder().setUri(url).apply {
                if (mime.isNotEmpty()) setMimeType(mime)
            }.build()
            exo.setMediaItem(item)
            if (startMs > 0L) exo.seekTo(startMs)
            exo.playWhenReady = true
            exo.prepare()
            pipPlaying = true
        } catch (_: Exception) {
            releasePipPlayer()
            pipVideo.visibility = View.GONE
            pipImage.visibility = View.VISIBLE
        }
        showPip(pip, keepVideo = true)
        handler.removeCallbacks(pipTick)
        handler.postDelayed(pipTick, 400L)
    }

    /**
     * Keep the card's time and progress bar in step with the real stream. The position comes from the card's own
     * ExoPlayer (it plays the same URL as Bizflix), and the duration from ExoPlayer when known, else from the
     * PLAY_INFO broadcast.
     */
    private fun applyPipProgress(posMs: Long, durMs: Long) {
        if (pipTitle.isEmpty()) return
        if (durMs <= 0L) {
            // Live stream: no seek bar and no countdown
            pipMeta.text = pipTitle
            pipBarTrack.visibility = View.GONE
            pipBarFill.visibility = View.GONE
            return
        }
        val pos = posMs.coerceIn(0L, durMs)
        val left = ((durMs - pos) / 60_000L).coerceAtLeast(0L)
        pipMeta.text = "$pipTitle · ${pipClock(pos)} · $left min left"
        val pct = (pos * 100f / durMs).coerceIn(1f, 99f)
        pipBarTrack.visibility = View.VISIBLE
        pipBarFill.visibility = View.VISIBLE
        val trackW = pipBarTrack.width.takeIf { it > 0 } ?: (lastW * 0.27f).toInt()
        (pipBarFill.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = (trackW * pct / 100f).roundToInt().coerceAtLeast(1)
            pipBarFill.layoutParams = it
        }
    }

    private fun pipClock(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%d:%02d", m, s)
    }

    private fun releasePipPlayer() {
        handler.removeCallbacks(pipTick)
        pipPlaying = false
        runCatching { pipPlayer?.release() }
        pipPlayer = null
        runCatching { pipVideo.player = null }
    }

    fun pipPositionMs(): Long = try {
        pipPlayer?.currentPosition ?: 0L
    } catch (_: Exception) {
        0L
    }

    fun stopPipVideo() {
        releasePipPlayer()
        pipVideo.visibility = View.GONE
        pipImage.visibility = View.VISIBLE
    }

    fun hidePip() {
        if (!pipShown) return
        pipShown = false
        pipFocused = false
        if (pipExpanded) {
            // The stream ended / the user left: never leave the picture expanded.
            pipExpanded = false
            pipRectAnim?.cancel()
            pipRoot.clipToOutline = true
            pipRoot.background = null
            pipTag.visibility = pipTagVis
            pipMeta.visibility = pipMetaVis
            pipScrim.visibility = pipScrimVis
            pipBarTrack.visibility = pipBarTrackVis
            pipBarFill.visibility = pipBarFillVis
            status.visibility = View.VISIBLE
            (pipRoot.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.leftMargin = pipCardL
                it.topMargin = pipCardT
                it.width = pipCardW
                it.height = pipCardH
                pipRoot.layoutParams = it
            }
        }
        stopPipVideo()
        paintPipFocus()
        restoreHint()
        updateTrendingVisibility()
        pipRoot.animate().cancel()
        pipRoot.animate().alpha(0f).translationY(-lastH * 0.02f).scaleX(0.96f).scaleY(0.96f)
            .setDuration(500L).setInterpolator(EASE)
            .withEndAction { if (!pipShown) pipRoot.visibility = View.INVISIBLE }.start()
    }

    /** Focus the PiP card (Up from the first dial item). Returns true when the card took the highlight. */
    fun focusPip(): Boolean {
        if (!pipShown || pipFocused) return false
        pipFocused = true
        paintPipFocus()
        hint.text = "OK  fullscreen   ·   hold OK  app   ·   Back  close   ·   ↓  dial"
        return true
    }

    /** Leave the PiP card back to the dial. Returns true when the card had the highlight. */
    fun blurPip(): Boolean {
        if (!pipFocused) return false
        pipFocused = false
        paintPipFocus()
        restoreHint()
        return true
    }

    fun pipActivate() {
        if (!pipShown) return
        // OK on the card grows the *same* player to full screen; OK again steps back to the card.
        if (pipExpanded) collapsePip() else expandPip()
    }

    fun isPipExpanded(): Boolean = pipExpanded

    /** Long-press OK on the card (or its full-screen picture): continue in the streaming app. */
    fun pipReturnToApp() {
        if (!pipShown) return
        onPipReturn?.invoke()
    }

    /**
     * Fullscreen PiP. The card lives in [dialLayer] (which fills the view), so growing its layout
     * bounds to (0,0,width,height) fills the screen without re-parenting anything — the PlayerView
     * keeps the very same ExoPlayer, so the video just gets bigger (no stop, no re-prepare).
     */
    private fun expandPip() {
        if (pipExpanded || !pipShown) return
        val lp = pipRoot.layoutParams as? FrameLayout.LayoutParams ?: return
        pipExpanded = true
        pipCardL = lp.leftMargin
        pipCardT = lp.topMargin
        pipCardW = pipRoot.width.takeIf { it > 0 } ?: lp.width
        pipCardH = pipRoot.height.takeIf { it > 0 } ?: lp.height
        pipTagVis = pipTag.visibility
        pipMetaVis = pipMeta.visibility
        pipScrimVis = pipScrim.visibility
        pipBarTrackVis = pipBarTrack.visibility
        pipBarFillVis = pipBarFill.visibility
        pipRoot.animate().cancel()
        pipRoot.scaleX = 1f
        pipRoot.scaleY = 1f
        pipRoot.translationY = 0f
        pipRoot.foreground = null
        pipRoot.clipToOutline = false
        pipRoot.background = android.graphics.drawable.ColorDrawable(Color.BLACK)
        pipTag.visibility = View.GONE
        pipMeta.visibility = View.GONE
        pipScrim.visibility = View.GONE
        pipBarTrack.visibility = View.GONE
        pipBarFill.visibility = View.GONE
        status.visibility = View.GONE
        hint.text = "OK  back to the card   ·   hold OK  open the app"
        animatePipRect(0, 0, width, height, 340L, null)
    }

    /** Shrink the full-screen picture back into the card. Returns true when it was expanded. */
    fun collapsePip(): Boolean {
        if (!pipExpanded) return false
        pipExpanded = false
        animatePipRect(pipCardL, pipCardT, pipCardW, pipCardH, 300L) {
            pipRoot.clipToOutline = true
            pipRoot.background = null
            pipTag.visibility = pipTagVis
            pipMeta.visibility = pipMetaVis
            pipScrim.visibility = pipScrimVis
            pipBarTrack.visibility = pipBarTrackVis
            pipBarFill.visibility = pipBarFillVis
            status.visibility = View.VISIBLE
            paintPipFocus()
            restoreHint()
        }
        return true
    }

    /** Animate the card rectangle between two rects (layout margins + size), GPU-free and simple. */
    private fun animatePipRect(toL: Int, toT: Int, toW: Int, toH: Int, dur: Long, end: (() -> Unit)?) {
        pipRectAnim?.cancel()
        val lp0 = pipRoot.layoutParams as? FrameLayout.LayoutParams ?: return
        val fromL = lp0.leftMargin
        val fromT = lp0.topMargin
        val fromW = pipRoot.width.takeIf { it > 0 } ?: lp0.width
        val fromH = pipRoot.height.takeIf { it > 0 } ?: lp0.height
        pipRectAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = dur
            interpolator = EASE
            addUpdateListener {
                val t = it.animatedValue as Float
                val lp = pipRoot.layoutParams as? FrameLayout.LayoutParams ?: return@addUpdateListener
                lp.leftMargin = (fromL + (toL - fromL) * t).roundToInt()
                lp.topMargin = (fromT + (toT - fromT) * t).roundToInt()
                lp.width = (fromW + (toW - fromW) * t).roundToInt()
                lp.height = (fromH + (toH - fromH) * t).roundToInt()
                pipRoot.layoutParams = lp
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    end?.invoke()
                }
            })
            start()
        }
    }

    // ---------- Continue row + Trending card: the two things above the dial ----------

    /** Whether the Continue row currently describes something OK can resume. */
    fun setContinueActionable(on: Boolean) {
        continueActionable = on
        if (!on && contFocused) {
            contFocused = false
            paintContinueFocus()
            restoreHint()
        }
    }

    fun isContinueFocused(): Boolean = contFocused
    fun isTrendFocused(): Boolean = trendFocused

    /**
     * Up from the first dial item. The order follows the screen from top to bottom: the PiP card (when a
     * video was just playing), then the Continue row, then the trending card.
     */
    fun focusAboveDial(): Boolean {
        if (pipShown && focusPip()) return true
        if (focusContinue()) return true
        return focusTrend()
    }

    /** Highlight the Continue row. Returns true when it took the focus. */
    fun focusContinue(): Boolean {
        if (!continueActionable || contFocused) return false
        if (pipFocused) blurPip()
        if (trendFocused) { trendFocused = false; paintTrendFocus() }
        contFocused = true
        paintContinueFocus()
        hint.text = "OK  resume   ·   ↑  trending   ·   ↓  back to the dial"
        return true
    }

    /** Highlight the trending card. Returns true when it took the focus. */
    fun focusTrend(): Boolean {
        if (trendFocused) return false
        if (!(trendVisible && trendItems.isNotEmpty()) || pipShown) return false
        if (pipFocused) blurPip()
        if (contFocused) { contFocused = false; paintContinueFocus() }
        trendFocused = true
        // Give the viewer the card they were looking at, and stop the auto-cycle stealing the choice
        handler.removeCallbacks(trendTick)
        paintTrendFocus()
        hint.text = "← →  browse   ·   OK  open in Bizflix   ·   ↓  back"
        return true
    }

    /** Leave the Continue row (returns to the dial). */
    fun blurContinue(): Boolean {
        if (!contFocused) return false
        contFocused = false
        paintContinueFocus()
        restoreHint()
        return true
    }

    /** Leave the trending card (returns to the dial). */
    fun blurTrend(): Boolean {
        if (!trendFocused) return false
        trendFocused = false
        paintTrendFocus()
        restoreHint()
        handler.removeCallbacks(trendTick)
        handler.postDelayed(trendTick, TREND_MS)
        return true
    }

    fun continueActivate() {
        if (contFocused) onContinueOpen?.invoke()
    }

    /** Left / Right inside the trending card: move through the titles without leaving the rectangle. */
    fun trendStep(delta: Int) {
        if (!trendFocused || trendItems.size <= 1) return
        trendStart = ((trendStart + delta) % trendItems.size + trendItems.size) % trendItems.size
        renderFeature(animate = true)
        handler.removeCallbacks(trendTick)
        handler.postDelayed(trendTick, TREND_MS)
    }

    fun trendActivate() {
        if (!trendFocused || trendItems.isEmpty()) return
        onTrendingClick?.invoke(trendStart % trendItems.size)
    }

    /** Up while the Continue row or the trending card has the highlight. */
    fun navUp(): Boolean {
        if (trendFocused) return true          // already at the top stop
        if (contFocused) return focusTrend()
        return false
    }

    /** Down while the Continue row or the trending card has the highlight. Returns true when it moved. */
    fun navDown(): Boolean {
        if (trendFocused) {
            blurTrend()
            focusContinue()                    // trending card → Continue row (when it can resume something)
            return true
        }
        if (contFocused) {
            blurContinue()
            return true
        }
        return false
    }

    private fun paintTrendFocus() {
        val accent = currentAccent()
        val r = lastH * 0.016f
        bleedPanel.foreground = GradientDrawable().apply {
            cornerRadius = r
            setColor(Color.TRANSPARENT)
            setStroke(if (trendFocused) dpPx(2) else dpPx(1),
                if (trendFocused) accent else Color.argb(31, 255, 255, 255))
        }
        bleedPanel.animate().cancel()
        bleedPanel.animate()
            .scaleX(if (trendFocused) 1.025f else 1f)
            .scaleY(if (trendFocused) 1.025f else 1f)
            .setDuration(220L).setInterpolator(EASE).start()
    }

    private fun paintContinueFocus() {
        (contFocusRing.background as? GradientDrawable)?.setStroke(dpPx(2), currentAccent())
        contFocusRing.visibility = if (contFocused) View.VISIBLE else View.GONE
        if (contFocused) {
            positionContinueRing()
            contLabel.setTextColor(currentAccent())
        } else {
            contLabel.setTextColor(Color.argb(217, 0xF3, 0xF1, 0xEC))
        }
    }

    /** Park the accent ring over the Continue block's real bounds. */
    private fun positionContinueRing() {
        if (!contFocused || contBlock.width == 0 || dialLayer.width == 0) return
        val left = absXInDialT(contBlock)
        val top = absYInDialT(contBlock)
        val pad = dpPx(10)
        val lp = contFocusRing.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.width = contBlock.width + pad * 2
        lp.height = contBlock.height + pad * 2
        lp.leftMargin = left.toInt() - pad
        lp.topMargin = top.toInt() - pad
        lp.gravity = Gravity.TOP or Gravity.START
        contFocusRing.layoutParams = lp
        android.util.Log.i("TvHome", "continue ring: ${lp.leftMargin},${lp.topMargin} ${lp.width}x${lp.height}")
    }

    private fun restoreHint() {
        hint.text = "↑ ↓  switch   ·   OK open   ·   hold OK for more"
    }

    private fun paintPipFocus() {
        val accent = currentAccent()
        val r = lastH * 0.016f
        pipRoot.foreground = GradientDrawable().apply {
            cornerRadius = r
            setColor(Color.TRANSPARENT)
            setStroke(if (pipFocused) dpPx(2) else dpPx(1), if (pipFocused) accent else Color.argb(31, 255, 255, 255))
        }
        if (pipShown && !pipExpanded) {
            pipRoot.animate().scaleX(if (pipFocused) 1.04f else 1f).scaleY(if (pipFocused) 1.04f else 1f)
                .setDuration(240L).setInterpolator(EASE).start()
        }
    }

    // ---------- Launcher API: apps view ----------

    fun setApps(list: List<OrbitApp>) {
        orbitApps = list
        if (!musicMode) refreshActiveGrid()
    }

    /** The Music grid: the same screen as Apps, only the installed music apps. */
    fun setMusicApps(list: List<OrbitApp>) {
        orbitMusic = list
        if (musicMode) refreshActiveGrid()
    }

    private fun activeApps(): List<OrbitApp> = if (musicMode) orbitMusic else orbitApps

    private fun refreshActiveGrid() {
        val list = activeApps()
        appIndex = appIndex.coerceIn(0, max(0, list.size - 1))
        buildGrid()
        if (appsOpen) {
            visibleTopRow = (appIndex / GRID_COLS).coerceAtMost(max(0, rowCount() - GRID_ROWS))
            applyAppSelection(animate = false)
        }
    }

    /** Open the full-screen Apps grid (dial slides away). */
    fun openApps() = openGrid(music = false)

    /** Open the full-screen Music grid (music apps only, same layout as Apps). */
    fun openMusicApps() = openGrid(music = true)

    private fun openGrid(music: Boolean) {
        if (appsOpen) {
            if (musicMode == music) return
            musicMode = music
            appIndex = 0
            refreshActiveGrid()
            return
        }
        musicMode = music
        appsOpen = true
        appIndex = appIndex.coerceIn(0, max(0, activeApps().size - 1))
        visibleTopRow = (appIndex / GRID_COLS).coerceAtMost(max(0, rowCount() - GRID_ROWS))
        buildGrid()
        applyAppSelection(animate = false)
        appsView.visibility = View.VISIBLE
        appsView.translationX = lastW * 0.04f
        appsView.alpha = 0f
        appsView.animate().alpha(1f).translationX(0f).setDuration(600L).setInterpolator(EASE).start()
        dialLayer.animate().alpha(0f).translationX(-lastW * 0.04f).setDuration(500L).setInterpolator(EASE)
            .withEndAction { if (appsOpen) dialLayer.visibility = View.GONE }.start()
        contentDescription = gridDescription()
    }

    private fun gridDescription(): String {
        val list = activeApps()
        return "${if (musicMode) "Music" else "All apps"}, ${appIndex + 1} of ${list.size}: ${list.getOrNull(appIndex)?.label ?: ""}"
    }

    /** Back to the dial. */
    fun closeApps() {
        if (!appsOpen) return
        appsOpen = false
        dialLayer.visibility = View.VISIBLE
        dialLayer.animate().alpha(1f).translationX(0f).setDuration(600L).setInterpolator(EASE).start()
        appsView.animate().alpha(0f).translationX(lastW * 0.04f).setDuration(500L).setInterpolator(EASE)
            .withEndAction { if (!appsOpen) appsView.visibility = View.GONE }.start()
        applyIndexText(animate = false)
        contentDescription = "Orbit home, ${dial.index + 1} of ${dial.items.size}: ${currentLabel()}"
    }

    /** Move the highlight in the grid: dx = -1/+1 (columns), dy = -1/+1 (rows of 4). */
    fun appsMove(dx: Int, dy: Int) {
        if (!appsOpen || activeApps().isEmpty()) return
        val next = (appIndex + dx + dy * GRID_COLS).coerceIn(0, activeApps().size - 1)
        if (next == appIndex) return
        appIndex = next
        applyAppSelection(animate = true)
    }

    fun appsOpenCurrent() = if (appsOpen) onAppOpen?.invoke(appIndex) else Unit
    fun appsLongPress() = if (appsOpen) onAppLongPress?.invoke(appIndex) else Unit
    fun currentApp(): OrbitApp? = activeApps().getOrNull(appIndex)

    // ---------- Internals ----------

    private fun rowCount(): Int = (activeApps().size + GRID_COLS - 1) / GRID_COLS

    private fun currentAccent(): Int =
        if (appsOpen) activeApps().getOrNull(appIndex)?.accent ?: 0xFF7CF2C1.toInt()
        else dial.items.getOrNull(dial.index)?.accent ?: 0xFFFFB547.toInt()

    private fun applyIndexText(animate: Boolean) {
        val item = dial.items.getOrNull(dial.index) ?: return
        val accent = item.accent
        kicker.setTextColor(accent)
        counter.text = if (gearSelected) "SET" else "%02d / %02d".format(dial.index + 1, dial.items.size)
        title.text = if (gearSelected) "Settings" else item.label
        meta.text = if (gearSelected) "Home style · screensaver · trending · updates" else metaByIndex[dial.index] ?: ""
        trendKicker.setTextColor(accent)
        contFill.setBackgroundColor(accent)
        if (pipShown) {
            pipBarFill.setBackgroundColor(accent)
            paintPipFocus()
        }
        if (status.text.isNotEmpty()) status.setTextColor(accent)
        if (!appsOpen) {
            contentDescription =
                if (gearSelected) "Orbit home: Settings" else "Orbit home, ${dial.index + 1} of ${dial.items.size}: ${item.label}"
        }
        if (animate) {
            title.animate().cancel()
            title.alpha = 0f
            title.translationY = lastH * 0.012f
            title.animate().alpha(1f).translationY(0f).setDuration(480L).setInterpolator(EASE).start()
        }
    }

    private fun renderFeature(animate: Boolean) {
        if (trendItems.isEmpty()) return
        val item = trendItems[trendStart % trendItems.size]
        featureLabel.text = item.title
        android.util.Log.i("TvHome", "trend ${item.title} img=${item.imageUrl?.take(80)}")
        if (!item.imageUrl.isNullOrEmpty()) featureImage.loadUrl(item.imageUrl, 960) else featureImage.setImageDrawable(null)
        val dotCount = featureDotViews.size
        if (dotCount > 0) {
            val active = trendStart % dotCount
            for ((i, dot) in featureDotViews.withIndex()) {
                (dot.background as? GradientDrawable)?.setColor(
                    if (i == active) currentAccent() else Color.argb(77, 255, 255, 255)
                )
            }
        }
        featureImage.animate().cancel()
        if (animate) {
            featureImage.alpha = 0f
            featureImage.scaleX = 1.04f
            featureImage.scaleY = 1.04f
            featureImage.animate().alpha(1f).setDuration(1200L).start()
            featureImage.animate().scaleX(1f).scaleY(1f).setDuration(6000L)
                .setInterpolator(android.view.animation.LinearInterpolator()).start()
        } else {
            featureImage.alpha = 1f
            featureImage.scaleX = 1f
            featureImage.scaleY = 1f
        }
    }

    private fun advanceTrend() {
        if (trendItems.size <= 1) return
        trendStart = (trendStart + 1) % trendItems.size
        renderFeature(animate = true)
    }

    private fun buildGrid() {
        if (cellSize <= 0) return
        gridInner.removeAllViews()
        tiles.clear()
        for ((i, app) in activeApps().withIndex()) {
            val tile = AppTile(context, app, i)
            val col = i % GRID_COLS
            val row = i / GRID_COLS
            val lp = FrameLayout.LayoutParams(cellSize, cellSize).apply {
                leftMargin = col * (cellSize + gapX)
                topMargin = row * (cellSize + gapY)
            }
            gridInner.addView(tile.root, lp)
            tiles.add(tile)
        }
        val rows = rowCount()
        gridInner.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (rows == 0) 0 else rows * cellSize + (rows - 1) * gapY
        )
        gridWrap.layoutParams = LayoutParams(
            cellSize * GRID_COLS + gapX * (GRID_COLS - 1),
            cellSize * GRID_ROWS + gapY * (GRID_ROWS - 1),
            Gravity.START or Gravity.CENTER_VERTICAL
        ).apply {
            leftMargin = (lastW * 0.44f).toInt()
        }
    }

    private fun applyAppSelection(animate: Boolean) {
        val list = activeApps()
        val app = list.getOrNull(appIndex) ?: run {
            apKicker.text = if (musicMode) "MUSIC · 0 APPS" else "ALL APPS · 0 INSTALLED"
            apCount.text = "00 / 00"
            apName.text = if (musicMode) "No music apps" else "No apps"
            apCat.text = ""
            apUsed.text = ""
            return
        }
        val accent = app.accent
        apKicker.setTextColor(accent)
        apKicker.text = if (musicMode) "MUSIC · ${list.size} ${if (list.size == 1) "APP" else "APPS"}" else "ALL APPS · ${list.size} INSTALLED"
        apCount.text = "%02d / %02d".format(appIndex + 1, list.size)
        apName.text = app.label
        apCat.text = app.category
        apUsed.text = app.used
        (apOpen.background as? GradientDrawable)?.setColor(accent)
        appsGlow.setAccent(accent)
        appsGlow.invalidate()
        for (i in tiles.indices) tiles[i].setFocused(i == appIndex)

        // Scroll the grid by whole rows so the highlighted tile is always one of the three visible rows
        val focusedRow = appIndex / GRID_COLS
        val maxTop = max(0, rowCount() - GRID_ROWS)
        var top = visibleTopRow.coerceIn(0, maxTop)
        if (focusedRow < top) top = focusedRow
        if (focusedRow > top + GRID_ROWS - 1) top = focusedRow - (GRID_ROWS - 1)
        top = top.coerceIn(0, maxTop)
        if (top != visibleTopRow || !animate) {
            visibleTopRow = top
            val target = -top * (cellSize + gapY).toFloat()
            if (animate) {
                gridInner.animate().cancel()
                gridInner.animate().translationY(target).setDuration(360L).setInterpolator(EASE).start()
            } else {
                gridInner.translationY = target
            }
        }
        if (animate) {
            apName.animate().cancel()
            apName.alpha = 0f
            apName.translationY = lastH * 0.01f
            apName.animate().alpha(1f).translationY(0f).setDuration(420L).setInterpolator(EASE).start()
        }
        if (appsOpen) contentDescription = gridDescription()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == lastW && h == lastH) return
        lastW = w
        lastH = h
        applyMetrics(w, h)
        post { layoutDialLayer() }
    }

    /** Keeps the hub clear of the top-left card and the Continue bar clear of the ring. */
    private fun layoutDialLayer() {
        nudgeHubBelowCard()
        limitContinueToRing()
        limitScoresToRing()
        // The hub moved (translation), so the Continue ring has to follow it.
        positionContinueRing()
    }

    /**
     * The scores panel gets the same treatment as the Continue bar: its right edge stops short of the
     * outermost orbit ring. The panel's tightest point is its top edge (it sits below the ring's centre),
     * so the width is clamped against the ring's left edge at that height.
     */
    private fun limitScoresToRing() {
        if (lastW <= 0 || lastH <= 0) return
        if (scoreBlock.visibility != View.VISIBLE || scoreBlock.width == 0) return
        val cx = lastW * 0.70f
        val cy = lastH * 0.50f
        val rr = lastH * 0.66f
        val top = absYInDial(scoreBlock).toFloat()
        val dy = top - cy
        if (kotlin.math.abs(dy) >= rr) return
        val edge = cx - kotlin.math.sqrt(rr * rr - dy * dy)
        val gap = max(dpPx(12).toFloat(), lastW * 0.012f)
        val left = absXInDial(scoreBlock).toFloat()
        val desired = (edge - gap - left).toInt().coerceAtLeast(dpPx(200))
        val lp = scoreBlock.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width == desired) return
        lp.width = desired
        scoreBlock.layoutParams = lp
    }

    /**
     * The hub is centred vertically, so a taller hub (four score rows) would push its top under the
     * top-left card. Shift it down just enough that its first line starts below the card.
     */
    private fun nudgeHubBelowCard() {
        if (lastW <= 0 || lastH <= 0 || hub.height == 0) return
        val baseTop = absYInDial(hub).toFloat()
        val cardBottom = lastH * 0.03f + lastW * 0.27f * 9f / 16f
        val wanted = cardBottom + lastH * 0.025f
        var ty = if (baseTop < wanted) wanted - baseTop else 0f
        val bottomLimit = lastH * 0.945f
        if (baseTop + ty + hub.height > bottomLimit) {
            ty = (bottomLimit - baseTop - hub.height).coerceAtLeast(0f)
        }
        hub.translationY = ty
    }

    /**
     * The Continue bar must stop just before the outermost orbit ring instead of running under it.
     * The ring is a circle at (0.70w, 0.50h) with radius 0.66h, so the allowed end of the bar
     * depends on how high it sits. Runs after layout, because that is when the bar's y is known.
     */
    private fun limitContinueToRing() {
        if (lastW <= 0 || lastH <= 0 || contBar.width == 0) return
        val cx = lastW * 0.70f
        val cy = lastH * 0.50f
        val rr = lastH * 0.66f
        val dy = (absYInDialT(contBar) + contBar.height / 2f) - cy
        if (kotlin.math.abs(dy) >= rr) return
        val edge = cx - kotlin.math.sqrt(rr * rr - dy * dy)
        val gap = max(dpPx(12).toFloat(), lastW * 0.012f)
        val left = absXInDialT(contBlock)
        val desired = (edge - gap - left).toInt().coerceAtLeast(dpPx(140))
        val lp = contBlock.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width == desired) return
        lp.width = desired
        contBlock.layoutParams = lp
    }

    private fun absXInDial(v: View): Int {
        var x = 0
        var c: View? = v
        while (c != null && c !== dialLayer) {
            x += c.left
            c = c.parent as? View
        }
        return x
    }

    private fun absYInDial(v: View): Int {
        var y = 0
        var c: View? = v
        while (c != null && c !== dialLayer) {
            y += c.top
            c = c.parent as? View
        }
        return y
    }

    /**
     * Same walk, but including translationY/X: the hub is pushed below the trending card with
     * `hub.translationY`, and anything drawn *over* the hub (the Continue focus ring, the ring clamp)
     * has to account for that or it lands a couple of lines too high.
     */
    private fun absXInDialT(v: View): Float {
        var x = 0f
        var c: View? = v
        while (c != null && c !== dialLayer) {
            x += c.left + c.translationX
            c = c.parent as? View
        }
        return x
    }

    private fun absYInDialT(v: View): Float {
        var y = 0f
        var c: View? = v
        while (c != null && c !== dialLayer) {
            y += c.top + c.translationY
            c = c.parent as? View
        }
        return y
    }

    /** All sizes are fractions of the screen height, like the design's cqh units, so it scales with the TV. */
    private fun applyMetrics(w: Int, h: Int) {
        val f = h.toFloat()
        fun px(v: TextView, size: Float) = v.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        px(kicker, f * 0.022f)
        px(counter, f * 0.022f)
        px(title, f * 0.115f)
        px(meta, f * 0.028f)
        px(contLabel, f * 0.020f)
        px(contTime, f * 0.018f)
        px(scoreHead, f * 0.018f)
        px(trendKicker, f * 0.020f)
        px(hint, f * 0.018f)
        px(status, f * 0.018f)
        px(apKicker, f * 0.022f)
        px(apCount, f * 0.022f)
        px(apName, f * 0.090f)
        px(apCat, f * 0.030f)
        px(apUsed, f * 0.020f)
        px(appsHint, f * 0.018f)
        px(setKicker, f * 0.022f)
        px(setName, f * 0.090f)
        px(setSub, f * 0.030f)
        px(setBack, f * 0.026f)
        px(setHint, f * 0.018f)
        val setBackH = (f * 0.016f).roundToInt()
        val setBackW = (f * 0.032f).roundToInt()
        setBack.setPadding(setBackW, setBackH, setBackW, setBackH)
        for (p in listOf(apOpen, apBack)) {
            px(p, f * 0.026f)
            val hp = (f * 0.016f).roundToInt()
            val wp = (f * 0.032f).roundToInt()
            p.setPadding(wp, hp, wp, hp)
        }

        val titleLp = title.layoutParams as? LinearLayout.LayoutParams
        if (titleLp != null) {
            titleLp.topMargin = (f * 0.030f).toInt()
            titleLp.bottomMargin = (f * 0.020f).toInt()
            title.layoutParams = titleLp
        }
        val contLp = contBlock.layoutParams as? LinearLayout.LayoutParams
        if (contLp != null) {
            contLp.topMargin = (f * 0.050f).toInt()
            contLp.width = (w * 0.30f).toInt()
            contBlock.layoutParams = contLp
        }
        val scoreLp = scoreBlock.layoutParams as? LinearLayout.LayoutParams
        if (scoreLp != null) {
            scoreLp.topMargin = (f * 0.030f).toInt()
            scoreLp.width = (w * 0.30f).toInt()
            scoreBlock.layoutParams = scoreLp
        }
        (scoreBlock.background as? GradientDrawable)?.cornerRadius = f * 0.016f
        scoreBlock.setPadding(
            (w * 0.013f).toInt(), (f * 0.014f).toInt(),
            (w * 0.013f).toInt(), (f * 0.014f).toInt()
        )
        (scoreDot.layoutParams as? LinearLayout.LayoutParams)?.let {
            val d = (f * 0.011f).toInt()
            it.width = d; it.height = d; it.rightMargin = (f * 0.012f).toInt()
            scoreDot.layoutParams = it
        }
        for (row in scoreRows) row.applyMetrics(f, w)
        val barLp = contBar.layoutParams as? LinearLayout.LayoutParams
        if (barLp != null) {
            barLp.topMargin = (f * 0.016f).toInt()
            barLp.height = max(dpPx(3), (f * 0.004f).roundToInt())
            contBar.layoutParams = barLp
        }
        val timeLp = contTime.layoutParams as? LinearLayout.LayoutParams
        if (timeLp != null) {
            timeLp.topMargin = (f * 0.014f).toInt()
            contTime.layoutParams = timeLp
        }
        // Trending takes the PiP card's rectangle exactly: same width/height (16:9), same position, same corners.
        val panelW = (w * 0.27f).roundToInt()
        val panelH = (panelW * 9f / 16f).roundToInt()
        val panelPadX = (w * 0.012f).toInt()
        bleedPanel.layoutParams = LayoutParams(panelW, panelH, Gravity.TOP or Gravity.START).apply {
            // Same left edge as the hub column (6%), so the card lines up with the text below it
            leftMargin = (w * 0.06f).toInt()
            topMargin = (h * 0.03f).toInt()
        }
        px(trendKicker, f * 0.015f)
        (trendKicker.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = panelPadX; it.topMargin = (h * 0.012f).toInt(); trendKicker.layoutParams = it
        }
        px(featureLabel, f * 0.019f)
        (featureLabel.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = panelPadX; it.bottomMargin = (h * 0.024f).toInt()
            it.rightMargin = (w * 0.06f).toInt()
            featureLabel.layoutParams = it
        }
        val dotSize = max(dpPx(3), (f * 0.0055f).roundToInt())
        val dotGap = max(dpPx(3), (w * 0.004f).roundToInt())
        for ((i, dot) in featureDotViews.withIndex()) {
            (dot.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = dotSize; it.height = dotSize; it.leftMargin = if (i > 0) dotGap else 0
                dot.layoutParams = it
            }
        }
        (featureDots.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.rightMargin = (w * 0.012f).toInt(); it.bottomMargin = (f * 0.016f).toInt()
            featureDots.layoutParams = it
        }

        hub.layoutParams = LayoutParams((w * 0.44f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = (w * 0.06f).toInt()
        }
        hint.layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM).apply {
            leftMargin = (w * 0.06f).toInt()
            bottomMargin = (f * 0.050f).toInt()
        }
        appsHub.layoutParams = LayoutParams((w * 0.30f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = (w * 0.06f).toInt()
        }
        val apNameLp = apName.layoutParams as? LinearLayout.LayoutParams
        if (apNameLp != null) {
            apNameLp.topMargin = (f * 0.030f).toInt()
            apNameLp.bottomMargin = (f * 0.020f).toInt()
            apName.layoutParams = apNameLp
        }
        val actionsLp = apOpen.parent?.let { (it as LinearLayout).layoutParams as? LinearLayout.LayoutParams }
        if (actionsLp != null) {
            actionsLp.topMargin = (f * 0.060f).toInt()
            (apOpen.parent as LinearLayout).layoutParams = actionsLp
        }
        val usedLp = apUsed.layoutParams as? LinearLayout.LayoutParams
        if (usedLp != null) {
            usedLp.topMargin = (f * 0.030f).toInt()
            apUsed.layoutParams = usedLp
        }

        gapX = (w * 0.024f).roundToInt()
        gapY = (f * 0.030f).toInt()
        cellSize = ((w * 0.50f - gapX * (GRID_COLS - 1)) / GRID_COLS).roundToInt()
        setHub.layoutParams = LayoutParams((w * 0.30f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = (w * 0.06f).toInt()
        }
        val setNameLp = setName.layoutParams as? LinearLayout.LayoutParams
        if (setNameLp != null) {
            setNameLp.topMargin = (f * 0.030f).toInt()
            setNameLp.bottomMargin = (f * 0.020f).toInt()
            setName.layoutParams = setNameLp
        }
        val setBackLp = setBack.layoutParams as? LinearLayout.LayoutParams
        if (setBackLp != null) {
            setBackLp.topMargin = (f * 0.060f).toInt()
            setBack.layoutParams = setBackLp
        }
        for (row in setRows) row.applyMetrics(f, w)
        setList.layoutParams = LayoutParams((w * 0.51f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = (w * 0.44f).toInt()
        }
        setHint.layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM).apply {
            leftMargin = (w * 0.06f).toInt()
            bottomMargin = (f * 0.050f).toInt()
        }
        appsHint.layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM).apply {
            leftMargin = (w * 0.06f).toInt()
            bottomMargin = (f * 0.050f).toInt()
        }
        status.layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.BOTTOM).apply {
            rightMargin = (w * 0.050f).toInt()
            bottomMargin = (f * 0.050f).toInt()
        }
        buildGrid()
        if (appsOpen) {
            visibleTopRow = (appIndex / GRID_COLS).coerceAtMost(max(0, rowCount() - GRID_ROWS))
            applyAppSelection(animate = false)
        }
        applySettingsSelection()
        // PiP card: the same rectangle as the trending tile, sharing its left edge with the hub column
        val pipW = (w * 0.27f).roundToInt()
        val pipH = (pipW * 9f / 16f).roundToInt()
        if (pipExpanded) {
            pipRoot.layoutParams = LayoutParams(w, h, Gravity.TOP or Gravity.START).apply {
                leftMargin = 0
                topMargin = 0
            }
        } else {
            pipRoot.layoutParams = LayoutParams(pipW, pipH, Gravity.TOP or Gravity.START).apply {
                leftMargin = (w * 0.06f).toInt()
                topMargin = (h * 0.03f).toInt()
            }
        }
        val pipPadX = (w * 0.012f).toInt()
        (pipTag.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = pipPadX; it.topMargin = (h * 0.012f).toInt(); pipTag.layoutParams = it
        }
        (pipMeta.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = pipPadX; it.rightMargin = pipPadX; it.bottomMargin = (h * 0.016f).toInt(); pipMeta.layoutParams = it
        }
        pipTag.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.016f)
        pipMeta.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.019f)
        val pipBarH = max(dpPx(3), (f * 0.004f).roundToInt())
        (pipBarTrack.layoutParams as? FrameLayout.LayoutParams)?.let { it.height = pipBarH; pipBarTrack.layoutParams = it }
        (pipBarFill.layoutParams as? FrameLayout.LayoutParams)?.let { it.height = pipBarH; pipBarFill.layoutParams = it }
        requestLayout()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(trendTick)
        handler.postDelayed(trendTick, TREND_MS)
        for (i in scoreTicks.indices) {
            val tick = scoreTicks[i]
            handler.removeCallbacks(tick)
            if (scoreRows[i].items.size > 1) handler.postDelayed(tick, SCORE_MS + i * (SCORE_MS / 4))
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        handler.removeCallbacksAndMessages(null)
        dial.stop()
    }

    private fun dpPx(v: Int): Int = context.dpPx(v)

    // ---------- Pieces ----------

    /**
     * One scores row: league badge, home crest, teams and score, away crest, minute. The last row is the
     * "next" one, so it is tagged and shows kickoff times instead of the word FT.
     */
    private inner class ScoreRow(private val upcoming: Boolean) {
        val wrap = LinearLayout(context)
        private val nextTag = TextView(context)
        private val badge = ImageView(context)
        private val homeCrest = ImageView(context)
        private val homeName = TextView(context)
        private val score = TextView(context)
        private val awayName = TextView(context)
        private val awayCrest = ImageView(context)
        private val minute = TextView(context)

        var items: List<OrbitScore> = emptyList()
        var index = 0

        init {
            wrap.orientation = LinearLayout.HORIZONTAL
            wrap.gravity = Gravity.CENTER_VERTICAL
            nextTag.typeface = Typeface.MONOSPACE
            nextTag.letterSpacing = 0.10f
            nextTag.text = "next"
            nextTag.maxLines = 1
            nextTag.visibility = if (upcoming) View.VISIBLE else View.GONE
            for (iv in listOf(badge, homeCrest, awayCrest)) {
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                iv.setImageDrawable(null)
            }
            homeName.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            awayName.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            score.typeface = Typeface.MONOSPACE
            minute.typeface = Typeface.MONOSPACE
            for (tv in listOf(homeName, awayName, score, minute)) {
                tv.maxLines = 1
                tv.ellipsize = TextUtils.TruncateAt.END
            }
            wrap.addView(nextTag, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            wrap.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            wrap.addView(homeCrest, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            wrap.addView(homeName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            wrap.addView(score, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            wrap.addView(awayName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            wrap.addView(awayCrest, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            wrap.addView(minute, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Fixed columns: the names take the slack, score sits centred, minute is right-aligned, so
            // every row keeps the same vertical lines however long the team names are.
            homeName.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            awayName.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            score.gravity = Gravity.CENTER
            minute.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            wrap.visibility = View.GONE
        }

        fun set(list: List<OrbitScore>) {
            items = list
            if (index >= list.size) index = 0
            wrap.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        }

        fun applyMetrics(f: Float, w: Int) {
            nextTag.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.018f)
            homeName.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.0185f)
            awayName.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.0185f)
            score.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.021f)
            minute.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.017f)
            val icon = (f * 0.024f).toInt()
            val tagW = (w * 0.034f).toInt()
            val scoreW = (w * 0.040f).toInt()
            val minuteW = (w * 0.038f).toInt()
            (nextTag.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = tagW
                it.rightMargin = (w * 0.004f).toInt()
                nextTag.layoutParams = it
            }
            for (iv in listOf(badge, homeCrest, awayCrest)) {
                (iv.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.width = icon; it.height = icon
                    iv.layoutParams = it
                }
            }
            (badge.layoutParams as? LinearLayout.LayoutParams)?.let { it.rightMargin = (w * 0.005f).toInt(); badge.layoutParams = it }
            (homeCrest.layoutParams as? LinearLayout.LayoutParams)?.let { it.rightMargin = (w * 0.004f).toInt(); homeCrest.layoutParams = it }
            (homeName.layoutParams as? LinearLayout.LayoutParams)?.let { it.width = 0; it.weight = 1f; homeName.layoutParams = it }
            (score.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = scoreW
                it.leftMargin = (w * 0.004f).toInt(); it.rightMargin = (w * 0.004f).toInt()
                score.layoutParams = it
            }
            (awayName.layoutParams as? LinearLayout.LayoutParams)?.let { it.width = 0; it.weight = 1f; awayName.layoutParams = it }
            (awayCrest.layoutParams as? LinearLayout.LayoutParams)?.let { it.leftMargin = (w * 0.004f).toInt(); awayCrest.layoutParams = it }
            (minute.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = minuteW
                it.leftMargin = (w * 0.004f).toInt()
                minute.layoutParams = it
            }
            (wrap.layoutParams as? LinearLayout.LayoutParams)?.let { it.topMargin = (f * 0.010f).toInt(); wrap.layoutParams = it }
        }

        /** Paints the current match, unless an earlier row already shows it. */
        fun render(shown: MutableSet<String>) {
            if (items.isEmpty()) {
                wrap.visibility = View.GONE
                return
            }
            var guard = 0
            while (guard < items.size) {
                val s = items[index % items.size]
                val key = s.league + "|" + s.home + "|" + s.away
                if (shown.add(key)) break
                index = (index + 1) % items.size
                guard++
            }
            val s = items[index % items.size]
            wrap.visibility = View.VISIBLE
            val accent = currentAccent()
            val colour = if (s.live) SCORE_LIVE else MUTED
            if (!s.badge.isNullOrEmpty()) { badge.loadUrl(s.badge, 64); badge.visibility = View.VISIBLE } else badge.visibility = View.INVISIBLE
            if (!s.homeLogo.isNullOrEmpty()) { homeCrest.loadUrl(s.homeLogo, 64); homeCrest.visibility = View.VISIBLE } else homeCrest.visibility = View.INVISIBLE
            if (!s.awayLogo.isNullOrEmpty()) { awayCrest.loadUrl(s.awayLogo, 64); awayCrest.visibility = View.VISIBLE } else awayCrest.visibility = View.INVISIBLE
            homeName.text = s.home
            homeName.setTextColor(FG)
            awayName.text = s.away
            awayName.setTextColor(FG)
            score.text = if (s.upcoming) "v" else "${s.homeScore}\u2013${s.awayScore}"
            score.setTextColor(if (s.live) accent else FG)
            minute.text = when {
                s.live -> s.minute
                s.upcoming -> s.kickoff
                else -> "FT"
            }
            minute.setTextColor(colour)
            nextTag.setTextColor(colour)
        }
    }

    /** One row of the Settings view: title + value on the left, chips on the right. */
    private inner class SettingRow(ctx: Context, titleText: String, valueText: String, labels: List<String>, values: List<String>) {
        val root = LinearLayout(ctx)
        val valueView = TextView(ctx)
        private val titleView = TextView(ctx)
        private val chipRow = LinearLayout(ctx)
        val chips = ArrayList<TextView>()
        val values = values
        private val chipLabels = labels
        var selected = 0

        init {
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            titleView.text = titleText
            titleView.setTextColor(FG)
            titleView.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            titleView.maxLines = 1
            valueView.text = valueText
            valueView.setTextColor(MUTED)
            valueView.typeface = Typeface.MONOSPACE
            valueView.maxLines = 2
            texts.addView(titleView)
            texts.addView(valueView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            chipRow.orientation = LinearLayout.HORIZONTAL
            chipRow.gravity = Gravity.CENTER_VERTICAL
            for ((i, label) in labels.withIndex()) {
                val c = TextView(ctx).apply {
                    text = label
                    gravity = Gravity.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                }
                c.setOnClickListener {
                    settingsRow = setRows.indexOf(this@SettingRow)
                    selected = i
                    applySettingsSelection()
                    onSettingChange?.invoke(settingsRow, values[i])
                }
                chips.add(c)
                chipRow.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            root.addView(chipRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun applyMetrics(f: Float, w: Int) {
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.030f)
            valueView.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.020f)
            (valueView.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.topMargin = (f * 0.006f).toInt()
                valueView.layoutParams = it
            }
            root.setPadding((w * 0.026f).toInt(), (f * 0.026f).toInt(), (w * 0.026f).toInt(), (f * 0.026f).toInt())
            for ((i, c) in chips.withIndex()) {
                c.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.022f)
                c.setPadding((w * 0.022f).toInt(), (f * 0.014f).toInt(), (w * 0.022f).toInt(), (f * 0.014f).toInt())
                (c.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.leftMargin = if (i > 0) (w * 0.012f).toInt() else 0
                    c.layoutParams = it
                }
            }
            val lp = root.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.topMargin = (f * 0.024f).toInt()
                root.layoutParams = lp
            }
        }

        fun paint(focusedRow: Boolean) {
            val radius = lastH * 0.026f
            val accent = currentAccent()
            root.background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(0xFF14171E.toInt())
                if (focusedRow) setStroke(dpPx(2), accent) else setStroke(dpPx(1), Color.argb(13, 255, 255, 255))
            }
            titleView.setTextColor(if (focusedRow) FG else Color.argb(220, 0xF3, 0xF1, 0xEC))
            chipRow.alpha = if (focusedRow) 1f else 0.72f
            for ((i, c) in chips.withIndex()) {
                val on = i == selected
                c.setTextColor(if (on) BG else MUTED)
                c.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    if (on) setColor(accent) else {
                        setColor(Color.TRANSPARENT)
                        setStroke(dpPx(1), Color.argb(36, 255, 255, 255))
                    }
                }
            }
        }
    }

    /** The radial accent glow behind the Apps view (same background as the dial). */
    private class OrbitGlowView(ctx: Context) : View(ctx) {
        private var accent = 0xFF7CF2C1.toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun setAccent(c: Int) { accent = c }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.drawColor(BG)
            val a = (accent and 0x00FFFFFF) or (41 shl 24)
            paint.shader = RadialGradient(w * 0.70f, h * 0.50f, h * 0.85f,
                intArrayOf(a, Color.TRANSPARENT), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            paint.style = Paint.Style.FILL
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        }
    }

    /** One square app tile: monogram circle in the app's accent colour + label, with a star when favorited. */
    private inner class AppTile(ctx: Context, private val app: OrbitApp, private val position: Int) {
        val root = FrameLayout(ctx)
        private val monogram = TextView(ctx)
        private val label = TextView(ctx)
        private val star = TextView(ctx)

        init {
            root.layoutParams = FrameLayout.LayoutParams(1, 1)
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(monogram)
                addView(label)
            }
            root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            star.text = "★"
            star.gravity = Gravity.CENTER
            star.setTextColor(app.accent)
            star.typeface = Typeface.DEFAULT_BOLD
            star.visibility = if (app.favorite) View.VISIBLE else View.GONE
            root.addView(star, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END))

            monogram.text = app.label.take(1).uppercase()
            monogram.gravity = Gravity.CENTER
            monogram.setTextColor(BG)
            monogram.typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            monogram.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                app.accent,
                blend(app.accent, BG, 0.45f)
            )).apply { shape = GradientDrawable.OVAL }

            label.text = app.label
            label.setTextColor(FG)
            label.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            label.maxLines = 1
            label.ellipsize = TextUtils.TruncateAt.END
            label.gravity = Gravity.CENTER

            root.setOnClickListener { onAppOpen?.invoke(position) }
            root.setOnLongClickListener { onAppLongPress?.invoke(position); true }
        }

        fun setFocused(focused: Boolean) {
            val f = lastH.toFloat()
            val mono = (f * 0.07f).roundToInt()
            (monogram.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = mono; it.height = mono; monogram.layoutParams = it
            }
            monogram.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.034f)
            val labelLp = label.layoutParams as? LinearLayout.LayoutParams
            if (labelLp != null) {
                labelLp.topMargin = (f * 0.016f).toInt()
                labelLp.width = (cellSize * 0.88f).toInt()
                label.layoutParams = labelLp
            }
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.022f)
            (star.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.topMargin = (f * 0.012f).toInt(); it.rightMargin = (f * 0.014f).toInt()
                star.layoutParams = it
            }
            star.setTextSize(TypedValue.COMPLEX_UNIT_PX, f * 0.024f)
            val radius = f * 0.034f
            root.background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(if (focused) blend(app.accent, 0xFF14171E.toInt(), 0.14f) else 0xFF14171E.toInt())
                if (focused) setStroke(dpPx(2), app.accent) else setStroke(dpPx(1), Color.argb(13, 255, 255, 255))
            }
            root.animate().cancel()
            root.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f)
                .setDuration(300L).setInterpolator(EASE).start()
            root.translationZ = if (focused) dpPx(10).toFloat() else 0f
            label.setTextColor(if (focused) 0xFFFFFFFF.toInt() else FG)
            star.setTextColor(if (focused) 0xFF0C0D11.toInt() else app.accent)
        }

        private fun blend(a: Int, b: Int, t: Float): Int {
            fun mix(x: Int, y: Int) = (x * (1f - t) + y * t).roundToInt().coerceIn(0, 255)
            return Color.argb(255, mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)), mix(Color.blue(a), Color.blue(b)))
        }
    }
}

/**
 * The dial itself: a background radial glow, three orbit rings, a tick ring that turns, and the item pills.
 * Only the focused item and its two neighbours on each side are drawn (|delta| <= 2), exactly like the design.
 */
private class OrbitDialView(context: Context) : View(context) {

    private companion object {
        const val STEP = 30f
        const val VISIBLE_STEPS = 2
    }

    var items: List<OrbitItem> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var index = 0

    /** The gear in the middle is a focusable stop of the dial (Settings). */
    var gearFocused = false
        set(value) {
            field = value
            invalidate()
        }

    private var spin = 0f
    private var animator: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val density = resources.displayMetrics.density

    fun moveTo(i: Int, animate: Boolean) {
        val target = i * STEP
        animator?.cancel()
        if (!animate) {
            spin = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(spin, target).apply {
            duration = 900L
            interpolator = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
            addUpdateListener {
                spin = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
    }

    private fun alpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).roundToInt() shl 24)

    private fun wrapDelta(k: Int, i: Int): Int {
        val n = items.size
        var t = ((k - i) % n + n) % n
        if (t > n / 2) t -= n
        return t
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.70f
        val cy = h * 0.50f
        val radius = h * 0.34f
        val accent = items[index.coerceIn(0, items.size - 1)].accent

        // Background radial glow, centred on the dial
        paint.shader = RadialGradient(
            cx, cy, h * 0.85f,
            intArrayOf(alpha(accent, 0.16f), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.FILL
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // Three faint concentric orbit rings (the first is the item circle)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, density)
        val rings = listOf(0.34f to 0.14f, 0.50f to 0.10f, 0.66f to 0.07f)
        for ((r, a) in rings) {
            paint.color = alpha(accent, a)
            canvas.drawCircle(cx, cy, h * r, paint)
        }

        // Lens: a small ring at the dial's centre
        paint.color = alpha(accent, 0.55f)
        canvas.drawCircle(cx, cy, h * 0.065f, paint)

        // Gear (Settings) in the centre: dark disc, accent ring and glow, teeth turning with the dial.
        // It scales up and gains a bright outline while the dial's focus is on it.
        val gearR = h * if (gearFocused) 0.0585f else 0.055f
        paint.style = Paint.Style.FILL
        if (gearFocused) {
            for (step in 3 downTo 1) {
                paint.color = alpha(accent, 0.13f / step)
                canvas.drawCircle(cx, cy, gearR * (1.35f + 0.16f * step), paint)
            }
        }
        paint.color = alpha(accent, if (gearFocused) 0.20f else 0.07f)
        canvas.drawCircle(cx, cy, gearR * 1.35f, paint)
        paint.shader = RadialGradient(cx - gearR * 0.35f, cy - gearR * 0.45f, gearR * 1.8f,
            intArrayOf(0xFF232732.toInt(), 0xFF14171E.toInt()), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, gearR, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (gearFocused) max(2f, density * 1.8f) else max(1.5f, density * 1.2f)
        paint.color = alpha(accent, if (gearFocused) 1f else 0.40f)
        canvas.drawCircle(cx, cy, gearR - paint.strokeWidth / 2f, paint)
        if (gearFocused) {
            paint.strokeWidth = max(1f, density)
            paint.color = alpha(accent, 0.55f)
            canvas.drawCircle(cx, cy, gearR + h * 0.014f, paint)
        }
        val u = gearR * 0.62f / 12f
        paint.strokeWidth = 1.6f * u
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = accent
        canvas.drawCircle(cx, cy, 3.2f * u, paint)
        canvas.drawCircle(cx, cy, 7.4f * u, paint)
        canvas.save()
        canvas.rotate(spin, cx, cy)
        for (k in 0 until 8) {
            val rad = Math.toRadians((k * 45).toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            canvas.drawLine(cx + c * 6.4f * u, cy + s * 6.4f * u, cx + c * 9.4f * u, cy + s * 9.4f * u, paint)
        }
        canvas.restore()
        paint.strokeCap = Paint.Cap.BUTT
        paint.style = Paint.Style.FILL

        // Ticks every 10 degrees, every third one a larger accent tick. The ring turns with the dial.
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
            canvas.drawRect(cx + radius, cy - thick / 2f, cx + radius + len, cy + thick / 2f, paint)
            canvas.restore()
            deg += 10
        }

        // Pills: only the focused item and two on each side
        textPaint.textSize = h * 0.030f
        val pillH = h * 0.068f
        val fontMetrics = textPaint.fontMetrics
        for (k in items.indices) {
            val delta = wrapDelta(k, index)
            if (delta > VISIBLE_STEPS || delta < -VISIBLE_STEPS) continue
            val angle = k * STEP - spin
            val rad = Math.toRadians(angle.toDouble())
            val px = cx + radius * cos(rad).toFloat()
            val py = cy + radius * sin(rad).toFloat()
            val itemAccent = items[k].accent
            val label = items[k].label
            val textW = textPaint.measureText(label)
            val pillW = max(h * 0.22f, textW + h * 0.05f)
            val left = px - pillW / 2f
            val top = py - pillH / 2f
            val rect = RectF(left, top, left + pillW, top + pillH)
            val focused = delta == 0 && !gearFocused

            if (focused) {
                // Soft glow behind the focused pill (three fades rather than a blur, which would cost frames)
                paint.style = Paint.Style.FILL
                for (step in 3 downTo 1) {
                    val grow = h * 0.008f * step
                    paint.color = alpha(itemAccent, 0.10f / step)
                    canvas.drawRoundRect(RectF(rect.left - grow, rect.top - grow, rect.right + grow, rect.bottom + grow),
                        pillH / 2f + grow, pillH / 2f + grow, paint)
                }
                paint.color = itemAccent
                canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, paint)
                textPaint.color = 0xFF0C0D11.toInt()
            } else {
                // Dim the pill by blending into the background rather than fading the whole pill, so the tick
                // ring behind it cannot shine through the label
                paint.style = Paint.Style.FILL
                paint.color = 0xFF121419.toInt()
                canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = max(1f, density)
                paint.color = alpha(itemAccent, 0.28f)
                val inset = paint.strokeWidth / 2f
                canvas.drawRoundRect(RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset),
                    pillH / 2f, pillH / 2f, paint)
                textPaint.color = 0xFF707172.toInt()
            }
            paint.style = Paint.Style.FILL

            val baseline = py - (fontMetrics.ascent + fontMetrics.descent) / 2f
            canvas.drawText(label, px, baseline, textPaint)
        }
    }
}

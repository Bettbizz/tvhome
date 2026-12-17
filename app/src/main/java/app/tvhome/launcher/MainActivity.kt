package app.tvhome.launcher

import android.app.Activity
import android.app.AlertDialog
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

internal const val STYLE_CARD = 0
internal const val STYLE_CIRCLE = 1
internal const val STYLE_CIRCLE_LARGE = 2

internal data class AppItem(
    val label: String,
    val component: ComponentName,
    val icon: Drawable
) {
    val key: String get() = component.flattenToString()
}

internal data class TmdbItem(
    val title: String,
    val overview: String,
    val backdropUrl: String,
    val tileUrl: String,
    val mediaType: String,
    // When the item came from MovieBox's own feed we already know its subjectId, so tiles deep-link with no lookup.
    val subjectId: String? = null,
    // TMDB's own id, used to open the exact title in Bizflix
    val tmdbId: Int? = null
)

internal class Tile(
    val label: String,
    val iconDrawable: Drawable?,
    val imageUrl: String?,
    val glyph: String?,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
    val onFocused: (() -> Unit)? = null
)

internal class VH(
    val root: LinearLayout,
    val icon: ImageView,
    val glyph: TextView,
    val label: TextView
) : RecyclerView.ViewHolder(root)

internal fun Context.dpPx(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

/** Round clip where the radius is a fraction of the view's width (0.5 = a circle). */
internal fun roundClip(v: View, fraction: Float) {
    v.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, view.width * fraction)
        }
    }
    v.clipToOutline = true
}

/** Round clip with a fixed corner radius in pixels. */
internal fun roundClipPx(v: View, radiusPx: Float) {
    v.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }
    v.clipToOutline = true
}

/**
 * Small image loader for a low-RAM TV: 2 download threads max, 16 MB bitmap cache,
 * images decoded at reduced size in RGB_565 (half the memory of the default).
 * keepOld = keep the previous picture until the new one is ready, then fade it in (used for the full-screen backdrop).
 */
internal object ImageLoader {
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun show(view: ImageView, bmp: Bitmap, fade: Boolean) {
        view.setImageBitmap(bmp)
        if (fade) {
            view.alpha = 0.5f
            view.animate().alpha(1f).setDuration(400).start()
        }
    }

    fun load(view: ImageView, url: String, targetW: Int, keepOld: Boolean) {
        view.tag = url
        val cached = cache.get(url)
        if (cached != null) {
            show(view, cached, keepOld)
            return
        }
        if (!keepOld) view.setImageDrawable(null)
        pool.execute {
            try {
                val conn = URL(url).openConnection()
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val bytes = conn.getInputStream().use { it.readBytes() }
                val bounds = BitmapFactory.Options()
                bounds.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetW) sample *= 2
                val opts = BitmapFactory.Options()
                opts.inSampleSize = sample
                opts.inPreferredConfig = Bitmap.Config.RGB_565
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (bmp != null) {
                    cache.put(url, bmp)
                    view.post {
                        if (view.tag == url) show(view, bmp, keepOld)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.i("TvHome", "img fail ${url.take(70)}: ${e.javaClass.simpleName}")
            }
        }
    }
}

internal fun ImageView.loadUrl(url: String, targetW: Int = 300, keepOld: Boolean = false) {
    if (url.isEmpty()) return
    ImageLoader.load(this, url, targetW, keepOld)
}

internal class TileAdapter(private val ctx: Context, private val style: Int) : RecyclerView.Adapter<VH>() {
    var tiles: List<Tile> = emptyList()

    override fun getItemCount(): Int = tiles.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val circle = style == STYLE_CIRCLE || style == STYLE_CIRCLE_LARGE
        val tileW = when (style) { STYLE_CIRCLE_LARGE -> 118; STYLE_CIRCLE -> 100; else -> 252 }
        val tileH = when (style) { STYLE_CIRCLE_LARGE -> 118; STYLE_CIRCLE -> 100; else -> 142 }
        val inset = 3

        val icon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        if (circle) {
            roundClip(icon, 0.5f)
        } else {
            roundClipPx(icon, ctx.dpPx(14).toFloat())
        }

        val glyph = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        fun cardBg(focused: Boolean): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = if (circle) ctx.dpPx(tileW).toFloat() else ctx.dpPx(17).toFloat()
            setColor(Color.parseColor(if (focused) "#3A4158" else "#202433"))
            setStroke(if (focused) ctx.dpPx(3) else 0, Color.WHITE)
        }

        val cardContent = FrameLayout(ctx).apply {
            background = cardBg(false)
        }
        cardContent.addView(
            icon,
            FrameLayout.LayoutParams(
                ctx.dpPx(tileW - inset * 2),
                ctx.dpPx(tileH - inset * 2),
                Gravity.CENTER
            )
        )
        cardContent.addView(
            glyph,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val label = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = true
            isClickable = true
            isLongClickable = true
            layoutParams = RecyclerView.LayoutParams(
                ctx.dpPx(tileW),
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = ctx.dpPx(28)
            }
        }

        root.addView(cardContent, LinearLayout.LayoutParams(ctx.dpPx(tileW), ctx.dpPx(tileH)))

        val labelParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = ctx.dpPx(8)
        }
        root.addView(label, labelParams)

        root.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) (if (circle) 1.12f else 1.08f) else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.translationZ = if (hasFocus) 16f else 0f
            cardContent.background = cardBg(hasFocus)
            label.setTextColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#B3FFFFFF"))
            if (hasFocus) {
                val t = v.tag as? Tile
                t?.onFocused?.invoke()
            }
        }
        return VH(root, icon, glyph, label)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = tiles[position]
        holder.root.tag = t
        if (t.imageUrl != null) {
            holder.icon.visibility = View.VISIBLE
            holder.icon.loadUrl(t.imageUrl, 300)
            holder.glyph.visibility = View.GONE
            holder.label.visibility = View.VISIBLE
            holder.label.text = t.label
        } else if (t.iconDrawable != null) {
            holder.icon.visibility = View.VISIBLE
            holder.icon.setImageDrawable(t.iconDrawable)
            holder.glyph.visibility = View.GONE
            holder.label.visibility = View.VISIBLE
            holder.label.text = t.label
        } else {
            holder.icon.visibility = View.GONE
            holder.glyph.visibility = View.VISIBLE
            holder.glyph.text = t.glyph ?: t.label
            holder.label.visibility = View.VISIBLE
            holder.label.text = t.label
        }
        holder.root.setOnClickListener { t.onClick() }
        val lc = t.onLongClick
        holder.root.setOnLongClickListener {
            if (lc != null) { lc(); true } else false
        }
    }
}

class MainActivity : Activity() {

    private lateinit var scroll: ScrollView
    private lateinit var heroBackdropImage: ImageView
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroDesc: TextView
    private lateinit var watchButton: TextView
    private class ResumeCard(
        val box: LinearLayout, val main: LinearLayout, val icon: ImageView, val kicker: TextView, val title: TextView,
        val controls: LinearLayout?, val playPause: TextView?, val accent: String, val defaultKicker: String
    )
    private class ResumeSpotlight(
        val box: LinearLayout, val art: ImageView, val kicker: TextView, val title: TextView, val meta: TextView, val button: TextView
    )
    private lateinit var watchCard: ResumeCard
    private lateinit var listenCard: ResumeCard
    private lateinit var resumeSpotlight: ResumeSpotlight
    private var spotlightAction: (() -> Unit)? = null
    private lateinit var channelsRow: RecyclerView
    private val channelsAdapter by lazy { TileAdapter(this, STYLE_CIRCLE_LARGE) }
    private lateinit var appsRow: RecyclerView
    private lateinit var topPicksRow: RecyclerView
    private lateinit var inputsRow: RecyclerView
    private lateinit var inputsLabel: TextView
    private lateinit var favoritesRow: RecyclerView

    private val favoritesAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private val topPicksAdapter by lazy { TileAdapter(this, STYLE_CARD) }
    private val appsAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private val inputsAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private val pinnedAdapter by lazy { TileAdapter(this, STYLE_CARD) }
    private lateinit var pinnedRow: RecyclerView
    private lateinit var pinnedLabel: TextView
    private lateinit var matchesPill: TextView
    private var apps: List<AppItem> = emptyList()
    private var trendingMovies: List<TmdbItem> = emptyList()
    // Bizflix's Continue Watching, read in the background (its library file needs root) and reused on the UI thread
    private var bizflixContinueCache: List<BizflixContent.Title> = emptyList()

    // Hero rotation items: the resume item (Bizflix in Aurora/Orbit, MovieBox in Classic) then the trending titles
    private class HeroItem(
        val title: String, val desc: String, val kicker: String, val backdropUrl: String,
        val resume: Boolean = false, val subjectId: String? = null, val percent: Int = 0,
        val bizflix: BizflixContent.Title? = null
    )
    private var heroItems: List<HeroItem> = emptyList()
    private lateinit var heroProgress: LinearLayout
    private lateinit var heroProgressFill: View
    private lateinit var heroProgressRest: View

    private var currentHeroIndex = 0
    private val heroHandler = Handler(Looper.getMainLooper())
    private lateinit var heroRunnable: Runnable
    private val previewHandler = Handler(Looper.getMainLooper())
    private var previewRunnable: Runnable? = null

    // Backdrop changes every 12 seconds, and holds still while you are on the Watch button, the resume box or the trending row
    private val heroIntervalMs = 12000L
    private val HERO_ROTATE_MAX = 10   // how many trending items the hero auto-cycles (keeps banner decoding bounded)

    private val heroAuraA = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor("#663A7BFF"), Color.parseColor("#00222A44"))).apply { shape = GradientDrawable.OVAL }
    private val heroAuraB = GradientDrawable(GradientDrawable.Orientation.BL_TR, intArrayOf(Color.parseColor("#66FF7A59"), Color.parseColor("#00110E1C"))).apply { shape = GradientDrawable.OVAL }
    private val heroAuraC = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#3342E8C6"), Color.parseColor("#00000000"))).apply { shape = GradientDrawable.OVAL }

    // Apps the "Movies" and "Live" shortcuts open by default. Hold OK on Live or on the Watch button to change them.
    private val defaultTargets = mapOf(
        "movies" to "com.community.mbox.tv",
        "live" to "com.world.youcinetv"
    )

    // Apps that count for the "Continue watching" box
    private val defaultMediaPackages = setOf(
        BizflixContent.PKG,
        "com.community.mbox.tv",
        "com.world.youcinetv",
        "io.gh.reisxd.tizentube.cobalt",
        "com.playfy.tv",
        "com.spotify.tv.android"
    )

    // TMDB is signed in with the v4 token in TmdbAuth (the old v3 query key is rejected).

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    // ---------- Orbit home style (docs/designs/orbit.html + updatedorbit.html) ----------
    // In Orbit mode nothing from the Aurora/Classic layout is built: the dial / apps / music screens are the whole
    // home screen and the same wiring (apps, channels, Bizflix, AI DJ, panels) is driven from them and the Menu key.
    private var orbit: OrbitHomeView? = null
    private var orbitContinueAction: (() -> Unit)? = null
    private var orbitContinueTitle: String = ""
    private var orbitContinueRefreshedAt = 0L
    private var centerLongFired = false
    private var pipAppPkg: String? = null
    private var relayShownUrl: String? = null
    private var returningToBizflix = false
    /** URL of a PiP the viewer closed with Back: don't pop the same stream back up until it changes. */
    private var pipDismissedUrl: String? = null
    private var orbitAppsCache: List<OrbitApp> = emptyList()
    private var orbitMusicCache: List<OrbitApp> = emptyList()
    private val orbitPipRetry = Runnable { if (orbit != null) refreshOrbitPip() }
    private val orbitPipTick = object : Runnable {
        override fun run() {
            val o = orbit ?: return
            // The card appears when Home was pressed during playback and we have the stream to mirror.
            // It then keeps playing on its own; only returning / leaving the home screen hides it again.
            if (!o.isPipShown() && pipGateFresh()) refreshOrbitPip()
            orbitHandler.postDelayed(this, 4_000L)
        }
    }

    /** True when a video was playing as Home was pressed (or is still playing now) and we know its stream. */
    private fun pipGateFresh(): Boolean {
        val relay = StreamRelay.latest ?: return false
        if (relay.url.isEmpty()) return false
        if (StreamRelay.playingRecently() != null) return true
        val leftAt = prefs().getLong("left_time", 0L)
        if (leftAt <= 0L) return false
        if (System.currentTimeMillis() - leftAt > 30_000L) return false
        // Home pressed while the audio was up (music/video apps)
        if (prefs().getBoolean("left_playing", false)) return true
        // Bizflix's player reports "paused" as it leaves when Home is pressed: that message is
        // created at ~the same moment as the Home key, so it still proves a video was on screen.
        // A video paused by hand goes quiet well before Home, so its old timestamp fails here.
        return relay.at >= leftAt - 1_500L
    }
    private val orbitHandler = Handler(Looper.getMainLooper())
    private val centerLongPress = Runnable {
        // Held OK: the short-cut action (direct app / favorites / AI DJ card)
        centerLongFired = true
        val o = orbit ?: return@Runnable
        android.util.Log.i("TvHome", "longPress pip=${o.isPipFocused()} expanded=${o.isPipExpanded()} trend=${o.isTrendFocused()} cont=${o.isContinueFocused()}")
        if (o.isAppsOpen()) o.appsLongPress()
        else if (o.isPipFocused() || o.isPipExpanded()) o.pipReturnToApp()
        else if (!o.isTrendFocused() && !o.isContinueFocused()) o.longPressCurrent()
    }

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)
    private fun pinnedSet(): Set<String> = prefs().getStringSet("pins", emptySet()) ?: emptySet()

    private fun homeStyle(): String = prefs().getString("home_style", "aurora") ?: "aurora"
    private fun isAuroraHome(): Boolean = homeStyle() == "aurora"
    private fun isOrbitHome(): Boolean = homeStyle() == "orbit"

    /** Trending, the hero and the live row come from Bizflix in Aurora and Orbit; Classic stays MovieBox. */
    private fun usesBizflixHome(): Boolean = homeStyle() != "classic"
    private fun homeStyleLabel(): String = when (homeStyle()) {
        "orbit" -> "Orbit · the dial"
        "classic" -> "Classic · original layout"
        else -> "Aurora · hero and rows"
    }
    private fun setHomeStyle(style: String) {
        prefs().edit().putString("home_style", style).apply()
        recreate()
    }

    // Thin side inset: rows run to the screen edges and scroll under them, only text and the first tile are inset
    private fun sidePad(): Int = dpPx(28)

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#E6FFFFFF"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(sidePad(), dpPx(6), sidePad(), 0)
    }

    private fun makeRow(a: TileAdapter): RecyclerView = RecyclerView(this).apply {
        layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
        this.adapter = a
        clipToPadding = false
        clipChildren = false
        setPadding(sidePad(), dpPx(8), sidePad(), dpPx(6))
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Orbit builds its own (much smaller) screen and returns; everything below is the Aurora/Classic home.
        if (isOrbitHome()) {
            buildOrbitHome()
            return
        }

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0D14"))
        }

        // --- 0. FULL-SCREEN BACKDROP (the hero) + dark fades so text stays readable ---
        heroBackdropImage = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val scrimLeft = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#E60A0D14"), Color.parseColor("#800A0D14"), Color.parseColor("#000A0D14"))
            )
        }
        val scrimBottom = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#000A0D14"), Color.parseColor("#990A0D14"), Color.parseColor("#F00A0D14"))
            )
        }
        val full = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        rootLayout.addView(heroBackdropImage, full)
        // Aurora glow blobs (Option 2) - subtle, behind content
        val auraA = View(this).apply { background = heroAuraA; alpha = 0.85f }
        val auraB = View(this).apply { background = heroAuraB; alpha = 0.75f }
        val auraC = View(this).apply { background = heroAuraC; alpha = 0.65f }
        rootLayout.addView(auraA, FrameLayout.LayoutParams(dpPx(420), dpPx(420)).apply { gravity = Gravity.TOP or Gravity.START; leftMargin = dpPx(40); topMargin = dpPx(20) })
        rootLayout.addView(auraB, FrameLayout.LayoutParams(dpPx(360), dpPx(360)).apply { gravity = Gravity.TOP or Gravity.END; rightMargin = dpPx(220); topMargin = dpPx(60) })
        rootLayout.addView(auraC, FrameLayout.LayoutParams(dpPx(520), dpPx(220)).apply { gravity = Gravity.BOTTOM or Gravity.END; rightMargin = dpPx(60); bottomMargin = dpPx(120) })
        rootLayout.addView(scrimLeft, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootLayout.addView(scrimBottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(0, dpPx(24), 0, dpPx(40))
        }

        // --- 1. TOP NAVIGATION BAR ---
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sidePad(), 0, sidePad(), dpPx(16))
        }

        // Profile button: the Bizzfy logo on a dark green circle
        val profileAvatar = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#123524"))
            setImageResource(R.drawable.profile_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dpPx(3), dpPx(3), dpPx(3), dpPx(3))
            roundClip(this, 0.5f)
            isFocusable = true
            isClickable = true
            setOnClickListener { showProfileMenu() }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.15f else 1f).scaleY(if (hasFocus) 1.15f else 1f).setDuration(120).start()
            }
        }
        navBar.addView(profileAvatar, LinearLayout.LayoutParams(dpPx(46), dpPx(46)))

        val navTabs = listOf("Search", "Home", "Live", "Apps", "Watch + Listen")
        for ((index, tab) in navTabs.withIndex()) {
            val pill = TextView(this).apply {
                text = tab
                setTextColor(Color.parseColor(if (index == 1) "#000000" else "#DEFFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dpPx(20), dpPx(8), dpPx(20), dpPx(8))
                isFocusable = true
                isClickable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpPx(20).toFloat()
                    setColor(Color.parseColor(if (index == 1) "#FFFFFF" else "#661F2430"))
                }
                setOnClickListener {
                    when (tab) {
                        "Search" -> showSearch()
                        "Home" -> { scroll.smoothScrollTo(0, 0); watchButton.requestFocus() }
                        "Live" -> showLiveChannels()
                        "Apps" -> scroll.smoothScrollTo(0, appsRow.top)
                        "Watch + Listen" -> showWatchListen()
                    }
                }
                if (tab == "Live") {
                    isLongClickable = true
                    setOnLongClickListener {
                        pickTarget("live", "Choose the app for Live")
                        true
                    }
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().scaleX(if (hasFocus) 1.08f else 1f).scaleY(if (hasFocus) 1.08f else 1f).setDuration(120).start()
                    val bg = background as? GradientDrawable
                    bg?.setColor(Color.parseColor(if (hasFocus) "#3A4158" else if (index == 1) "#FFFFFF" else "#661F2430"))
                    setTextColor(Color.parseColor(if (hasFocus) "#FFFFFF" else if (index == 1) "#000000" else "#DEFFFFFF"))
                }
            }
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dpPx(12)
            }
            navBar.addView(pill, params)
        }

        navBar.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))

        val settingsIcon = TextView(this).apply {
            text = "⚙️"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding(dpPx(10), dpPx(6), dpPx(10), dpPx(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(20).toFloat()
                setColor(Color.TRANSPARENT)
            }
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.15f else 1f).scaleY(if (hasFocus) 1.15f else 1f).setDuration(120).start()
                val bg = v.background as? GradientDrawable
                bg?.setColor(if (hasFocus) Color.parseColor("#E61A1F2E") else Color.TRANSPARENT)
                bg?.setStroke(if (hasFocus) dpPx(2) else 0, Color.WHITE)
            }
        }
        navBar.addView(settingsIcon)

        val clock = TextClock(this).apply {
            setFormat12Hour("h:mm")
            setFormat24Hour("HH:mm")
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpPx(16), 0, dpPx(12), 0)
        }
        val brandLabel = TextView(this).apply {
            text = "Bizzfy TV"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        navBar.addView(clock)
        navBar.addView(brandLabel)

        contentContainer.addView(navBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Flexible gap: pushes the hero text and the rows toward the bottom of the screen when there is room
        contentContainer.addView(View(this), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(24), 1f))

        // --- 2. HERO TEXT (over the full-screen backdrop) + RESUME BOX ---
        heroKicker = TextView(this).apply {
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
        }
        heroTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(8f, 0f, 2f, Color.parseColor("#99000000"))
        }
        heroDesc = TextView(this).apply {
            text = "Loading latest entertainment releases..."
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(6f, 0f, 1f, Color.parseColor("#99000000"))
        }
        watchButton = TextView(this).apply {
            text = "Watch now"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dpPx(32), dpPx(11), dpPx(32), dpPx(11))
            isFocusable = true
            isClickable = true
            isLongClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(24).toFloat()
                setColor(Color.parseColor("#55FFFFFF"))
            }
            setOnClickListener {
                val bizflixResume = currentHeroBizflixResume()
                if (bizflixResume != null) {
                    recordMedia(BizflixContent.PKG)
                    BizflixContent.openPlayer(this@MainActivity, bizflixResume)
                    return@setOnClickListener
                }
                val resumeId = currentHeroResumeId()
                if (resumeId != null) {
                    recordMedia(AppCatalog.MBOX)
                    TvSystem.startActivityView(this@MainActivity, MovieBoxHistory.deepLink(resumeId))
                } else {
                    openMovie(currentHeroSubjectId(), currentHeroTitle() ?: "")
                }
            }
            setOnLongClickListener {
                pickTarget("movies", "Choose the app for Movies")
                true
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.06f else 1f).scaleY(if (hasFocus) 1.06f else 1f).setDuration(120).start()
                val bg = background as? GradientDrawable
                bg?.setColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#55FFFFFF"))
                setTextColor(Color.parseColor(if (hasFocus) "#000000" else "#FFFFFF"))
            }
        }

        // Small "● 4 live matches" label beside Watch now (PlayFy's matches); opens the matches card
        matchesPill = TextView(this).apply {
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dpPx(16), dpPx(8), dpPx(18), dpPx(8))
            isFocusable = true
            isClickable = true
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(20).toFloat()
                setColor(Color.parseColor("#33000000"))
                setStroke(dpPx(1), Color.parseColor("#40FFFFFF"))
            }
            setOnClickListener { showMatches() }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.06f else 1f).scaleY(if (hasFocus) 1.06f else 1f).setDuration(120).start()
                (background as? GradientDrawable)?.setColor(Color.parseColor(if (hasFocus) "#3A4158" else "#33000000"))
            }
        }
        val heroButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            addView(watchButton)
            addView(matchesPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dpPx(16)
            })
        }

        val heroTextLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroKicker)
            addView(heroTitle)
            addView(heroDesc)
            val bp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            bp.topMargin = dpPx(16)
            addView(heroButtons, bp)
        }

        // "Continue watching" and "Continue listening" cards: app icon + app name, on the right of the hero text
        watchCard = makeResumeCard("CONTINUE WATCHING", "#3B82F6")
        listenCard = makeResumeCard("CONTINUE LISTENING", "#22C55E", withControls = true)
        resumeSpotlight = makeResumeSpotlight()

        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END or Gravity.BOTTOM
            clipChildren = false
            if (isAuroraHome()) {
                addView(resumeSpotlight.box)
                addView(listenCard.box, LinearLayout.LayoutParams(dpPx(360), dpPx(72)).apply { topMargin = dpPx(12) })
            } else {
                addView(watchCard.box, LinearLayout.LayoutParams(dpPx(340), dpPx(72)))
                addView(listenCard.box, LinearLayout.LayoutParams(dpPx(340), dpPx(72)).apply { topMargin = dpPx(12) })
            }
        }

        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            clipChildren = false
            setPadding(sidePad(), 0, sidePad(), 0)
            addView(heroTextLayout, LinearLayout.LayoutParams(dpPx(640), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(rightColumn)
        }
        contentContainer.addView(heroRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Orange resume progress bar, end to end under the hero; shown only while the hero is on the resume movie
        heroProgressFill = View(this).apply { setBackgroundColor(Color.parseColor("#F59E0B")) }
        heroProgressRest = View(this).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) }
        heroProgress = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(sidePad(), dpPx(14), sidePad(), 0)
            addView(heroProgressFill, LinearLayout.LayoutParams(0, dpPx(5), 30f))
            addView(heroProgressRest, LinearLayout.LayoutParams(0, dpPx(5), 70f))
        }
        contentContainer.addView(heroProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // --- 3. CONTENT ROWS ---
        pinnedLabel = sectionLabel("Pinned")
        pinnedRow = makeRow(pinnedAdapter)
        topPicksRow = makeRow(topPicksAdapter)
        favoritesRow = makeRow(favoritesAdapter)
        appsRow = makeRow(appsAdapter)
        inputsLabel = sectionLabel("Inputs & Sources")
        inputsRow = makeRow(inputsAdapter)
        channelsRow = makeRow(channelsAdapter)
        val hint = TextView(this).apply {
            text = "Hold OK on an app to add or remove it from Favorites  •  Hold OK on Live or Watch now to choose which app they open"
            setTextColor(Color.parseColor("#66FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(sidePad(), dpPx(8), sidePad(), 0)
        }

        // Pinned channels/matches (hidden until you pin something)
        contentContainer.addView(pinnedLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpPx(28) })
        contentContainer.addView(pinnedRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(146)))
        val trendingTitle = if (isAuroraHome()) "Trending on Bizflix" else "Trending Movies & TV"
        contentContainer.addView(
            sectionLabel(trendingTitle),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpPx(32)
            }
        )
        if (isAuroraHome()) {
            contentContainer.addView(topPicksRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(184)))
            val liveHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(sidePad(), dpPx(8), sidePad(), 0)
                addView(TextView(this@MainActivity).apply {
                    text = "Live 24/7"
                    setTextColor(Color.parseColor("#E6FFFFFF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    typeface = Typeface.DEFAULT_BOLD
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply {
                    text = "See all >"
                    setTextColor(Color.parseColor("#B8C7FF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    isFocusable = true; isClickable = true
                    setPadding(dpPx(12), dpPx(8), dpPx(12), dpPx(8))
                    background = GradientDrawable().apply { cornerRadius = dpPx(14).toFloat(); setColor(Color.parseColor("#3320293A")); setStroke(dpPx(1), Color.parseColor("#44FFFFFF")) }
                    setOnClickListener { startActivity(Intent(this@MainActivity, ChannelsActivity::class.java)) }
                    setOnFocusChangeListener { v, hasFocus ->
                        (v.background as? GradientDrawable)?.setColor(Color.parseColor(if (hasFocus) "#3A4158" else "#3320293A"))
                        (v.background as? GradientDrawable)?.setStroke(dpPx(if (hasFocus) 2 else 1), Color.parseColor(if (hasFocus) "#FFFFFFFF" else "#44FFFFFF"))
                    }
                })
            }
            contentContainer.addView(liveHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentContainer.addView(channelsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(156)))
        } else {
            // A static "Resume" tile (last MovieBox movie) fixed at the left; the Trending row scrolls to its right
            val continueTile = makeContinueTile()
            val trendingRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                setPadding(sidePad(), 0, 0, 0)
                addView(continueTile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(topPicksRow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            contentContainer.addView(trendingRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(184)))
        }
        contentContainer.addView(sectionLabel("Favorite Apps"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(favoritesRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(146)))
        contentContainer.addView(sectionLabel("Your apps"),LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(appsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(146)))
        contentContainer.addView(inputsLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(inputsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(146)))
        contentContainer.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(contentContainer)
        }

        rootLayout.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(rootLayout)
        panel = OverlayPanel(this, rootLayout)

        initHeroCycler()
        loadApps(true)
        fetchTrending()
        TvSystem.startArcKeeper(this)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, filter)
        receiverRegistered = true
        // Pick up installs/removals that happened while the launcher was not in the foreground
        loadApps(false)
        // The slideshow only runs while the launcher is on screen (Aurora/Classic only)
        userInteracted = false
        if (orbit == null) {
            heroHandler.removeCallbacks(heroRunnable)
            heroHandler.postDelayed(heroRunnable, heroIntervalMs)
        }
    }

    override fun onResume() {
        super.onResume()
        TvSystem.clearBootToTv(this)
        Housekeeping.daily(this)
        refreshResumeBox()
        if (orbit != null) {
            refreshOrbitPip()
            orbitHandler.removeCallbacks(orbitPipRetry)
            orbitHandler.postDelayed(orbitPipRetry, 1500L)
            orbitHandler.removeCallbacks(orbitPipTick)
            orbitHandler.postDelayed(orbitPipTick, 10_000L)
            refreshScores()
            orbitHandler.removeCallbacks(scoresTick)
            orbitHandler.postDelayed(scoresTick, 45_000L)
        }
        MusicWatcher.addListener(musicListener)
        MusicWatcher.refreshSoon(300)
        AppCatalog.addListener(catalogListener)
        refreshMatches()
        refreshPins()
        refreshContinueMovie()
        TvSystem.warmUpTvCtl(this)
        if (trendingMovies.isEmpty()) fetchTrending()
    }

    override fun onStop() {
        super.onStop()
        MusicWatcher.removeListener(musicListener)
        AppCatalog.removeListener(catalogListener)
        orbitHandler.removeCallbacks(orbitPipTick)
        orbitHandler.removeCallbacks(scoresTick)
        if (orbit != null) {
            // Leaving the home screen: stop our mirrored stream and free the rectangle (trending owns it again)
            orbit?.hidePip()
            StreamRelay.showOnHome = false
            relayShownUrl = null
            returningToBizflix = false
            // Leaving Home re-arms the PiP: coming back to the same stream may show it again.
            pipDismissedUrl = null
        }
        if (orbit == null) heroHandler.removeCallbacks(heroRunnable)
        if (receiverRegistered) {
            try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        heroHandler.removeCallbacksAndMessages(null)
        previewHandler.removeCallbacksAndMessages(null)
        orbitHandler.removeCallbacksAndMessages(null)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (orbit == null) scroll.smoothScrollTo(0, 0)
        refreshResumeBox()
        if (orbit != null) {
            refreshOrbitPip()
            orbitHandler.removeCallbacks(orbitPipRetry)
            orbitHandler.postDelayed(orbitPipRetry, 1500L)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {}

    // ---------- Orbit home ----------

    private fun buildOrbitHome() {
        val root = FrameLayout(this).apply { setBackgroundColor(OrbitHomeView.BG) }
        val view = OrbitHomeView(this)
        view.setItems(
            listOf(
                OrbitItem("Live 24/7", Color.parseColor("#ffb547")),
                OrbitItem("Movies", Color.parseColor("#7ca6ff")),
                OrbitItem("Series", Color.parseColor("#ff7a6b")),
                OrbitItem("Apps", Color.parseColor("#7cf2c1")),
                OrbitItem("Music", Color.parseColor("#c79bff"))
            )
        )
        view.setItemMeta(0, "Bizflix · live TV and 24/7")
        view.setItemMeta(1, "Bizflix · trending now")
        view.setItemMeta(2, "Series in Bizflix")
        view.setItemMeta(3, "All installed apps")
        view.setItemMeta(4, "Spotify · AI DJ")
        view.setContinue(null, "Start a movie, a channel or a song", 0)
        view.onOpen = { i -> openOrbitItem(i) }
        view.onLongPress = { i -> longPressOrbitItem(i) }
        view.onTrendingClick = { i -> trendingMovies.getOrNull(i)?.let { openMovie(it.subjectId, it.title) } }
        view.onAppOpen = { i -> openOrbitApp(i) }
        view.onAppLongPress = { i -> toggleOrbitAppFavorite(i) }
        view.onSettingChange = { row, value -> onOrbitSetting(row, value) }
        view.onPipReturn = { returnToPip() }
        view.onContinueOpen = {
            val action = orbitContinueAction
            if (action != null) action() else view.showStatus("Nothing to resume yet")
        }
        val trendOn = prefs().getString("orbit_trending", "on") != "off"
        view.setTrendingVisible(trendOn)
        view.setSettingsValues(homeStyle(), trendOn)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        orbit = view
        setContentView(root)
        panel = OverlayPanel(this, root)

        loadApps(true)
        fetchTrending()
        refreshOrbitContinue()
        refreshOrbitPip()
        TvSystem.startArcKeeper(this)
    }

    /** Okay on the dial: the same actions the Aurora and Classic home screens use, never demo text. */
    private fun openOrbitItem(index: Int) {
        val o = orbit ?: return
        when (index) {
            0 -> { o.showStatus("Opening ${o.currentLabel()}"); openOrbitLive() }
            1 -> { o.showStatus("Opening Movies"); openTarget("movies", "Movies") }
            2 -> { o.showStatus("Opening Series"); openTarget("movies", "Series") }
            3 -> o.openApps()
            4 -> o.openMusicApps()
        }
    }

    /** Holding Okay: all live channels, Bizflix search, Favorites, or the AI DJ / Watch + Listen card. */
    private fun longPressOrbitItem(index: Int) {
        val o = orbit ?: return
        o.showStatus("Opening ${o.currentLabel()}")
        when (index) {
            0 -> if (BizflixContent.installed(this)) BizflixContent.openLiveChannels(this) else openTarget("live", "Live")
            1, 2 -> if (BizflixContent.installed(this)) BizflixContent.openSearch(this) else openTarget("movies", if (index == 2) "Series" else "Movies")
            3 -> showOrbitFavorites()
            4 -> showOrbitRadio()
        }
    }

    /** Live 24/7 opens Bizflix's 24/7 grid; without Bizflix it falls back to Brody's channel grid. */
    private fun openOrbitLive() {
        if (BizflixContent.installed(this)) {
            BizflixContent.openChannels247(this)
        } else if (isInstalled(BrodyContent.PKG)) {
            startActivity(Intent(this, ChannelsActivity::class.java))
        } else {
            Toast.makeText(this, "Bizflix isn't installed · opening the Live app", Toast.LENGTH_SHORT).show()
            openTarget("live", "Live")
        }
    }

    // ----- Orbit Apps / Music grid -----

    /** Music grid: real music apps plus TizenTube (the main YouTube client) as the owner asked. */
    private fun isOrbitMusicApp(pkg: String): Boolean =
        isMusicApp(pkg) || pkg == "io.gh.reisxd.tizentube.cobalt" || pkg == "com.google.android.youtube.tvmusic"

    private fun orbitMusicAppItems(): List<AppItem> = apps.filter { isOrbitMusicApp(it.component.packageName) }

    /** Open the highlighted app in the Apps grid or the Music grid (the same launch the other styles use). */
    private fun openOrbitApp(index: Int) {
        val o = orbit ?: return
        val list = if (o.isMusicOpen()) orbitMusicCache else orbitAppsCache
        val item = list.getOrNull(index) ?: return
        val app = apps.firstOrNull { it.component.packageName == item.pkg } ?: return
        o.showStatus("Opening ${app.label}")
        launch(app)
    }

    /** Hold OK on a tile: add or remove it from Favorites (the same list the other styles use). */
    private fun toggleOrbitAppFavorite(index: Int) {
        val o = orbit ?: return
        val list = if (o.isMusicOpen()) orbitMusicCache else orbitAppsCache
        val item = list.getOrNull(index) ?: return
        val app = apps.firstOrNull { it.component.packageName == item.pkg } ?: return
        toggleFavorite(app)
    }

    private val orbitPalette = listOf(
        "#ffb547", "#7ca6ff", "#ff7a6b", "#7cf2c1", "#c79bff", "#6bd6ff",
        "#8fa3ff", "#5fe0d0", "#ff9ec7", "#ffd36b", "#a4e35c", "#ff8f5a"
    )

    private fun orbitRecentMap(): Map<String, Long> {
        val recent = try { RecentApps.entries(this) } catch (_: Exception) { emptyList() }
        val map = HashMap<String, Long>()
        for ((pkg, ts) in recent) if (!map.containsKey(pkg)) map[pkg] = ts
        return map
    }

    private fun orbitCategoryLabel(pkg: String, label: String): String {
        val l = label.lowercase()
        val watchPkgs = setOf(
            BizflixContent.PKG, AppCatalog.MBOX, AppCatalog.YOUCINE, AppCatalog.PLAYFY,
            "io.gh.reisxd.tizentube.cobalt", "com.streamflixreborn.streamflix",
            "com.google.android.youtube.tv", "com.google.android.youtube.tvkids", "com.netflix.ninja",
            "com.disney.disneyplus", "com.amazon.amazonvideo.livingroom"
        )
        return when {
            isMusicApp(pkg) -> "Listen"
            pkg in watchPkgs || listOf("tv", "flix", "movie", "cinema", "tube", "stream", "video").any { l.contains(it) } -> "Watch"
            pkg.contains("game") || l.contains("game") -> "Play"
            else -> "Tools"
        }
    }

    /** Apps grid data: favorites first, then every other app; a star marks the favorites. */
    private fun buildOrbitApps(): List<OrbitApp> {
        val favs = favList().toSet()
        val recent = orbitRecentMap()
        val list = apps.mapIndexed { i, app ->
            val pkg = app.component.packageName
            OrbitApp(
                app.label,
                orbitCategoryLabel(pkg, app.label),
                lastOpenedLabel(recent[pkg]),
                Color.parseColor(orbitPalette[i % orbitPalette.size]),
                pkg,
                favorite = app.key in favs
            )
        }
        return list.sortedWith(compareByDescending<OrbitApp> { it.favorite }.thenBy { it.label.lowercase() })
    }

    /** Music grid data: the apps above (music apps + TizenTube), favorites first. */
    private fun buildOrbitMusicApps(): List<OrbitApp> {
        val favs = favList().toSet()
        val recent = orbitRecentMap()
        val list = orbitMusicAppItems().mapIndexed { i, app ->
            val pkg = app.component.packageName
            OrbitApp(app.label, "Listen", lastOpenedLabel(recent[pkg]), Color.parseColor(orbitPalette[i % orbitPalette.size]),
                pkg, favorite = app.key in favs)
        }
        return list.sortedWith(compareByDescending<OrbitApp> { it.favorite }.thenBy { it.label.lowercase() })
    }

    private fun lastOpenedLabel(ts: Long?): String {
        if (ts == null || ts <= 0L) return "Not opened yet"
        val diff = System.currentTimeMillis() - ts
        return when {
            diff < 0L -> "Last opened recently"
            diff < 60_000L -> "Last opened just now"
            diff < 3_600_000L -> "Last opened ${(diff / 60_000L).coerceAtLeast(1)} min ago"
            diff < 86_400_000L -> "Last opened ${diff / 3_600_000L} h ago"
            diff < 2 * 86_400_000L -> "Last opened yesterday"
            diff < 7 * 86_400_000L -> "Last opened ${diff / 86_400_000L} days ago"
            diff < 14 * 86_400_000L -> "Last opened last week"
            else -> "Last opened ${(diff / (30 * 86_400_000L)).coerceAtLeast(1)} months ago"
        }
    }

    // ----- Orbit Music (long press: AI DJ card) -----

    /** Everything under Music that is not an app: the AI DJ, Spotify, the music app list, Watch + Listen. */
    private fun showOrbitRadio() {
        val items = ArrayList<OverlayPanel.Item>()
        MusicWatcher.latest?.let { np ->
            items.add(
                OverlayPanel.Item(
                    "♪", listOfNotNull(np.title, np.artist).joinToString(" · ").ifEmpty { "Music" },
                    (if (np.playing) "Playing on " else "Paused · ") + WatchListen.appLabel(this, np.pkg)
                ) { playMusicAppFromHome(np.pkg) }
            )
        }
        items.add(
            OverlayPanel.Item("🎧", "AI DJ", if (DjSet.running) DjSet.status.ifEmpty { "Playing a set" } else "Mixes songs like a DJ") {
                TvMenus.showDj(this, panel, null, { f -> runOnUiThread(f) })
            }
        )
        if (isInstalled("com.spotify.tv.android")) {
            items.add(OverlayPanel.Item("S", "Open Spotify", "Music on the TV") { playMusicAppFromHome("com.spotify.tv.android") })
        }
        items.add(OverlayPanel.Item("♫", "Music apps", if (DjSet.running) "AI DJ is playing" else "Everything that plays music") {
            showOrbitMusicApps()
        })
        items.add(OverlayPanel.Item("⇄", "Watch + Listen", "Music from one app, video from another") { showWatchListen() })
        panel.show("orbit-radio", "Music", items)
    }

    /** Every installed music app (MusicApps knows Spotify, Tuneln, Deezer and any app Android files as audio). */
    private fun showOrbitMusicApps(radioBack: Boolean = false) {
        val music = orbitMusicAppItems()
        val back: (() -> Unit)? = if (radioBack) ({ showOrbitRadio() }) else null
        if (music.isEmpty()) {
            Toast.makeText(this, "No music app found. Install Spotify or another music app.", Toast.LENGTH_SHORT).show()
            return
        }
        val items = music.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label, "OK play") { playMusicAppFromHome(app.component.packageName) }
        }
        panel.show("orbit-music", "Music apps", items, back = back)
    }

    /** Long-press Apps: the favorites row of the other styles, as a card. */
    private fun showOrbitFavorites() {
        val favApps = favList().mapNotNull { k -> apps.firstOrNull { it.key == k } }
        if (favApps.isEmpty()) {
            Toast.makeText(this, "No Favorites yet · hold OK on an app tile to add one", Toast.LENGTH_SHORT).show()
            orbit?.openApps()
            return
        }
        fun detail(fav: Boolean) = if (fav) "★ In Favorites · OK open · ◀/▶ remove" else "OK open · ◀/▶ add"
        val items = favApps.map { app ->
            OverlayPanel.Item(
                app.label.take(2).uppercase(), app.label, "★ In Favorites · OK open · ◀/▶ remove",
                onAdjust = { _ ->
                    val list = ArrayList<String>(favList())
                    val added = if (list.remove(app.key)) false else list.add(app.key)
                    prefs().edit().putString("favs", list.joinToString("|")).apply()
                    Toast.makeText(this, if (added) "${app.label} added to Favorites" else "${app.label} removed from Favorites", Toast.LENGTH_SHORT).show()
                    detail(added)
                },
                onClick = { launch(app) }
            )
        }
        panel.show("orbit-favs", "Favorite apps", items, back = { showMoreApps() })
    }

    /** Pinned channels and matches: the Pinned row of the other styles, as a card. */
    private fun showOrbitPinned(back: (() -> Unit)? = null) {
        val pins = Pins.list(this)
        if (pins.isEmpty()) {
            Toast.makeText(this, "Nothing pinned yet · pin channels and matches from their cards", Toast.LENGTH_SHORT).show()
            return
        }
        val items = pins.map { pin ->
            OverlayPanel.Item(pin.title.take(2).uppercase(), pin.title, "OK open", onClick = {
                recordMedia(pin.pkg)
                Tapper.play(this, pin.pkg, pin.title)
            })
        }
        panel.show("orbit-pinned", "Pinned", items, compact = true, back = back)
    }

    // ----- Orbit Settings view (gear at the centre of the dial) -----

    /** Rows: 0 Home style, 1 Trending strip, 2 Launcher updates, 3 More (the full launcher card). */
    private fun onOrbitSetting(row: Int, value: String) {
        val o = orbit ?: return
        val trendOn = prefs().getString("orbit_trending", "on") != "off"
        when (row) {
            0 -> {
                o.setSettingsValues(value, trendOn)
                if (value != homeStyle()) {
                    Toast.makeText(this, "Home style: $value", Toast.LENGTH_SHORT).show()
                    setHomeStyle(value)
                }
            }
            1 -> {
                val on = value == "on"
                prefs().edit().putString("orbit_trending", value).apply()
                o.setTrendingVisible(on)
                o.setSettingsValues(homeStyle(), on)
            }
            2 -> {
                o.showStatus("Checking for updates…")
                updateLauncher()
            }
            3 -> showOrbitMenu()
        }
    }

    /** The Menu key in Orbit: everything the Aurora/Classic layout keeps on the home screen, one card away. */
    private fun showOrbitMenu() {
        val items = ArrayList<OverlayPanel.Item>()
        orbitContinueAction?.let { action ->
            items.add(OverlayPanel.Item("▶", "Continue · $orbitContinueTitle", "Pick up where you left off") { action() })
        }
        items.add(OverlayPanel.Item("⌕", "Search", "Apps and trending titles") { showSearch() })
        if (BizflixContent.installed(this)) {
            items.add(OverlayPanel.Item("B", "Search in Bizflix", "Bizflix's own catalogue") { BizflixContent.openSearch(this) })
        }
        items.add(OverlayPanel.Item("▦", "Apps", "Every installed app · hold OK on a tile for Favorites") { showMoreApps() })
        items.add(OverlayPanel.Item("★", "Favorite apps", "${favList().size} saved") { showOrbitFavorites() })
        val pins = Pins.list(this).size
        items.add(OverlayPanel.Item("◎", "Pinned", if (pins == 0) "Nothing pinned yet" else "$pins pinned") { showOrbitPinned({ showOrbitMenu() }) })
        val matches = AppCatalog.entries(this, AppCatalog.PLAYFY)
        items.add(
            OverlayPanel.Item("●", "Live sports", if (BizflixContent.installed(this)) "Today's matches in Bizflix" else if (matches.isEmpty()) "Nothing read from PlayFy yet" else "${matches.size} matches") {
                showMatches()
            }
        )
        items.add(OverlayPanel.Item("⇄", "Watch + Listen", "Music from one app, video from another") { showWatchListen() })
        items.add(OverlayPanel.Item("⎆", "TV inputs", "HDMI 1 and 2, AV, antenna, cable") { showSourcePanel() })
        items.add(OverlayPanel.Item("✨", "Home style", homeStyleLabel()) { showHomeStyle { showOrbitMenu() } })
        items.add(OverlayPanel.Item("▣", "TV menu", "Picture, sound, AI DJ, sleep, recents") { showMenuPanel() })
        items.add(OverlayPanel.Item("⚙", "Launcher settings", "Update, remote buttons, backup, screensaver") { showProfileMenu() })
        panel.show("orbitmenu", "Bizzfy TV", items)
    }

    /** The home-style chooser: Aurora, Classic or the Orbit dial. Same home_style value the other styles use. */
    private fun showHomeStyle(back: (() -> Unit)? = null) {
        val options = listOf(
            "orbit" to "Orbit · the dial",
            "aurora" to "Aurora · hero and rows",
            "classic" to "Classic · original layout"
        )
        val current = homeStyle()
        val items = options.map { (value, label) ->
            OverlayPanel.Item(if (current == value) "●" else "○", label, if (current == value) "Chosen" else "OK to switch") {
                if (current == value) {
                    panel.hide()
                } else {
                    Toast.makeText(this, "Home style: $label", Toast.LENGTH_SHORT).show()
                    setHomeStyle(value)
                }
            }
        }
        panel.show("homestyle", "Home style", items, back = back)
    }

    // ----- Orbit Continue row -----

    private fun normTs(ts: Long): Long = if (ts in 1L..9_999_999_999L) ts * 1000L else ts

    /** The Continue row: newest of live, Bizflix and MovieBox, with a real progress bar and time left when known. */
    private fun refreshOrbitContinue() {
        val o = orbit ?: return
        updateOrbitAppMeta()
        updateOrbitTrendingMeta()
        updateOrbitRadioMeta()

        // Bizflix's library, Brody's files and the channel count go through root: at most once every 15 s
        val now = SystemClock.elapsedRealtime()
        if (now - orbitContinueRefreshedAt < 15_000L) return
        orbitContinueRefreshedAt = now
        updateOrbitLiveMetaAsync()

        Thread {
            val bizflixLast = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.continueWatching(this) }.getOrDefault(emptyList()).firstOrNull()
            } else null
            val bfProgress = if (bizflixLast != null) BizflixContent.progressFor(this, bizflixLast.name) else null
            val brodyLast = runCatching { BrodyContent.lastPlayed(this) }.getOrNull()
            val movieLast = MovieBoxHistory.list(this).firstOrNull()
            val np = MusicWatcher.latest
            runOnUiThread {
                val p = prefs()
                val liveName = p.getString("last_live_name", null)
                val liveTime = if (liveName != null) p.getLong("last_live_time", 0L) else 0L
                val bfTime = bizflixLast?.let { normTs(it.ts) } ?: 0L
                val mbTime = movieLast?.let { normTs(it.ts) } ?: 0L
                bizflixContinueCache = if (bizflixLast != null) listOf(bizflixLast) else emptyList()
                when {
                    liveTime > 0L && liveTime >= bfTime && liveTime >= mbTime -> {
                        orbitContinueAction = { openLastLiveChannel() }
                        orbitContinueTitle = liveName ?: ""
                        o.setContinue(liveName, "Live 24/7 · tune back in", 0)
                    }
                    bizflixLast != null && bfTime >= mbTime -> {
                        orbitContinueAction = {
                            recordMedia(BizflixContent.PKG)
                            BizflixContent.openPlayer(this, bizflixLast)
                        }
                        orbitContinueTitle = bizflixLast.name
                        // Real position: Bizflix's own saved progress, else the last position its player reported
                        val rTitle = p.getString("relay_title", null)
                        val rDur = p.getLong("relay_dur", 0L)
                        val rPos = p.getLong("relay_pos", 0L)
                        val relayMatches = rDur > 0L && rTitle != null &&
                            (bizflixLast.name.contains(rTitle, ignoreCase = true) || rTitle.contains(bizflixLast.name, ignoreCase = true))
                        if (bfProgress != null && bfProgress.durMs > 0L) {
                            val pos = (bfProgress.frac * bfProgress.durMs).toLong().coerceIn(0L, bfProgress.durMs)
                            val left = ((bfProgress.durMs - pos) / 60000L).coerceAtLeast(0L)
                            val pct = (bfProgress.frac * 100f + 0.5f).toInt().coerceIn(1, 99)
                            o.setContinue(bizflixLast.name, "${clockLabel(pos)} of ${clockLabel(bfProgress.durMs)} · $left min left", pct)
                        } else if (relayMatches) {
                            val pos = rPos.coerceIn(0L, rDur)
                            val left = ((rDur - pos) / 60000L).coerceAtLeast(0L)
                            val pct = (pos * 100f / rDur).toInt().coerceIn(1, 99)
                            o.setContinue(bizflixLast.name, "${clockLabel(pos)} of ${clockLabel(rDur)} · $left min left", pct)
                        } else {
                            o.setContinue(bizflixLast.name, "${bizflixLast.episodeLabel} · Resume in Bizflix", 0)
                        }
                    }
                    movieLast != null -> {
                        orbitContinueAction = {
                            prefs().edit().putLong("last_movie_time", System.currentTimeMillis()).apply()
                            TvSystem.startActivityView(this, MovieBoxHistory.deepLink(movieLast.subjectId))
                        }
                        orbitContinueTitle = movieLast.title
                        o.setContinue(movieLast.title, movieDetail(movieLast), movieLast.percent)
                    }
                    brodyLast != null -> {
                        orbitContinueAction = { openBrodyTitle(brodyLast.tmdbId?.toString(), brodyLast.title, brodyLast.mediaType) }
                        orbitContinueTitle = brodyLast.title
                        o.setContinue(brodyLast.title, "Resume on Brody's TV", 0)
                    }
                    np != null -> {
                        val song = listOfNotNull(np.title, np.artist).joinToString(" · ").ifEmpty { "Music" }
                        orbitContinueAction = { playMusicAppFromHome(np.pkg) }
                        orbitContinueTitle = song
                        o.setContinue(song, (if (np.playing) "Playing on " else "Paused · ") + WatchListen.appLabel(this, np.pkg), 0)
                    }
                    else -> {
                        orbitContinueAction = null
                        orbitContinueTitle = ""
                        o.setContinue(null, "Start a movie, a channel or a song", 0)
                    }
                }
                // The Continue row only takes focus (Up from the dial) when it can actually resume something
                o.setContinueActionable(orbitContinueAction != null)
            }
        }.start()
    }

    /** How much of the MovieBox film is left, in the "1:12:40 of 2:04:00 · 51 min left" shape. */
    private fun movieDetail(item: MovieBoxHistory.Item): String {
        var total = item.durationMs
        var pos = item.positionMs
        if (total in 1L..999L) {                  // a few builds store seconds instead of milliseconds
            total *= 1000
            pos *= 1000
        }
        if (total <= 0L) return "${item.percent}% watched on MovieBox"
        val left = ((total - pos).coerceAtLeast(0L)) / 60000L
        return "${clockLabel(pos)} of ${clockLabel(total)} · $left min left"
    }

    private fun clockLabel(ms: Long): String {
        val total = (ms / 1000L).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ----- Orbit meta lines -----

    private fun updateOrbitAppMeta() {
        orbit?.setItemMeta(3, if (apps.isEmpty()) "Loading apps…" else "${apps.size} installed")
        orbitAppsCache = buildOrbitApps()
        orbitMusicCache = buildOrbitMusicApps()
        orbit?.setApps(orbitAppsCache)
        orbit?.setMusicApps(orbitMusicCache)
    }

    private fun updateOrbitTrendingMeta() {
        val o = orbit ?: return
        val label = if (BizflixContent.installed(this)) "Bizflix" else WatchListen.appLabel(this, targetPkg("movies"))
        val movies = trendingMovies.count { it.mediaType != "tv" }
        val series = trendingMovies.count { it.mediaType == "tv" }
        o.setItemMeta(1, if (movies + series > 0) "$movies movies · $series series trending" else "Open $label")
        o.setItemMeta(2, if (series > 0) "$series series trending" else "Series in $label")
        o.setTrending(trendingMovies.map { OrbitTrend(it.title, it.backdropUrl.ifEmpty { it.tileUrl }) })
    }

    private fun updateOrbitRadioMeta() {
        val o = orbit ?: return
        val np = MusicWatcher.latest
        val dj = DjSet.current?.title
        o.setItemMeta(
            4,
            when {
                DjSet.running && !dj.isNullOrEmpty() -> "AI DJ · $dj"
                np != null -> listOfNotNull(np.title, np.artist).joinToString(" · ").ifEmpty { "Now playing" }
                else -> "Spotify · AI DJ"
            }
        )
    }

    /** Live meta in Orbit: Bizflix's remembered channels (falling back to Brody's channel count). */
    private fun updateOrbitLiveMetaAsync() {
        val o = orbit ?: return
        Thread {
            val bizflix = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.recentChannels(this, 6, BizflixContent.favouriteChannels(this)) }.getOrDefault(emptyList())
            } else emptyList()
            val last = bizflix.firstOrNull()
            val brodyCount = if (bizflix.isEmpty() && !BizflixContent.installed(this)) {
                runCatching { BrodyContent.allChannels(this).size }.getOrDefault(0)
            } else 0
            runOnUiThread {
                val lastWatched = prefs().getString("last_live_name", null)
                o.setItemMeta(
                    0,
                    when {
                        last != null && lastWatched != null -> "${bizflix.size} recent · last: $lastWatched"
                        last != null -> "${bizflix.size} recent · ${last.group ?: "Live TV"}"
                        bizflix.isNotEmpty() -> "${bizflix.size} channels ready"
                        brodyCount > 0 -> "$brodyCount channels on now"
                        else -> "Bizflix · live TV and 24/7"
                    }
                )
            }
        }.start()
    }

    private fun isInstalled(pkg: String): Boolean =
        pkg.isNotEmpty() && (packageManager.getLeanbackLaunchIntentForPackage(pkg) != null ||
            packageManager.getLaunchIntentForPackage(pkg) != null)

    /** Keys while Orbit is showing: the dial, or the Apps / Music grid when one is open. */
    private var lastOrbitNavAt = 0L
    private fun handleOrbitKey(event: KeyEvent): Boolean {
        val o = orbit ?: return false
        val down = event.action == KeyEvent.ACTION_DOWN
        // One press = one step. Some remotes send a couple of "first" downs per press, and holding a
        // direction fires an auto-repeat burst; Brody's TV filters both before moving focus, and so do we.
        val nav = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val now = SystemClock.uptimeMillis()
        val firstDown = down && event.repeatCount == 0 && (!nav || now - lastOrbitNavAt > 90L)
        if (nav && firstDown) lastOrbitNavAt = now
        if (o.isSettingsOpen()) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (firstDown) o.settingsMove(-1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (firstDown) o.settingsMove(1); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (firstDown) o.settingsAdjust(-1); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (firstDown) o.settingsAdjust(1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (firstDown) o.settingsActivate()
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.closeSettings(); true }
                KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
                else -> false
            }
        }
        if (o.isAppsOpen()) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (firstDown) o.appsMove(-1, 0); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (firstDown) o.appsMove(1, 0); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (firstDown) o.appsMove(0, -1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (firstDown) o.appsMove(0, 1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (down) {
                        if (firstDown) {
                            centerLongFired = false
                            orbitHandler.removeCallbacks(centerLongPress)
                            orbitHandler.postDelayed(centerLongPress, 650L)
                        }
                    } else {
                        orbitHandler.removeCallbacks(centerLongPress)
                        if (!centerLongFired) o.appsOpenCurrent()
                        centerLongFired = false
                    }
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.closeApps(); true }
                KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
                else -> false
            }
        }
        if (o.isPipExpanded()) {
            // The full-screen PiP owns the keys: OK (tap) steps back to the card, holding OK continues in
            // the streaming app, Back steps back to the card, directions are swallowed.
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (down) {
                        if (firstDown) {
                            centerLongFired = false
                            orbitHandler.removeCallbacks(centerLongPress)
                            orbitHandler.postDelayed(centerLongPress, 650L)
                        }
                    } else {
                        orbitHandler.removeCallbacks(centerLongPress)
                        if (!centerLongFired) o.collapsePip()
                        centerLongFired = false
                    }
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.collapsePip(); true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }
        return when (event.keyCode) {
            // One item per press. Key repeats are ignored: this TV's remote and the adb input tool can both
            // repeat a single tap, which made the dial jump two or three items.
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (firstDown) {
                    // Up walks the left column: PiP card, Continue row, trending card; from there the dial.
                    val onLeft = o.navUp()
                    val fromDial = !onLeft && !o.isPipFocused() && o.currentIndex() == 0 &&
                        !o.isGearSelected() && o.focusAboveDial()
                    if (!onLeft && !fromDial && !o.isPipFocused() && !o.isContinueFocused() && !o.isTrendFocused()) {
                        o.step(-1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (firstDown) {
                    when {
                        o.isTrendFocused() -> o.trendStep(-1)
                        o.isContinueFocused() || o.isPipFocused() -> {}   // no sideways move from those two
                        else -> o.step(-1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (firstDown) {
                    when {
                        o.isTrendFocused() -> o.trendStep(1)
                        o.isContinueFocused() || o.isPipFocused() -> {}
                        else -> o.step(1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (firstDown) { if (!o.navDown() && !o.blurPip()) o.step(1) }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down) {
                    if (firstDown) {
                        centerLongFired = false
                        orbitHandler.removeCallbacks(centerLongPress)
                        // Works even on remotes whose OK key sends no repeats
                        orbitHandler.postDelayed(centerLongPress, 650L)
                    }
                } else {
                    orbitHandler.removeCallbacks(centerLongPress)
                    if (!centerLongFired) {
                        when {
                            o.isTrendFocused() -> o.trendActivate()
                            o.isContinueFocused() -> o.continueActivate()
                            o.isPipFocused() -> o.pipActivate()
                            else -> o.openCurrent()
                        }
                    }
                    centerLongFired = false
                }
                true
            }
            KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
            KeyEvent.KEYCODE_BACK -> {
                // Back on the focused PiP card closes it; Back anywhere else still never leaves Home.
                if (firstDown && o.isPipFocused()) dismissPip()
                true
            }
            else -> false
        }
    }

    // ----- Orbit PiP card (the streaming app the viewer came home from) -----

    private fun streamingPackages(): Set<String> = BizflixContent.StreamingApps.packages

    /** The streaming app that was playing when Home was pressed (recorded by InputSwitchService). */
    private fun lastStreamingApp(): String? {
        val p = prefs()
        if (!p.getBoolean("left_playing", false)) return null
        val pkg = p.getString("left_pkg", null) ?: return null
        val ts = p.getLong("left_time", 0L)
        if (ts > 0L && System.currentTimeMillis() - ts > 4L * 3600_000L) return null
        if (pkg !in streamingPackages()) return null
        return pkg
    }

    private val scoresTick = object : Runnable {
        override fun run() {
            refreshScores()
            orbitHandler.postDelayed(this, 45_000L)
        }
    }

    /** Live scores for the Orbit hub rows: playing now, finished, and what is next. */
    private fun refreshScores() {
        if (orbit == null) return
        Thread {
            val groups = try {
                LiveScores.fetch(this) { partial -> pushScores(partial) }
            } catch (e: Throwable) {
                android.util.Log.w("TvHome", "scores fetch failed: ${e.javaClass.simpleName} ${e.message}")
                LiveScores.Groups(emptyList(), emptyList(), emptyList())
            }
            pushScores(groups)
        }.start()
    }

    /** Pushes whatever the feed has so far to the Orbit rows (called as each league lands). */
    private fun pushScores(groups: LiveScores.Groups) {
        if (groups.live.isEmpty() && groups.finished.isEmpty() && groups.upcoming.isEmpty()) return
        runOnUiThread {
            orbit?.setScores(
                groups.live.map { it.toOrbit(upcoming = false) },
                groups.finished.map { it.toOrbit(upcoming = false) },
                groups.upcoming.map { it.toOrbit(upcoming = true) }
            )
        }
    }

    /** Show the top-left card only while a video is really playing; otherwise the rectangle shows trending. */
    /** One feed line as the Orbit rows want it. */
    private fun LiveScores.Line.toOrbit(upcoming: Boolean) = OrbitScore(
        league = league,
        badge = badge,
        home = home,
        away = away,
        homeLogo = homeLogo,
        awayLogo = awayLogo,
        homeScore = homeScore,
        awayScore = awayScore,
        minute = minute,
        kickoff = kickoff,
        live = live,
        upcoming = upcoming
    )

    private fun refreshOrbitPip() {
        val o = orbit ?: return
        // The card only ever shows a video that is actually playing. Bizflix's player broadcasts its stream
        // (app.bizflix.tv.PLAY_INFO) every second while playing; StreamRelay keeps the latest one. When nothing
        // is playing, the same rectangle goes back to the trending title.
        val relay = StreamRelay.latest
        // The viewer closed this card with Back: leave it closed for this stream.
        if (relay != null && relay.url.isNotEmpty() && relay.url == pipDismissedUrl) {
            if (o.isPipShown()) o.hidePip()
            return
        }
        if (relay == null || relay.url.isEmpty() || (!o.isPipShown() && !pipGateFresh())) {
            relayShownUrl = null
            pipAppPkg = null
            StreamRelay.showOnHome = false
            o.hidePip()
            return
        }
        StreamRelay.showOnHome = true
        if (relayShownUrl == relay.url && o.isPipShown()) return
        relayShownUrl = relay.url
        pipAppPkg = BizflixContent.PKG
        val dur = relay.durationMs
        val pos = relay.positionMs.coerceAtLeast(0L)
        val timed = dur > 0L && !relay.isLive
        val pct = if (timed) (pos * 100f / dur).toInt().coerceIn(1, 99) else 0
        val time = if (timed) clockLabel(pos) + " · ${((dur - pos) / 60000L).coerceAtLeast(0L)} min left" else ""
        o.showPipVideo(
            OrbitPip("Bizflix", relay.title.ifEmpty { "Now playing" }, time, pct, null, null),
            relay.url,
            relay.headers(),
            pos,
            relay.mime,
            if (relay.isLive) 0L else dur
        )
    }

    /** OK on the PiP card: back to the streaming app (its player carries on from where the mini player got to). */
    /** Back on the focused PiP card: close it (release the mirrored player) instead of leaving it up. */
    private fun dismissPip() {
        pipDismissedUrl = StreamRelay.latest?.url
        StreamRelay.showOnHome = false
        relayShownUrl = null
        orbit?.hidePip()
        orbit?.showStatus("PiP closed")
    }

    private fun returnToPip() {
        val o = orbit ?: return
        val relay = StreamRelay.latest
        android.util.Log.i("TvHome", "returnToPip showOnHome=${StreamRelay.showOnHome} relay=${relay != null} live=${relay?.isLive} title=${relay?.title}")
        if (StreamRelay.showOnHome && relay != null) {
            val pos = o.pipPositionMs()
            if (pos > 0L) {
                try {
                    sendBroadcast(
                        Intent("app.bizflix.tv.SET_POSITION").setPackage(BizflixContent.PKG).putExtra("positionMs", pos)
                    )
                } catch (_: Exception) {
                }
            }
            StreamRelay.showOnHome = false
            relayShownUrl = null
            returningToBizflix = true
            o.hidePip()
            recordMedia(BizflixContent.PKG)
            // Bring back the screen that was playing, not Bizflix's home. Channels247Activity is singleTask,
            // so this resumes the existing (paused) instance and resumes the preview; moveTaskToFront would
            // instead show whatever sits on top of the task (usually MainActivity).
            val live = relay.isLive
            orbitHandler.postDelayed({
                if (live) BizflixContent.openChannels247(this) else TvSystem.resumeOrLaunch(this, BizflixContent.PKG)
            }, 180L)
            return
        }
        val pkg = pipAppPkg ?: lastStreamingApp() ?: return
        o.hidePip()
        recordMedia(pkg)
        TvSystem.resumeOrLaunch(this, pkg)
    }

    // ---------- Search and profile ----------

    private fun showSearch() {
        val input = EditText(this).apply {
            hint = "Search apps and trending titles"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dpPx(24), dpPx(16), dpPx(24), dpPx(16))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Search")
            .setView(input)
            .setPositiveButton("Search") { _, _ -> runSearch(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                dialog.dismiss()
                runSearch(input.text.toString())
                true
            } else {
                false
            }
        }
        dialog.show()
    }

    private fun runSearch(raw: String) {
        val query = raw.trim().lowercase()
        if (query.isEmpty()) return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        for (a in apps.filter { it.label.lowercase().contains(query) }) {
            labels.add("App: ${a.label}")
            actions.add { launch(a) }
        }
        for (m in trendingMovies.filter { it.title.lowercase().contains(query) }) {
            labels.add("Trending: ${m.title}")
            actions.add { openMovie(m.subjectId, m.title) }
        }
        // Search the streaming apps directly (opens the app and runs its own search for the query)
        val searchApps = listOf(
            AppCatalog.MBOX to "MovieBox", "com.streamflixreborn.streamflix" to "Streamflix",
            AppCatalog.YOUCINE to "YouCine", "io.gh.reisxd.tizentube.cobalt" to "TizenTube"
        )
        for ((pkg, name) in searchApps) {
            if (packageManager.getLeanbackLaunchIntentForPackage(pkg) == null && packageManager.getLaunchIntentForPackage(pkg) == null) continue
            labels.add("Search \"${raw.trim()}\" in $name")
            actions.add { Toast.makeText(this, "Searching $name…", Toast.LENGTH_SHORT).show(); Tapper.searchIn(this, pkg, raw.trim()) }
        }
        if (BizflixContent.installed(this)) {
            labels.add("Search in Bizflix")
            actions.add { BizflixContent.openSearch(this) }
        }
        AlertDialog.Builder(this)
            .setTitle("Results for \"${raw.trim()}\"")
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    /** Settings menu (the logo button), in the same floating-card style as the other menus. */
    private fun showProfileMenu() {
        val ui: (() -> Unit) -> Unit = { f -> runOnUiThread(f) }
        val self = { showProfileMenu() }
        val arcOn = TvSystem.arcAutoEnabled(this)
        val items = listOf(
            OverlayPanel.Item("✨", "Home style", homeStyleLabel()) { showHomeStyle(self) },
            OverlayPanel.Item("▣", "TV menu", "Picture, sound, AI DJ, sleep, recents") { showMenuPanel() },
            OverlayPanel.Item("⌕", "Search", "Apps and trending titles") { showSearch() },
            OverlayPanel.Item("▶", "Movies app", "Classic and fallback: which app Watch now opens") { pickTarget("movies", "Choose the app for Movies") },
            OverlayPanel.Item("📺", "Live app", "Classic and fallback: which app the Live button opens") { pickTarget("live", "Choose the app for Live") },
            OverlayPanel.Item("🎛", "Remote buttons", "Netflix, YouTube, Yellow, Blue") { showRemoteButtons(self) },
            OverlayPanel.Item("⟳", "Update launcher", "Build ${Updater.installedBuild(this)} · get the newest") { updateLauncher() },
            OverlayPanel.Item("🔊", "Home theatre (ARC)", if (arcOn) "Auto · OK to turn off" else "Off · OK to turn on") {
                val on = !arcOn; TvSystem.setArcAuto(this, on)
                ui { Toast.makeText(this, if (on) "Home theatre sound will switch on automatically" else "Automatic home theatre sound off", Toast.LENGTH_SHORT).show() }
                ui { self() }
            },
            OverlayPanel.Item("☾", "Screensaver delay", screensaverDelayLabel()) { showScreensaverDelay(self) },
            OverlayPanel.Item("◷", "Screensaver style", screensaverStyleLabel()) { showScreensaverStyle(self) },
            OverlayPanel.Item("↻", "Reconnect Wi-Fi", "If the connection drops") {
                TvSystem.reconnectWifi(this); ui { Toast.makeText(this, "Reconnecting Wi-Fi…", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("⤓", "Back up settings", "To Download/bizzfy-settings.json") {
                Backup.backup(this) { ok -> ui { Toast.makeText(this, if (ok) "Settings backed up" else "Backup failed", Toast.LENGTH_LONG).show() } }
            },
            OverlayPanel.Item("⤒", "Restore settings", "From the backup file") {
                Backup.restore(this) { ok -> ui {
                    if (ok) { Toast.makeText(this, "Settings restored", Toast.LENGTH_SHORT).show(); loadApps(false); refreshMatches(); refreshPins() }
                    else Toast.makeText(this, "No backup found", Toast.LENGTH_LONG).show()
                } }
            },
            OverlayPanel.Item("✕", "Clear Continue Watching", "Remove the resume cards") {
                prefs().edit().remove("last_media_pkg").remove("last_media_time").remove("last_music_pkg").remove("last_music_time")
                    .putLong("resume_cleared_at", System.currentTimeMillis()).apply()
                refreshResumeBox(); ui { Toast.makeText(this, "Continue Watching cleared", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("☆", "Clear Favorites", "Empty the Favorite Apps row") {
                prefs().edit().remove("favs").apply(); rebuildAppsRow(); ui { Toast.makeText(this, "Favorites cleared", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("👤", "Accounts & sign-in", "The TV's accounts") {
                try { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) } catch (_: Exception) { ui { Toast.makeText(this, "Can't open Accounts on this TV", Toast.LENGTH_SHORT).show() } }
            },
            OverlayPanel.Item("⚙", "TV settings", "The TV's own settings") { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }
        )
        panel.show("profile", "Bizzfy TV", items)
    }

    /** Which app each spare remote button opens (RemoteButtons). */
    private fun showRemoteButtons(back: () -> Unit) {
        val self = { showRemoteButtons(back) }
        val items = RemoteButtons.slots.map { slot ->
            val pkg = RemoteButtons.appFor(this, slot)
            val action = RemoteButtons.actionLabel(pkg)
            val current = action ?: pkg?.let { p -> apps.firstOrNull { it.component.packageName == p }?.label ?: p } ?: "Nothing"
            OverlayPanel.Item(slot.label.take(2).uppercase(), slot.label, if (action != null) current else "Opens: $current") { pickButtonApp(slot, self) }
        }
        panel.show("buttons", "Remote buttons", items, back = back)
    }

    /** Self-update from the newest CI build; asks for the GitHub token the first time. */
    private fun updateLauncher() {
        if (Updater.hasToken(this)) {
            Updater.update(this) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            return
        }
        val field = android.widget.EditText(this).apply { hint = "GitHub token (read access to tvhome)"; setSingleLine() }
        AlertDialog.Builder(this)
            .setTitle("GitHub token for updates")
            .setMessage("The builds are in a private GitHub repo, so updates need a token that can read it. It is kept on this TV only.")
            .setView(field)
            .setPositiveButton("Save and update") { _, _ ->
                Updater.setToken(this, field.text.toString())
                if (Updater.hasToken(this)) updateLauncher()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickButtonApp(slot: RemoteButtons.Slot, back: () -> Unit) {
        val list = apps
        if (list.isEmpty()) {
            Toast.makeText(this, "Apps are still loading, try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        val actions = RemoteButtons.actions
        val names = (listOf("Nothing") + actions.map { "♪ ${it.second}" } + list.map { it.label }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${slot.label} does")
            .setItems(names) { _, which ->
                val (value, label) = when {
                    which == 0 -> null to "nothing"
                    which <= actions.size -> actions[which - 1]
                    else -> list[which - 1 - actions.size].let { it.component.packageName to it.label.toString() }
                }
                RemoteButtons.set(this, slot, value)
                Toast.makeText(this, "${slot.label}: $label", Toast.LENGTH_SHORT).show()
                back()
            }
            .show()
    }

    private fun screensaverDelayLabel(): String = when (prefs().getLong("ss_delay_ms", 600000L)) {
        0L -> "Off"; 120000L -> "After 2 min"; 300000L -> "After 5 min"; 600000L -> "After 10 min"; 1800000L -> "After 30 min"; else -> "Custom"
    }

    private fun screensaverStyleLabel(): String = when (prefs().getString("ss_style", "analog")) {
        "digital" -> "Digital clock"; "nowplaying" -> "Now playing"; "dj" -> "DJ decks"; "orbit" -> "Orbit"; else -> "Analog clock"
    }

    /** Which screensaver face shows: a big analog clock, a big digital clock, the original now-playing card, or the
     *  AI DJ's two decks. */
    private fun showScreensaverStyle(back: () -> Unit) {
        val opts = listOf(
            "◷" to ("analog" to "Analog clock"), "◴" to ("digital" to "Digital clock"), "♪" to ("nowplaying" to "Now playing"),
            "🎧" to ("dj" to "DJ decks"), "◉" to ("orbit" to "Orbit")
        )
        val items = opts.map { (icon, pair) ->
            val (value, label) = pair
            OverlayPanel.Item(icon, label) {
                prefs().edit().putString("ss_style", value).apply()
                runOnUiThread { Toast.makeText(this, "Screensaver: $label", Toast.LENGTH_SHORT).show() }
            }
        }
        panel.show("ssstyle", "Screensaver style", items, back = back)
    }

    /** How long the TV waits idle before the now-playing screensaver appears. */
    private fun showScreensaverDelay(back: () -> Unit) {
        val labels = listOf("2 minutes", "5 minutes", "10 minutes", "30 minutes", "Never")
        val values = listOf(120000L, 300000L, 600000L, 1800000L, 0L)
        val items = labels.mapIndexed { i, label ->
            OverlayPanel.Item(if (values[i] == 0L) "✕" else "☾", label) {
                prefs().edit().putLong("ss_delay_ms", values[i]).apply()
                runOnUiThread { Toast.makeText(this, if (values[i] == 0L) "Screensaver off" else "Screensaver after ${label.lowercase()}", Toast.LENGTH_SHORT).show() }
            }
        }
        panel.show("ssdelay", "Screensaver after", items, back = back)
    }

    // ---------- Hero backdrop slideshow ----------

    // The launcher gives the Watch button focus when it opens, so only pause once you have pressed a remote key
    private var userInteracted = false

    // ---------- Source and Menu buttons -> our floating panels ----------
    // The Source key arrives as key code 2001. The firmware's own overlays (HotkeyService in com.hikeen.tvsettings)
    // are full-height native panels, so the launcher shows its own cards and only uses the firmware for the actions.
    private val keySourceButton = 2001
    private lateinit var panel: OverlayPanel

    private fun showSourceList() = TvMenus.showTvHotkey(this, keySourceButton)

    private fun showSourcePanel() {
        val items = tvInputs.map { input ->
            OverlayPanel.Item(input.icon, input.label, input.detail) { openInput(input) }
        }
        panel.show("source", "Source", items)
        TvSystem.currentSource(this) { id ->
            runOnUiThread {
                if (!panel.isShowingKind("source")) return@runOnUiThread
                val i = tvInputs.indexOfFirst { it.sourceId == id }
                if (i >= 0) {
                    panel.setDetail(i, "● Now playing")
                    panel.select(i)
                }
            }
        }
    }

    private fun showMenuPanel() = TvMenus.showMenu(this, panel, null) { f -> runOnUiThread(f) }

    // ---------- Watch + Listen ----------
    // Pick a music app and a video app each time; only that video app is muted, and only until Stop (or a reboot).

    /** Apps worth offering: favorites, the media apps this launcher knows, then the rest (the card shows 7). */
    private fun watchListenCandidates(preferred: String?, exclude: String?): List<AppItem> {
        val order = LinkedHashSet<String>()
        if (preferred != null) order.add(preferred)
        order.addAll(favList().mapNotNull { k -> apps.firstOrNull { it.key == k }?.component?.packageName })
        order.addAll(mediaPackages())
        apps.forEach { order.add(it.component.packageName) }
        return order.filter { it != exclude }.mapNotNull { p -> apps.firstOrNull { it.component.packageName == p } }.take(7)
    }

    private fun showWatchListen() {
        if (WatchListen.isActive(this)) {
            val music = WatchListen.musicPkg(this)
            val video = WatchListen.videoPkg(this)
            panel.show("wl", "Watch + Listen", listOf(
                OverlayPanel.Item("▶", "Watch ${WatchListen.appLabel(this, video)}", "Video muted, your music keeps playing") { WatchListen.watchNow(this) },
                OverlayPanel.Item("♪", "Open ${WatchListen.appLabel(this, music)}", "Change the music") { music?.let { TvSystem.launchApp(this, it) } },
                OverlayPanel.Item("■", "Stop Watch + Listen", "${WatchListen.appLabel(this, video)} gets its sound back") {
                    WatchListen.stop(this)
                    Toast.makeText(this, "Watch + Listen stopped", Toast.LENGTH_SHORT).show()
                }
            ))
            return
        }
        if (apps.isEmpty()) {
            Toast.makeText(this, "Apps are still loading, try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        val musicChoices = watchListenCandidates("com.spotify.tv.android", null)
        panel.show("wl", "1/2  Music from", musicChoices.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label) { pickWatchApp(app.component.packageName) }
        })
    }

    private fun pickWatchApp(music: String) {
        val videoChoices = watchListenCandidates(targetPkg("live"), music)
        panel.show("wl", "2/2  Watch (muted)", videoChoices.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label, "Muted until you stop Watch + Listen") {
                WatchListen.start(this, music, app.component.packageName)
            }
        }, back = { showWatchListen() })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = dispatchKeyInner(event)
        val a = if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"
        android.util.Log.i("TvKeys", "$a ${KeyEvent.keyCodeToString(event.keyCode)} rep=${event.repeatCount} handled=$handled ${orbitDebugState()}")
        return handled
    }

    /** Key-state line for the TvKeys trace: which Orbit surface owns focus, plus any open panel. */
    private fun orbitDebugState(): String {
        val o = orbit
        if (o == null) {
            val panels = listOf("source", "menu").filter { panel.isShowingKind(it) }
            return "classic panels=$panels"
        }
        val mode = when {
            o.isSettingsOpen() -> "settings"
            o.isAppsOpen() -> "apps"
            else -> "home"
        }
        val flags = buildString {
            append("idx=${o.currentIndex()}")
            if (o.isPipFocused()) append(" pip")
            if (o.isContinueFocused()) append(" continue")
            if (o.isTrendFocused()) append(" trending")
            if (o.isGearSelected()) append(" gear")
        }
        val panels = listOf("source", "menu", "orbitmenu").filter { panel.isShowingKind(it) }
        return "orbit mode=$mode $flags panels=$panels"
    }

    private fun dispatchKeyInner(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) userInteracted = true
        val code = event.keyCode
        val firstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0

        // Source / Menu open their card, or close it when pressed again
        if (code == keySourceButton || code == KeyEvent.KEYCODE_TV_INPUT) {
            if (firstDown) { if (panel.isShowingKind("source")) panel.hide() else showSourcePanel() }
            return true
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (firstDown) {
                if (orbit != null) {
                    val o = orbit!!
                    when {
                        panel.isShowingKind("orbitmenu") -> panel.hide()
                        o.isSettingsOpen() -> o.closeSettings()
                        o.isAppsOpen() -> { o.closeApps() }
                        else -> o.openSettings()
                    }
                } else if (panel.isShowingKind("menu")) {
                    panel.hide()
                } else {
                    showMenuPanel()
                }
            }
            return true
        }
        if (panel.handleKey(event)) return true
        if (orbit != null && handleOrbitKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun heroPaused(): Boolean =
        userInteracted && (watchButton.hasFocus() || watchCard.box.hasFocus() || listenCard.box.hasFocus() || topPicksRow.hasFocus())

    private fun initHeroCycler() {
        heroRunnable = object : Runnable {
            override fun run() {
                if (heroItems.isNotEmpty() && !heroPaused()) {
                    // Only auto-rotate through the first few items so we don't continuously decode large banners
                    // (that churns the bitmap cache and can stutter Spotify on this 1 GB TV). Focusing a tile still
                    // previews any item on demand.
                    currentHeroIndex = (currentHeroIndex + 1) % minOf(heroItems.size, HERO_ROTATE_MAX)
                    updateHeroBanner(heroItems[currentHeroIndex])
                }
                heroHandler.postDelayed(this, heroIntervalMs)
            }
        }
    }

    /** Rebuild the hero rotation: the resume item (Bizflix in Aurora/Orbit, MovieBox in Classic), then trending. */
    private fun rebuildHeroItems() {
        val bizflixResume = if (usesBizflixHome()) bizflixContinueCache.firstOrNull() else null
        val resume = if (bizflixResume != null) {
            HeroItem(
                bizflixResume.name, "Resume ${bizflixResume.episodeLabel} on Bizflix", "CONTINUE WATCHING",
                bizflixResume.backdropUrl ?: "", resume = true, percent = 0, bizflix = bizflixResume
            )
        } else MovieBoxHistory.list(this).firstOrNull()?.let {
            HeroItem(it.title, "Resume where you left off on MovieBox", "CONTINUE WATCHING",
                it.coverUrl ?: "", resume = true, subjectId = it.subjectId, percent = it.percent)
        }
        heroItems = listOfNotNull(resume) + trendingMovies.map {
            HeroItem(it.title, it.overview, "TRENDING ${it.mediaType.uppercase()}", it.backdropUrl, subjectId = it.subjectId)
        }
        if (currentHeroIndex >= heroItems.size) currentHeroIndex = 0
    }

    private fun updateHeroBanner(item: HeroItem) {
        heroTitle.text = item.title
        heroDesc.text = item.desc
        heroKicker.text = item.kicker
        if (item.backdropUrl.isNotEmpty()) heroBackdropImage.loadUrl(item.backdropUrl, 960, true)
        if (item.resume) {
            watchButton.text = "▶  Resume"
            // Bizflix keeps the episode, not a percentage: only show the bar when there is one
            if (item.percent in 1..99) {
                heroProgress.visibility = View.VISIBLE
                (heroProgressFill.layoutParams as LinearLayout.LayoutParams).weight = item.percent.coerceIn(1, 100).toFloat()
                (heroProgressRest.layoutParams as LinearLayout.LayoutParams).weight = (100 - item.percent).coerceIn(0, 99).toFloat()
                heroProgress.requestLayout()
            } else {
                heroProgress.visibility = View.GONE
            }
        } else {
            watchButton.text = "Watch now"
            heroProgress.visibility = View.GONE
        }
    }

    private fun currentHeroResumeId(): String? = heroItems.getOrNull(currentHeroIndex)?.takeIf { it.resume }?.subjectId

    /** The Bizflix title the hero is resuming, when Aurora/Orbit shows a Bizflix item. */
    private fun currentHeroBizflixResume(): BizflixContent.Title? =
        heroItems.getOrNull(currentHeroIndex)?.takeIf { it.resume }?.bizflix

    /** Called when the static Resume tile gets focus: show the resume movie in the hero (backdrop + Resume + bar). */
    private fun previewResumeHero() {
        val old = previewRunnable
        if (old != null) previewHandler.removeCallbacks(old)
        val r = Runnable {
            val idx = heroItems.indexOfFirst { it.resume }
            if (idx >= 0) { currentHeroIndex = idx; updateHeroBanner(heroItems[idx]) }
        }
        previewRunnable = r
        previewHandler.postDelayed(r, 250)
    }

    /** Called when a trending card gets focus: show it as the backdrop (after a short pause so fast scrolling stays smooth). */
    private fun previewHero(index: Int) {
        val old = previewRunnable
        if (old != null) previewHandler.removeCallbacks(old)
        val r = Runnable {
            // index is into trendingMovies; map to the matching hero item (resume item, if present, is first)
            val heroIdx = heroItems.indexOfFirst { !it.resume && it.title == trendingMovies.getOrNull(index)?.title }
            if (heroIdx >= 0) {
                currentHeroIndex = heroIdx
                updateHeroBanner(heroItems[heroIdx])
            }
        }
        previewRunnable = r
        previewHandler.postDelayed(r, 250)
    }

    // ---------- Apps and inputs ----------

    private fun queryApps(): List<AppItem> {
        val pm = packageManager
        val seen = HashSet<String>()
        val out = ArrayList<AppItem>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val query = Intent(Intent.ACTION_MAIN).addCategory(category)
            for (ri in pm.queryIntentActivities(query, 0)) {
                val info = ri.activityInfo ?: continue
                if (info.packageName == packageName) continue
                if (!seen.add(info.packageName)) continue
                out.add(
                    AppItem(
                        ri.loadLabel(pm).toString(),
                        ComponentName(info.packageName, info.name),
                        ri.loadIcon(pm)
                    )
                )
            }
        }
        return out
    }

    private fun loadApps(focus: Boolean) {
        Thread {
            val found = queryApps()
            val sorted = found.sortedBy { it.label.lowercase() }
            runOnUiThread {
                apps = sorted
                if (orbit != null) updateOrbitAppMeta() else rebuildAppsRow()
                refreshResumeBox()
                if (focus && orbit == null) {
                    scroll.postDelayed({ watchButton.requestFocus() }, 150)
                }
            }
        }.start()
    }

    // System tools and helpers kept out of "Your apps"; they stay reachable from its "More apps" tile
    private val hiddenFromRow = setOf(
        "com.hikeen.cleanmaster",          // A Key Clean-up
        "com.hisilicon.dlna.dmp",          // dmpdemo
        "com.hisilicon.miracast",
        "com.hikeen.settingbase",
        "com.hisilicon.tvui",              // TV player (the inputs row switches sources)
        "com.android.tv.settings",         // the gear at the top
        "com.android.traceur",             // System Tracing
        "com.cybercat.adbappcontrol.tv",
        "de.szalkowski.activitylauncher.oss",
        "com.instantbits.cast.receiver"
    )

    private fun rebuildAppsRow() {
        if (orbit != null) return   // Orbit has no rows; its Apps item reads the same list
        val shown = apps.filterNot { it.component.packageName in hiddenFromRow }
        appsAdapter.tiles = shown.map { app ->
            Tile(app.label, app.icon, null, null, { launch(app) }, { toggleFavorite(app) })
        } + Tile("More apps", null, null, "⋯", { showMoreApps() })
        appsAdapter.notifyDataSetChanged()

        val favApps = favList().mapNotNull { k -> apps.firstOrNull { it.key == k } }
        favoritesAdapter.tiles = if (favApps.isEmpty()) {
            listOf(Tile("Hold OK on an app below", null, null, "+", { scroll.smoothScrollTo(0, appsRow.top) }))
        } else {
            favApps.map { app ->
                Tile(app.label, app.icon, null, null, { launch(app) }, { toggleFavorite(app) })
            }
        }
        favoritesAdapter.notifyDataSetChanged()

        // This TV reports no inputs to TvInputManager, and only its own system user may switch inputs.
        // A tile switches through TvSystem; if that isn't allowed yet, it opens the firmware's source list instead.
        inputsAdapter.tiles = tvInputs.map { input ->
            Tile(input.label, null, null, input.entry, { openInput(input) })
        }
        inputsAdapter.notifyDataSetChanged()
    }

    // entry = text in the firmware's source list, sourceId = the TV's source number, label = name under the tile,
    // icon/detail = how the Source card shows it
    private class TvInput(val entry: String, val sourceId: Int, val label: String, val icon: String, val detail: String?)

    private val tvInputs = listOf(
        TvInput("HDMI1", 9, "HDMI 1", "H1", null),
        TvInput("HDMI2", 10, "HDMI 2", "H2", null),
        TvInput("AV", 3, "AV", "AV", null),
        TvInput("DVB-T", 18, "Antenna TV", "T", "DVB-T"),
        TvInput("DVB-C", 1, "Cable TV", "C", "DVB-C"),
        TvInput("ATV", 0, "Analog TV", "A", "ATV")
    )

    private fun openInput(input: TvInput) {
        TvSystem.switchInput(this, input.sourceId) { ok ->
            if (!ok) runOnUiThread {
                if (InputSwitchService.isRunning()) {
                    InputSwitchService.request(input.entry)
                } else {
                    Toast.makeText(this, "Pick ${input.label} in the list", Toast.LENGTH_SHORT).show()
                }
                showSourceList()
            }
        }
    }

    private fun launch(item: AppItem) {
        prefs().edit().putString("last", item.key).apply()
        recordMedia(item.component.packageName)
        // Resume the app where it was if it's still running (no splash); open fresh otherwise
        TvSystem.resumeOrLaunch(this, item.component.packageName)
    }

    // Favorites keep the order you added them in
    private fun favList(): List<String> =
        (prefs().getString("favs", "") ?: "").split("|").filter { it.isNotEmpty() }

    private fun toggleFavorite(item: AppItem) {
        val list = ArrayList<String>(favList())
        val added = if (list.remove(item.key)) false else list.add(item.key)
        prefs().edit().putString("favs", list.joinToString("|")).apply()
        Toast.makeText(
            this,
            if (added) "${item.label} added to Favorites" else "${item.label} removed from Favorites",
            Toast.LENGTH_SHORT
        ).show()
        if (orbit != null) updateOrbitAppMeta() else rebuildAppsRow()
    }

    // ---------- Upcoming Matches (PlayFy) and Live channels (YouCine), read from the apps' screens ----------

    private val catalogListener: (String) -> Unit = { pkg ->
        when (pkg) {
            AppCatalog.PLAYFY -> refreshMatches()
            AppCatalog.MBOX -> refreshContinueMovie()
        }
    }

    // The static "Resume" tile pinned at the left of the Trending row (last movie watched on MovieBox)
    private var continueTileTitle: TextView? = null
    private var continueTileProgress: View? = null
    private var continueTilePoster: ImageView? = null
    private var continueTileCard: View? = null
    private var continueMovieId: String? = null

    /** The static Resume tile: a 252x142 card with RESUME kicker, the movie title and a progress bar. */
    private fun makeContinueTile(): View {
        val accent = "#F59E0B"
        val kicker = TextView(this).apply {
            text = "▶  RESUME"
            setTextColor(Color.parseColor(accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
        }
        val title = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        continueTileTitle = title
        val track = View(this).apply { setBackgroundColor(Color.parseColor("#59000000")) }
        val bar = View(this).apply { setBackgroundColor(Color.parseColor(accent)) }
        continueTileProgress = bar
        val progressRow = FrameLayout(this).apply {
            addView(track, FrameLayout.LayoutParams(dpPx(236), dpPx(4)))
            addView(bar, FrameLayout.LayoutParams(dpPx(60), dpPx(4)))
        }
        // Poster image fills the card; a dark gradient keeps the text readable over it
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        continueTilePoster = poster
        val scrim = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#66000000"), Color.parseColor("#00000000"), Color.parseColor("#E6000000")))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(14), dpPx(12), dpPx(14), dpPx(12))
            addView(kicker)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(title)
            addView(progressRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpPx(10) })
        }
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpPx(17).toFloat()
                setColor(Color.parseColor("#202433"))
                setStroke(dpPx(2), Color.parseColor("#55F59E0B"))
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dpPx(17).toFloat()) }
            }
            addView(poster, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(textCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val label = TextView(this).apply {
            text = "Continue on MovieBox"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = true
            isClickable = true
            visibility = View.GONE
            // Draw above the trending row so its tiles scroll behind this fixed tile, not over it
            elevation = dpPx(24).toFloat()
            addView(card, LinearLayout.LayoutParams(dpPx(252), dpPx(142)))
            addView(label, LinearLayout.LayoutParams(dpPx(252), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpPx(8) })
            setOnClickListener {
                val id = continueMovieId ?: return@setOnClickListener
                recordMedia(AppCatalog.MBOX)
                // Open the exact movie via MovieBox's deep link
                TvSystem.startActivityView(this@MainActivity, MovieBoxHistory.deepLink(id))
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.08f else 1f).scaleY(if (hasFocus) 1.08f else 1f).setDuration(120).start()
                v.translationZ = if (hasFocus) 16f else 0f
                (card.background as GradientDrawable).setStroke(dpPx(if (hasFocus) 3 else 2), Color.parseColor(if (hasFocus) "#F59E0B" else "#55F59E0B"))
                if (hasFocus) previewResumeHero()   // show the resume movie in the hero while this tile is highlighted
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(252), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dpPx(28) }
        }
        continueTileCard = wrap
        return wrap
    }

    private fun refreshContinueMovie() {
        if (orbit != null) {
            // Same MovieBox history the Aurora/Classic resume tile uses, then the Continue row redraws
            MovieBoxHistory.refresh(this) { runOnUiThread { refreshOrbitContinue() } }
            return
        }
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            // Bizflix's own Continue Watching (root read) feeds the hero's Resume item
            Thread {
                val list = runCatching { BizflixContent.continueWatching(this) }.getOrDefault(emptyList())
                runOnUiThread {
                    bizflixContinueCache = list
                    rebuildHeroItems()
                    heroItems.firstOrNull { it.resume }?.let { updateHeroBanner(it) }
                    refreshResumeSpotlightAsync(null)
                }
            }.start()
        }
        val card = continueTileCard ?: return
        MovieBoxHistory.refresh(this) {
            runOnUiThread {
                val top = MovieBoxHistory.list(this).firstOrNull()
                if (top == null) { card.visibility = View.GONE; return@runOnUiThread }
                continueMovieId = top.subjectId
                card.visibility = View.VISIBLE
                continueTileTitle?.text = top.title
                continueTilePoster?.let { iv -> top.coverUrl?.let { iv.loadUrl(it, 300) } }
                (continueTileProgress?.layoutParams as? FrameLayout.LayoutParams)?.let {
                    it.width = dpPx((236 * top.percent / 100).coerceIn(3, 236)); continueTileProgress?.layoutParams = it
                }
                rebuildHeroItems()   // include the resume movie in the hero rotation
            }
        }
    }

    /** The label beside Watch now: Bizflix's live sports in Aurora/Orbit, otherwise PlayFy's match count. */
    private fun refreshMatches() {
        if (orbit != null) return   // matches live in the Menu card in Orbit
        if (!::matchesPill.isInitialized) return
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            matchesPill.text = android.text.SpannableString("●  Live sports").apply {
                setSpan(android.text.style.ForegroundColorSpan(Color.parseColor("#EF4444")),
                    0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            matchesPill.visibility = View.VISIBLE
            matchesPill.setOnClickListener { BizflixContent.openSports(this) }
            return
        }
        val matches = AppCatalog.entries(this, AppCatalog.PLAYFY)
        val installed = packageManager.getLaunchIntentForPackage(AppCatalog.PLAYFY) != null ||
            packageManager.getLeanbackLaunchIntentForPackage(AppCatalog.PLAYFY) != null
        if (!installed || matches.isEmpty()) {
            matchesPill.visibility = View.GONE
            return
        }
        val live = matches.count { it.detail?.startsWith("LIVE") == true }
        val text = if (live > 0) "●  $live live match${if (live == 1) "" else "es"}"
            else "●  ${matches.size} upcoming match${if (matches.size == 1) "" else "es"}"
        matchesPill.text = android.text.SpannableString(text).apply {
            setSpan(android.text.style.ForegroundColorSpan(Color.parseColor(if (live > 0) "#EF4444" else "#7DD3FC")),
                0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        matchesPill.visibility = View.VISIBLE
    }

    /** Pinned channels/matches row (hidden until you pin something). OK opens; ◀/▶ unpins. */
    private fun refreshPins() {
        if (orbit != null) return   // the Pinned list is in the Menu card in Orbit
        if (!::pinnedRow.isInitialized) return
        val pins = Pins.list(this)
        pinnedLabel.visibility = if (pins.isEmpty()) View.GONE else View.VISIBLE
        pinnedRow.visibility = if (pins.isEmpty()) View.GONE else View.VISIBLE
        pinnedAdapter.tiles = pins.map { pin ->
            val teams = pin.title.split(Regex("""\s(?:vs\.?|v|x)\s""", RegexOption.IGNORE_CASE), limit = 2)
            val glyph = if (teams.size == 2) "${teams[0].trim()}\nvs\n${teams[1].trim()}" else pin.title
            Tile(pin.title, null, null, glyph, onClick = {
                recordMedia(pin.pkg)
                Tapper.play(this, pin.pkg, pin.title)
            }, onLongClick = {
                Pins.toggle(this, pin.pkg, pin.title); refreshPins()
                Toast.makeText(this, "Unpinned", Toast.LENGTH_SHORT).show()
            })
        }
        pinnedAdapter.notifyDataSetChanged()
    }

    /** Bizflix's live sports, then PlayFy's matches in a card: OK opens one; ◀/▶ pins it; Refresh re-reads PlayFy. */
    private fun showMatches() {
        val items = ArrayList<OverlayPanel.Item>()
        if (BizflixContent.installed(this)) {
            items.add(OverlayPanel.Item("●", "Live sports in Bizflix", "Today's matches, tuned in Bizflix") { BizflixContent.openSports(this) })
            items.add(OverlayPanel.Item("▤", "All live channels", "Bizflix's live TV") { BizflixContent.openLiveChannels(this) })
        }
        AppCatalog.entries(this, AppCatalog.PLAYFY).mapTo(items) { m ->
            val live = m.detail?.startsWith("LIVE") == true
            OverlayPanel.Item(if (live) "●" else "◷", m.title,
                (m.detail ?: "") + (if (Pins.isPinned(this, AppCatalog.PLAYFY, m.title)) " · pinned" else " · ◀ pin" ) + (if (!live) " · ▶ remind" else ""),
                onAdjust = { delta ->
                    if (delta < 0) {
                        val now = Pins.toggle(this, AppCatalog.PLAYFY, m.title); refreshPins()
                        Toast.makeText(this, if (now) "Pinned to home" else "Unpinned", Toast.LENGTH_SHORT).show()
                        if (now) "Pinned · ◀ unpin" else "◀ pin · ▶ remind"
                    } else {
                        val at = Reminders.set(this, AppCatalog.PLAYFY, m.title, "${m.title} ${m.detail ?: ""}")
                        if (at != null) {
                            val t = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(at))
                            Toast.makeText(this, "Reminder set for $t", Toast.LENGTH_SHORT).show()
                            "⏰ Reminder set · $t"
                        } else {
                            Toast.makeText(this, "No kick-off time to remind from", Toast.LENGTH_SHORT).show()
                            "No time found"
                        }
                    }
                },
                onClick = {
                    recordMedia(AppCatalog.PLAYFY)
                    Tapper.play(this, AppCatalog.PLAYFY, m.title)
                })
        }
        items.add(OverlayPanel.Item("↻", "Refresh from PlayFy", "Opens PlayFy for a few seconds") {
            Tapper.refresh(this, AppCatalog.PLAYFY)
        })
        panel.show("matches", "Matches", items, compact = true)
    }

    /**
     * "More apps": every installed launchable app (including recently installed and hidden system helpers).
     * OK opens the app. Left/Right adds or removes it from Favorites (remote-friendly alternative to long-press).
     */
    private fun showMoreApps() {
        val sorted = apps.sortedBy { it.label.lowercase() }
        if (sorted.isEmpty()) {
            Toast.makeText(this, "No apps found yet", Toast.LENGTH_SHORT).show()
            return
        }
        fun detail(fav: Boolean) = if (fav) "★ In Favorites  •  OK open  •  ◀/▶ remove" else "OK open  •  ◀/▶ add to Favorites"
        panel.show("moreapps", "More apps", sorted.map { app ->
            val favNow = { app.key in favList().toSet() }
            OverlayPanel.Item(
                app.label.take(2).uppercase(),
                (if (favNow()) "★ " else "") + app.label,
                detail(favNow()),
                onAdjust = { _ ->
                    val list = ArrayList<String>(favList())
                    val added = if (list.remove(app.key)) false else list.add(app.key)
                    prefs().edit().putString("favs", list.joinToString("|")).apply()
                    Toast.makeText(this, if (added) "${app.label} added to Favorites" else "${app.label} removed from Favorites", Toast.LENGTH_SHORT).show()
                    rebuildAppsRow()
                    detail(added)
                },
                onClick = { launch(app) }
            )
        }, compact = true)
    }

    /** Live: Bizflix's 24/7 screen in Aurora/Orbit; otherwise YouCine's channels in a card. */
    private fun showLiveChannels() {
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            BizflixContent.openChannels247(this)
            return
        }
        val pkg = targetPkg("live")
        if (pkg != AppCatalog.YOUCINE) {
            openTarget("live", "Live")
            return
        }
        val channels = AppCatalog.entries(this, pkg)
        val items = channels.mapIndexed { i, c ->
            OverlayPanel.Item("${c.num ?: (i + 1)}", c.title,
                c.detail ?: (if (Pins.isPinned(this, pkg, c.title)) "pinned" else "◀▶ pin"),
                onAdjust = { _ ->
                    val now = Pins.toggle(this, pkg, c.title); refreshPins()
                    Toast.makeText(this, if (now) "Pinned to home" else "Unpinned", Toast.LENGTH_SHORT).show()
                    if (now) "Pinned · ◀▶ unpin" else "◀▶ pin"
                },
                onClick = {
                    recordMedia(pkg)
                    Tapper.play(this, pkg, c.title)
                })
        }.toMutableList()
        if (items.isEmpty()) {
            items.add(OverlayPanel.Item("i", "No channels yet", "Open YouCine's live channels once; they appear here"))
        }
        items.add(OverlayPanel.Item("▶", "Open YouCine", "The full app") { openTarget("live", "Live") })
        panel.show("live", "Live channels", items, compact = true)
    }

    // ---------- Configurable shortcuts (Movies / Live) ----------

    private fun targetPkg(slot: String): String =
        prefs().getString("target_$slot", null) ?: defaultTargets[slot] ?: ""

    private fun openTarget(slot: String, name: String) {
        // Aurora and Orbit use Bizflix for both shortcuts
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            when (slot) {
                "movies" -> BizflixContent.openApp(this)
                "live" -> BizflixContent.openChannels247(this)
            }
            return
        }
        val pkg = targetPkg(slot)
        val installed = pkg.isNotEmpty() && (packageManager.getLeanbackLaunchIntentForPackage(pkg) != null ||
            packageManager.getLaunchIntentForPackage(pkg) != null)
        if (!installed) {
            Toast.makeText(this, "$name app not found. Please choose one.", Toast.LENGTH_SHORT).show()
            pickTarget(slot, "Choose the app for $name")
            return
        }
        recordMedia(pkg)
        // Resume where it was if still running (no splash); open fresh otherwise
        TvSystem.resumeOrLaunch(this, pkg)
    }

    /** The title currently shown in the hero banner, when it's a trending title (not the resume item). */
    private fun currentHeroTitle(): String? = heroItems.getOrNull(currentHeroIndex)?.takeIf { !it.resume }?.title

    /** The MovieBox subjectId of the current trending hero item, when it came from MovieBox's own feed. */
    private fun currentHeroSubjectId(): String? = heroItems.getOrNull(currentHeroIndex)?.takeIf { !it.resume }?.subjectId

    /**
     * Open a trending movie.
     * - Aurora/Orbit: the exact title's page in Bizflix (Bizflix keeps the catalogue; Brody's TV is the fallback when
     *   Bizflix is not installed).
     * - Classic/MovieBox: exact MovieBox deep-link when subjectId is known, else resolve by title.
     */
    private fun openMovie(subjectId: String?, title: String) {
        val item = trendingMovies.firstOrNull { it.subjectId == subjectId && subjectId != null } ?: trendingMovies.firstOrNull { it.title == title }
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            val id = item?.tmdbId ?: subjectId?.toIntOrNull() ?: item?.subjectId?.toIntOrNull()
            if (id != null) {
                prefs().edit().putLong("last_movie_time", System.currentTimeMillis()).apply()
                recordMedia(BizflixContent.PKG)
                BizflixContent.openDetails(
                    this, id, title, item?.mediaType == "tv",
                    year = 0,
                    posterPath = tmdbPath(item?.tileUrl),
                    backdropPath = tmdbPath(item?.backdropUrl),
                    overview = item?.overview
                )
                return
            }
            Toast.makeText(this, "Searching Bizflix for $title", Toast.LENGTH_SHORT).show()
            BizflixContent.openSearch(this)
            return
        }
        val moviesPkg = targetPkg("movies")
        if (moviesPkg == BrodyContent.PKG) {
            openBrodyTitle(subjectId, title)
            return
        }
        if (moviesPkg != AppCatalog.MBOX) { openTarget("movies", "Movies"); return }
        if (!subjectId.isNullOrEmpty()) {
            recordMedia(AppCatalog.MBOX)
            TvSystem.startActivityView(this, MovieBoxApi.deepLink(subjectId))
            return
        }
        openMovieByTitle(title)
    }

    /** "https://image.tmdb.org/t/p/w780/abc.jpg" -> "/abc.jpg" (Bizflix's intent extras take TMDB paths). */
    private fun tmdbPath(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        val i = url.indexOf("/t/p/")
        if (i < 0) return null
        val rest = url.substring(i + 5)
        val slash = rest.indexOf('/')
        return if (slash >= 0) rest.substring(slash) else null
    }

    private fun openBrodyTitle(tmdbId: String?, title: String, mediaType: String? = null) {
        prefs().edit().putLong("last_movie_time", System.currentTimeMillis()).apply()
        val type = when {
            !mediaType.isNullOrEmpty() -> mediaType
            trendingMovies.any { it.subjectId == tmdbId && it.mediaType == "tv" } -> "tv"
            else -> "movie"
        }
        Toast.makeText(this, "Opening $title on Brody's TV...", Toast.LENGTH_SHORT).show()
        recordMedia(BrodyContent.PKG)
        Thread {
            // Best-effort 1: try VIEW intents that may be handled by Brody (no public schema confirmed).
            val id = tmdbId?.toIntOrNull()
            val tried = if (id != null) tryBrodyDirectOpen(id, type, title) else false
            if (!tried) {
                runOnUiThread {
                    // Best-effort 2: open Brody and search/navigate to the title.
                    val brodyIntent = packageManager.getLeanbackLaunchIntentForPackage(BrodyContent.PKG)
                        ?: packageManager.getLaunchIntentForPackage(BrodyContent.PKG)
                    if (brodyIntent == null) {
                        // fallback to MovieBox exact if Brody missing
                        openMovieByTitle(title)
                    } else {
                        brodyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(brodyIntent)
                        // give Brody a moment then try in-app search (best-effort; depends on Tapper support)
                        heroHandler.postDelayed({ Tapper.searchIn(this, BrodyContent.PKG, title) }, 1800)
                    }
                }
            }
        }.start()
    }

    /** Try undocumented/direct routes for Brody title detail. Returns true if an intent was fired. */
    private fun tryBrodyDirectOpen(tmdbId: Int, mediaType: String, title: String): Boolean {
        val tmdbUrl = "https://www.themoviedb.org/$mediaType/$tmdbId"
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse(tmdbUrl)).setPackage(BrodyContent.PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("brody://title/$mediaType/$tmdbId")).setPackage(BrodyContent.PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("brody://tmdb/$mediaType/$tmdbId")).setPackage(BrodyContent.PKG),
            Intent(Intent.ACTION_VIEW).setPackage(BrodyContent.PKG).putExtra("tmdb_id", tmdbId).putExtra("tmdbId", tmdbId).putExtra("media_type", mediaType).putExtra("mediaType", mediaType).putExtra("title", title)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val resolved = packageManager.queryIntentActivities(intent, 0)
                if (resolved.isNotEmpty()) {
                    runOnUiThread { startActivity(intent) }
                    return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    /**
     * Open the exact movie for a trending tile / Watch now: when the Movies app is MovieBox, resolve the title to its
     * MovieBox subjectId and deep-link straight onto it (like Resume); otherwise just open the chosen Movies app.
     * The resolve does network + a token read, so it runs off the UI thread; falls back to opening MovieBox if it fails.
     */
    private fun openMovieByTitle(title: String) {
        if (title.isBlank()) { openTarget("movies", "Movies"); return }
        val moviesPkg = targetPkg("movies")
        if (moviesPkg != AppCatalog.MBOX) {
            if (moviesPkg == BrodyContent.PKG) { openBrodyTitle(null, title); return }
            openTarget("movies", "Movies"); return
        }
        Toast.makeText(this, "Opening ...$title...", Toast.LENGTH_SHORT).show()
        recordMedia(AppCatalog.MBOX)
        Thread {
            val hit = MovieBoxApi.resolve(this, title)
            runOnUiThread {
                if (hit != null) TvSystem.startActivityView(this, MovieBoxApi.deepLink(hit.subjectId))
                else openTarget("movies", "Movies")
            }
        }.start()
    }

    private fun pickTarget(slot: String, title: String) {
        val list = apps
        if (list.isEmpty()) {
            Toast.makeText(this, "Apps are still loading, try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        val names = list.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(names) { _, which ->
                val chosen = list[which]
                prefs().edit().putString("target_$slot", chosen.component.packageName).apply()
                Toast.makeText(this, "${chosen.label} will open from here", Toast.LENGTH_SHORT).show()
                refreshResumeBox()
            }
            .show()
    }

    // ---------- Continue watching / listening ----------

    private fun setCardFocus(card: ResumeCard) {
        val focused = card.box.hasFocus()
        (card.box.background as? GradientDrawable)?.setStroke(
            dpPx(if (focused) 3 else 2),
            Color.parseColor(if (focused) "#FFFFFF" else card.accent)
        )
    }

    /** Small round button on the Listen tile (previous / play-pause / next). */
    private fun controlButton(glyph: String, card: () -> ResumeCard, onClick: () -> Unit): TextView = TextView(this).apply {
        text = glyph
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        isFocusable = true
        isClickable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#33FFFFFF"))
        }
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, hasFocus ->
            (v.background as? GradientDrawable)?.setColor(Color.parseColor(if (hasFocus) "#22C55E" else "#33FFFFFF"))
            v.post { setCardFocus(card()) }
        }
    }

    private fun mediaControl(key: String) {
        TvSystem.mediaKey(this, key)
        MusicWatcher.refreshSoon()
    }

    private fun makeResumeSpotlight(): ResumeSpotlight {
        val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClipPx(art, dpPx(16).toFloat())
        val scrim = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#10000000"), Color.parseColor("#CC090D16")))
        }
        val kicker = TextView(this).apply {
            text = "LAST PLAYED"
            setTextColor(Color.parseColor("#B8C7FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val title = TextView(this).apply {
            text = "Nothing played yet"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
        }
        val meta = TextView(this).apply {
            text = "Your last movie or channel will appear here"
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 2
        }
        val button = TextView(this).apply {
            text = "\u25B6  Resume"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dpPx(16), dpPx(10), dpPx(16), dpPx(10))
            background = GradientDrawable().apply { cornerRadius = dpPx(18).toFloat(); setColor(Color.WHITE) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(16), dpPx(14), dpPx(16), dpPx(14))
            addView(kicker)
            addView(title)
            addView(meta)
            addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpPx(10) })
        }
        val inner = FrameLayout(this).apply {
            addView(art, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(textCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        roundClipPx(inner, dpPx(18).toFloat())
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpPx(20).toFloat()
                setColor(Color.parseColor("#3320293A"))
                setStroke(dpPx(1), Color.parseColor("#55FFFFFF"))
            }
            setPadding(dpPx(2), dpPx(2), dpPx(2), dpPx(2))
            isFocusable = true
            isClickable = true
            addView(inner, LinearLayout.LayoutParams(dpPx(360), dpPx(210)))
            setOnClickListener { spotlightAction?.invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.03f else 1f).scaleY(if (hasFocus) 1.03f else 1f).setDuration(120).start()
                (v.background as? GradientDrawable)?.setStroke(dpPx(if (hasFocus) 3 else 1), Color.parseColor(if (hasFocus) "#FFFFFFFF" else "#55FFFFFF"))
            }
        }
        return ResumeSpotlight(box, art, kicker, title, meta, button)
    }

    private fun makeResumeCard(kicker: String, accent: String, withControls: Boolean = false): ResumeCard {
        val icon = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(icon, 0.22f)
        val kickerView = TextView(this).apply {
            text = kicker
            setTextColor(Color.parseColor(if (accent == "#3B82F6") "#7DD3FC" else "#86EFAC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val title = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(kickerView)
            addView(title)
        }
        // The app part (icon + texts) opens the app; the Listen tile adds previous / play-pause / next buttons
        lateinit var card: ResumeCard
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            addView(icon, LinearLayout.LayoutParams(dpPx(44), dpPx(44)))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dpPx(12)
            })
            setOnFocusChangeListener { v, _ -> v.post { setCardFocus(card) } }
        }
        var playPause: TextView? = null
        val controls = if (!withControls) null else LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val lp = { LinearLayout.LayoutParams(dpPx(32), dpPx(32)).apply { leftMargin = dpPx(6) } }
            addView(controlButton("⏮", { card }) { mediaControl("previous") }, lp())
            playPause = controlButton("❚❚", { card }) { mediaControl("play-pause") }
            addView(playPause, lp())
            addView(controlButton("⏭", { card }) { mediaControl("next") }, lp())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(14), dpPx(10), dpPx(14), dpPx(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(14).toFloat()
                setColor(Color.parseColor("#CC1E2433"))
                setStroke(dpPx(2), Color.parseColor(accent))
            }
            visibility = View.GONE
            addView(main, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (controls != null) addView(controls)
        }
        card = ResumeCard(box, main, icon, kickerView, title, controls, playPause, accent, kicker)
        return card
    }

    private fun isMusicApp(pkg: String): Boolean = MusicApps.isMusic(this, pkg)

    /** Music playing (or paused) in a music app: the Listen tile shows the song with its controls. */
    private val musicListener: (TvSystem.NowPlaying?) -> Unit = { np -> applyNowPlaying(np) }
    private var showingNowPlaying = false

    private fun applyNowPlaying(np: TvSystem.NowPlaying?) {
        if (orbit != null) { updateOrbitRadioMeta(); return }
        if (!::listenCard.isInitialized) return
        if (np == null) {
            if (showingNowPlaying) {
                showingNowPlaying = false
                listenCard.controls?.visibility = View.GONE
                refreshResumeBox()
            }
            return
        }
        showingNowPlaying = true
        val app = WatchListen.appLabel(this, np.pkg)
        listenCard.kicker.text = if (np.playing) "NOW PLAYING · ${app.uppercase()}" else "PAUSED · ${app.uppercase()}"
        listenCard.title.text = listOfNotNull(np.title, np.artist).joinToString(" · ").ifEmpty { app }
        try {
            listenCard.icon.setImageDrawable(packageManager.getApplicationIcon(np.pkg))
        } catch (_: Exception) {
        }
        listenCard.playPause?.text = if (np.playing) "❚❚" else "▶"
        listenCard.controls?.visibility = View.VISIBLE
        listenCard.main.setOnClickListener {
            if (isMusicApp(np.pkg)) playMusicAppFromHome(np.pkg) else TvSystem.resumeOrLaunch(this, np.pkg)
        }
        listenCard.box.visibility = View.VISIBLE
    }

    private fun mediaPackages(): Set<String> {
        val s = HashSet<String>(defaultMediaPackages)
        s.add(targetPkg("movies"))
        s.add(targetPkg("live"))
        s.remove("")
        return s
    }

    /** Remember the last video app and the last music app opened from this launcher. */
    private fun recordMedia(pkg: String) {
        val key = if (isMusicApp(pkg)) "last_music" else if (pkg in mediaPackages()) "last_media" else return
        prefs().edit()
            .putString("${key}_pkg", pkg)
            .putLong("${key}_time", System.currentTimeMillis())
            .apply()
    }

    /**
     * Android's usage log (also sees apps opened some other way): the last video app and the last music app
     * brought to the front in the past 12 hours. Needs the usage permission granted once with adb.
     */
    @Suppress("DEPRECATION")
    private fun lastForegroundMedia(media: Set<String>): Pair<Pair<String, Long>?, Pair<String, Long>?> {
        var watch: Pair<String, Long>? = null
        var listen: Pair<String, Long>? = null
        try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return Pair(null, null)
            val end = System.currentTimeMillis()
            // Nothing from before "Clear Continue Watching & Listening"
            val start = maxOf(end - 12L * 60L * 60L * 1000L, prefs().getLong("resume_cleared_at", 0L))
            val events = usm.queryEvents(start, end) ?: return Pair(null, null)
            val e = UsageEvents.Event()
            val musicCache = HashMap<String, Boolean>()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
                val p = e.packageName ?: continue
                if (musicCache.getOrPut(p) { isMusicApp(p) }) listen = Pair(p, e.timeStamp)
                else if (p in media) watch = Pair(p, e.timeStamp)
            }
        } catch (_: Exception) {
        }
        return Pair(watch, listen)
    }

    private fun launchIntentFor(pkg: String): Intent? =
        packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: packageManager.getLaunchIntentForPackage(pkg)

    /** Times in the future come from the TV's 2030 clock right after boot; count them as oldest. */
    private fun sane(t: Long): Long = if (t > System.currentTimeMillis() + 60L * 60L * 1000L) 0L else t

    private fun newest(saved: Pair<String?, Long>, usage: Pair<String, Long>?): String? =
        if (usage != null && sane(usage.second) > sane(saved.second)) usage.first else saved.first ?: usage?.first

    /** Newest video app and newest music app from the accessibility helper's record of apps on screen. */
    private fun recentMedia(media: Set<String>): Pair<Pair<String, Long>?, Pair<String, Long>?> {
        val cleared = prefs().getLong("resume_cleared_at", 0L)
        val recent = try { RecentApps.entries(this) } catch (_: Exception) { emptyList() }
        val watchPkgs = media + favList().mapNotNull { k -> apps.firstOrNull { it.key == k }?.component?.packageName }
        val listen = recent.firstOrNull { it.second > cleared && isMusicApp(it.first) }
        val watch = recent.firstOrNull { it.second > cleared && it.first in watchPkgs && !isMusicApp(it.first) }
        return Pair(watch, listen)
    }

    private fun refreshResumeBox() {
        if (orbit != null) { refreshOrbitContinue(); return }
        try {
            val (usageWatch, usageListen) = lastForegroundMedia(mediaPackages())
            val (recentWatch, recentListen) = recentMedia(mediaPackages())
            val watchUsage = listOfNotNull(usageWatch, recentWatch).maxByOrNull { sane(it.second) }
            val listenUsage = listOfNotNull(usageListen, recentListen).maxByOrNull { sane(it.second) }
            // Older versions saved the last app under last_media_*; a music app there counts for listening
            val savedMedia = prefs().getString("last_media_pkg", null)
            val savedWatch = if (savedMedia != null && !isMusicApp(savedMedia)) savedMedia else null
            val savedListen = prefs().getString("last_music_pkg", null) ?: savedMedia?.takeIf { isMusicApp(it) }
            val watchPkg = newest(Pair(savedWatch, prefs().getLong("last_media_time", 0L)), watchUsage)
            val listenPkg = newest(Pair(savedListen, prefs().getLong("last_music_time", 0L)), listenUsage)
            showResume(watchCard, watchPkg)
            // While a music app has a session, the Listen tile shows its song instead (applyNowPlaying)
            if (!showingNowPlaying) {
                showResume(listenCard, listenPkg)
            }
            refreshResumeSpotlightAsync(watchPkg)
            refreshLiveChannels()
        } catch (_: Exception) {
        }
    }

    private fun refreshResumeSpotlightAsync(fallbackWatchPkg: String?) {
        if (!::resumeSpotlight.isInitialized) return
        Thread {
            val bizflixLast = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.continueWatching(this) }.getOrDefault(emptyList()).firstOrNull()
            } else null
            val brodyLast = runCatching { BrodyContent.lastPlayed(this) }.getOrNull()
            val movieLast = MovieBoxHistory.list(this).firstOrNull()
            runOnUiThread {
                try {
                    when {
                        liveWins() -> {
                            val p = prefs()
                            resumeSpotlight.kicker.text = "LIVE 24/7 • LAST WATCHED"
                            resumeSpotlight.title.text = p.getString("last_live_name", null) ?: "Live channel"
                            resumeSpotlight.meta.text = "Tune back in"
                            val art = p.getString("last_live_poster", null)
                            if (!art.isNullOrEmpty()) resumeSpotlight.art.loadUrl(art, 720, true) else resumeSpotlight.art.setImageResource(0)
                            spotlightAction = { openLastLiveChannel() }
                        }
                        bizflixLast != null -> {
                            resumeSpotlight.kicker.text = "CONTINUE WATCHING • BIZFLIX"
                            resumeSpotlight.title.text = bizflixLast.name
                            resumeSpotlight.meta.text = "Resume ${bizflixLast.episodeLabel}"
                            val art = bizflixLast.backdropUrl ?: bizflixLast.posterUrl
                            if (!art.isNullOrEmpty()) resumeSpotlight.art.loadUrl(art, 720, true) else resumeSpotlight.art.setImageResource(0)
                            spotlightAction = {
                                recordMedia(BizflixContent.PKG)
                                BizflixContent.openPlayer(this, bizflixLast)
                            }
                        }
                        brodyLast != null -> {
                            resumeSpotlight.kicker.text = "LAST PLAYED • BRODY'S TV"
                            resumeSpotlight.title.text = brodyLast.title
                            resumeSpotlight.meta.text = brodyLast.subtitle
                            val art = brodyLast.backdrop ?: brodyLast.poster
                            if (!art.isNullOrEmpty()) resumeSpotlight.art.loadUrl(art, 720, true) else resumeSpotlight.art.setImageResource(0)
                            spotlightAction = { openBrodyTitle(brodyLast.tmdbId?.toString(), brodyLast.title, brodyLast.mediaType) }
                        }
                        movieLast != null -> {
                            resumeSpotlight.kicker.text = "LAST PLAYED • MOVIEBOX"
                            resumeSpotlight.title.text = movieLast.title
                            resumeSpotlight.meta.text = "Resume where you left off"
                            val art = movieLast.coverUrl
                            if (!art.isNullOrEmpty()) resumeSpotlight.art.loadUrl(art, 720, true) else resumeSpotlight.art.setImageResource(0)
                            spotlightAction = { prefs().edit().putLong("last_movie_time", System.currentTimeMillis()).apply(); TvSystem.startActivityView(this, MovieBoxHistory.deepLink(movieLast.subjectId)) }
                        }
                        fallbackWatchPkg != null -> {
                            resumeSpotlight.kicker.text = "LAST PLAYED • APP"
                            resumeSpotlight.title.text = WatchListen.appLabel(this, fallbackWatchPkg)
                            resumeSpotlight.meta.text = "Resume your last app"
                            resumeSpotlight.art.setImageDrawable(null)
                            spotlightAction = { recordMedia(fallbackWatchPkg); TvSystem.resumeOrLaunch(this, fallbackWatchPkg) }
                        }
                        else -> {
                            resumeSpotlight.kicker.text = "LAST PLAYED"
                            resumeSpotlight.title.text = "Nothing played yet"
                            resumeSpotlight.meta.text = "Your last movie or channel will appear here"
                            spotlightAction = { openTarget("movies", "Movies") }
                        }
                    }
                } catch (_: Exception) {}
            }
        }.start()
    }

    // A live channel counts as the last played item only if it was opened after the last movie or show (ties go to the movie)
    private fun liveWins(): Boolean {
        val p = prefs()
        val live = p.getLong("last_live_time", 0L)
        return live > 0L && live > p.getLong("last_movie_time", 0L)
    }

    private fun openLastLiveChannel() {
        val p = prefs()
        val id = p.getString("last_live_id", null) ?: return
        // Bizflix channels are reopened exactly (provider:index)
        if (id.contains(":") && BizflixContent.installed(this)) {
            val provider = id.substringBefore(":")
            val index = id.substringAfter(":").toIntOrNull()
            if (index != null) {
                BizflixContent.openChannel(this, provider, index, p.getString("last_live_name", null))
                return
            }
        }
        Thread {
            val ch = runCatching { BrodyContent.recentAndFavoriteChannels(this, 6) }
                .getOrDefault(emptyList()).firstOrNull { it.id == id }
            runOnUiThread {
                if (ch != null) openChannel(ch)
                else Toast.makeText(this, "Open Bizflix from the Live row", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /**
     * Live 24/7 row (Aurora): Bizflix's own recent channels, favorites first, each tuning straight into that channel.
     * Falls back to Brody's TV when Bizflix has nothing to show.
     */
    private fun refreshLiveChannels() {
        if (!::channelsRow.isInitialized || !isAuroraHome()) return
        Thread {
            val bizflix = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.recentChannels(this, 6, BizflixContent.favouriteChannels(this)) }.getOrDefault(emptyList())
            } else emptyList()
            val brody = if (bizflix.isEmpty()) runCatching { BrodyContent.recentAndFavoriteChannels(this, 6) }.getOrDefault(emptyList()) else emptyList()
            runOnUiThread {
                val tiles = if (bizflix.isNotEmpty()) {
                    bizflix.map { ch ->
                        Tile(ch.name, null, ch.logo, null,
                            onClick = { openBizflixChannel(ch) },
                            onLongClick = {
                                val nowFav = BizflixContent.toggleFavouriteChannel(this, ch.id)
                                Toast.makeText(this, if (nowFav) "Favorited ${ch.name}" else "Removed ${ch.name}", Toast.LENGTH_SHORT).show()
                                refreshLiveChannels()
                            }
                        )
                    } + Tile("See all", null, null, "+", onClick = { BizflixContent.openLiveChannels(this) })
                } else {
                    brody.map { ch ->
                        Tile(ch.name, null, ch.poster ?: ch.backdrop, null,
                            onClick = {
                                BrodyContent.markRecentChannel(this, ch.id)
                                openChannel(ch)
                            },
                            onLongClick = {
                                val nowFav = BrodyContent.toggleFavoriteChannel(this, ch.id)
                                Toast.makeText(this, if (nowFav) "Favorited ${ch.name}" else "Removed ${ch.name}", Toast.LENGTH_SHORT).show()
                                refreshLiveChannels()
                            }
                        )
                    } + Tile("See all", null, null, "+", onClick = { startActivity(Intent(this, ChannelsActivity::class.java)) })
                }
                channelsAdapter.tiles = tiles
                channelsAdapter.notifyDataSetChanged()
            }
        }.start()
    }

    /** Open a Bizflix channel: the exact channel plays (provider:index), and home remembers it. */
    private fun openBizflixChannel(ch: BizflixContent.Channel) {
        prefs().edit()
            .putString("last_live_id", ch.id)
            .putString("last_live_name", ch.name)
            .putString("last_live_poster", ch.logo)
            .putLong("last_live_time", System.currentTimeMillis())
            .apply()
        recordMedia(BizflixContent.PKG)
        BizflixContent.openChannel(this, ch)
    }

    private fun openChannel(ch: BrodyContent.Channel) {
        BrodyContent.markRecentChannel(this, ch.id)
        prefs().edit()
            .putString("last_live_id", ch.id)
            .putString("last_live_name", ch.name)
            .putString("last_live_poster", ch.poster ?: ch.backdrop)
            .putLong("last_live_time", System.currentTimeMillis())
            .apply()
        val intent = packageManager.getLeanbackLaunchIntentForPackage(BrodyContent.PKG)
            ?: packageManager.getLaunchIntentForPackage(BrodyContent.PKG)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            Toast.makeText(this, "Brody's TV not installed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showResume(card: ResumeCard, pkg: String?) {
        val intent = pkg?.let { launchIntentFor(it) }
        if (pkg == null || intent == null) {
            card.box.visibility = View.GONE
            return
        }
        card.kicker.text = card.defaultKicker
        card.title.text = WatchListen.appLabel(this, pkg)
        try {
            card.icon.setImageDrawable(packageManager.getApplicationIcon(pkg))
        } catch (_: Exception) {
        }
        card.main.setOnClickListener {
            if (isMusicApp(pkg)) {
                playMusicAppFromHome(pkg)        // music: just play, stay on the home screen
            } else if (pkg == BizflixContent.PKG && bizflixContinueCache.isNotEmpty()) {
                recordMedia(pkg)
                BizflixContent.openPlayer(this, bizflixContinueCache.first())
            } else {
                recordMedia(pkg)
                TvSystem.resumeOrLaunch(this, pkg)   // video: open it (resume if running)
            }
        }
        card.box.visibility = View.VISIBLE
    }

    /**
     * Play a music app (e.g. Spotify) straight from the home screen without going through Watch + Listen: resume it in
     * the background via its media session if it has one, otherwise open the app so it can start.
     */
    private fun playMusicAppFromHome(pkg: String) {
        recordMedia(pkg)
        if (MusicSessions.resume(this, pkg)) {
            Toast.makeText(this, "Playing on ${WatchListen.appLabel(this, pkg)}", Toast.LENGTH_SHORT).show()
        } else {
            TvSystem.resumeOrLaunch(this, pkg)
        }
    }

    // ---------- TMDB ----------

    private var trendingRefreshScheduled = false
    // Once MovieBox's catalog-backed trending has loaded, a slow TMDB fallback must not overwrite it.
    @Volatile private var trendingIsMovieBox = false
    // Re-pull MovieBox's trending feed every hour so the row stays current.
    private val hourlyTrending = object : Runnable {
        override fun run() { trendingRefreshScheduled = false; fetchTrending() }
    }

    /**
     * Trending row. Aurora and Orbit: Bizflix's catalogue (TMDB trending, the same list Bizflix's own home shows),
     * opened straight in Bizflix. Classic: MovieBox trending (exact deep-link), then TMDB fallback.
     * Brody's TV is only used when Bizflix cannot be read.
     */
    private fun fetchTrending() {
        if (usesBizflixHome() && BizflixContent.installed(this)) {
            fetchTmdbTrending()
            if (!trendingRefreshScheduled) {
                trendingRefreshScheduled = true
                val host: View = orbit ?: heroBackdropImage
                host.postDelayed(hourlyTrending, 3_600_000L)
            }
            return
        }
        Thread {
            val brody = if (usesBizflixHome()) runCatching { BrodyContent.trending(this) }.getOrDefault(emptyList()) else emptyList()
            val mb = if (brody.isEmpty()) runCatching { MovieBoxApi.trending(this) }.getOrDefault(emptyList()) else emptyList()
            runOnUiThread {
                when {
                    brody.isNotEmpty() -> {
                        trendingIsMovieBox = false
                        trendingMovies = brody.map {
                            TmdbItem(it.title, it.overview, it.backdropUrl ?: it.posterUrl ?: "", it.posterUrl ?: it.backdropUrl ?: "", it.mediaType, it.tmdbId.toString(), it.tmdbId)
                        }
                        trendingRetries = 0
                        updateHeroAndShelves()
                    }
                    mb.isNotEmpty() -> {
                        trendingIsMovieBox = true
                        trendingMovies = mb.map {
                            val img = it.banner ?: it.poster ?: ""
                            TmdbItem(it.title, it.desc, img, img, if (it.subjectType == 1) "movie" else "tv", it.subjectId)
                        }
                        trendingRetries = 0
                        updateHeroAndShelves()
                    }
                    trendingMovies.isEmpty() -> fetchTmdbTrending()
                }
                if (!trendingRefreshScheduled) {
                    trendingRefreshScheduled = true
                    // Orbit has no hero backdrop; post from the dial instead so the hourly refresh still runs
                    val host: View = orbit ?: heroBackdropImage
                    host.postDelayed(hourlyTrending, 3_600_000L)
                }
            }
        }.start()
    }

    private fun fetchTmdbTrending() {
        Thread {
            try {
                val url = URL("https://api.themoviedb.org/3/trending/all/week")
                val conn = url.openConnection() as HttpsURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                TmdbAuth.apply(conn)

                val code = conn.responseCode
                if (code == 200) {
                    val responseString = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(responseString)
                    val results = json.getJSONArray("results")
                    val list = ArrayList<TmdbItem>()

                    for (i in 0 until results.length()) {
                        val item = results.getJSONObject(i)
                        val title = item.optString("title").ifEmpty { item.optString("name", "Unknown Title") }
                        val overview = item.optString("overview", "")
                        val backdropPath = item.optString("backdrop_path", "")
                        val posterPath = item.optString("poster_path", "")
                        val mediaType = item.optString("media_type", "movie")

                        val backdropUrl = if (backdropPath.isNotEmpty()) "https://image.tmdb.org/t/p/w1280$backdropPath" else ""
                        // Landscape card picture: smaller version of the backdrop, or the poster if there is no backdrop
                        val tileUrl = if (backdropPath.isNotEmpty()) {
                            "https://image.tmdb.org/t/p/w780$backdropPath"
                        } else if (posterPath.isNotEmpty()) {
                            "https://image.tmdb.org/t/p/w300$posterPath"
                        } else {
                            ""
                        }

                        val id = item.optInt("id", 0)
                        list.add(TmdbItem(title, overview, backdropUrl, tileUrl, mediaType, tmdbId = id.takeIf { it > 0 }))
                    }

                    runOnUiThread {
                        if (!trendingIsMovieBox) {          // don't clobber MovieBox's catalog-backed list
                            if (list.isNotEmpty()) trendingMovies = list
                            trendingRetries = 0
                            updateHeroAndShelves()
                            if (list.isEmpty()) fetchBrodyFallback()
                        }
                    }
                } else {
                    runOnUiThread {
                        if (trendingMovies.isEmpty()) {
                            trendingMessage("Couldn't load trending titles (error $code).")
                            fetchBrodyFallback()
                        }
                    }
                }
                conn.disconnect()
            } catch (e: Exception) {
                e.printStackTrace()
                // Common right after a reboot: the launcher is up before Wi-Fi connects. Retry a few times with a
                // growing delay instead of giving up, and only show the message once the retries are used up.
                runOnUiThread {
                    if (trendingRetries < trendingRetryDelays.size) {
                        trendingMessage("Loading trending titles…")
                        val delay = trendingRetryDelays[trendingRetries++]
                        val host: View = orbit ?: heroBackdropImage
                        host.postDelayed({ if (trendingMovies.isEmpty()) fetchTmdbTrending() }, delay)
                    } else {
                        trendingMessage("Couldn't load trending titles. Check the TV's internet connection.")
                        fetchBrodyFallback()
                    }
                }
            }
        }.start()
    }

    /** Last resort for the trending row when both Bizflix's catalogue (TMDB) and MovieBox cannot be read. */
    private fun fetchBrodyFallback() {
        if (trendingMovies.isNotEmpty()) return
        Thread {
            val brody = runCatching { BrodyContent.trending(this) }.getOrDefault(emptyList())
            runOnUiThread {
                if (brody.isNotEmpty() && trendingMovies.isEmpty()) {
                    trendingMovies = brody.map {
                        TmdbItem(it.title, it.overview, it.backdropUrl ?: it.posterUrl ?: "", it.posterUrl ?: it.backdropUrl ?: "", it.mediaType, it.tmdbId.toString(), it.tmdbId)
                    }
                    trendingRetries = 0
                    updateHeroAndShelves()
                }
            }
        }.start()
    }

    // Boot retry schedule: 3s, 6s, 10s, 20s, 30s (then stop; onResume retries again on the next visit)
    private var trendingRetries = 0
    private val trendingRetryDelays = longArrayOf(3000, 6000, 10000, 20000, 30000)

    /** Trending load messages: the hero's description in Aurora/Classic, the Movies item's meta line in Orbit. */
    private fun trendingMessage(text: String) {
        if (orbit != null) orbit?.setItemMeta(1, text) else heroDesc.text = text
    }

    private fun updateHeroAndShelves() {
        if (orbit != null) { updateOrbitTrendingMeta(); return }
        if (trendingMovies.isNotEmpty()) {
            currentHeroIndex = 0
            rebuildHeroItems()
            heroItems.firstOrNull()?.let { updateHeroBanner(it) }

            topPicksAdapter.tiles = trendingMovies.mapIndexed { index, movie ->
                Tile(
                    label = movie.title,
                    iconDrawable = null,
                    imageUrl = movie.tileUrl.ifEmpty { null },
                    glyph = if (movie.tileUrl.isEmpty()) movie.title.take(2).uppercase() else null,
                    onClick = { openMovie(movie.subjectId, movie.title) },
                    onFocused = { previewHero(index) }
                )
            }
            topPicksAdapter.notifyDataSetChanged()
        }
    }
}

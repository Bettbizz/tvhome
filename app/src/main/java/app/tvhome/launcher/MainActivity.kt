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
    val subjectId: String? = null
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
            } catch (_: Exception) {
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

    // Hero rotation items: the MovieBox resume movie (when there is one) followed by the trending titles
    private class HeroItem(
        val title: String, val desc: String, val kicker: String, val backdropUrl: String,
        val resume: Boolean = false, val subjectId: String? = null, val percent: Int = 0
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
        "com.community.mbox.tv",
        "com.world.youcinetv",
        "io.gh.reisxd.tizentube.cobalt",
        "com.playfy.tv",
        "com.spotify.tv.android"
    )

    private val tmdbApiKey = "270da47d83169f9835203d575c1a7d75"

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)
    private fun pinnedSet(): Set<String> = prefs().getStringSet("pins", emptySet()) ?: emptySet()

    private fun homeStyle(): String = prefs().getString("home_style", "aurora") ?: "aurora"
    private fun isAuroraHome(): Boolean = homeStyle() == "aurora"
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
        val trendingTitle = if (isAuroraHome()) "Trending on Brody's TV" else "Trending Movies & TV"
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
        val glowRoot = if (homeStyle() == "glow") runCatching { buildGlowRoot() }.getOrNull() else null
        setContentView(glowRoot ?: rootLayout)
        panel = OverlayPanel(this, glowRoot ?: rootLayout)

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
        // The slideshow only runs while the launcher is on screen
        userInteracted = false
        heroHandler.removeCallbacks(heroRunnable)
        heroHandler.postDelayed(heroRunnable, heroIntervalMs)
    }

    // ---- Glow home: minimal screen with a trending backdrop, a clock and four text sections ----
    // Opt-in via Settings > Home style. The Aurora/Classic views are still built underneath, so every
    // existing lateinit view and refresh path stays valid. If the glow screen fails to build, the normal home is shown.
    private var glowBackdrop: ImageView? = null
    private var glowClock: TextView? = null
    private var glowTitle: TextView? = null
    private var glowSub: TextView? = null
    private var glowContinue: TextView? = null
    private val glowItems = ArrayList<TextView>()

    private fun nextHomeStyle(): String = when (homeStyle()) { "aurora" -> "glow"; "glow" -> "classic"; else -> "aurora" }
    private fun homeStyleMenuLabel(): String = when (homeStyle()) {
        "glow" -> "Glow (new) - tap for Classic"
        "classic" -> "Classic - tap for Aurora"
        else -> "Aurora - tap for Glow (new)"
    }

    /** Once a day, look for a newer build and ask before installing it. Each build is only offered once. */
    private fun maybeCheckForUpdate() {
        if (!Updater.hasToken(this)) return
        val now = System.currentTimeMillis()
        if (now - prefs().getLong("last_update_check", 0L) < 24L * 3600_000L) return
        prefs().edit().putLong("last_update_check", now).apply()
        Updater.checkLatest(this) { number ->
            if (prefs().getLong("update_offered_build", 0L) == number) return@checkLatest
            prefs().edit().putLong("update_offered_build", number).apply()
            AlertDialog.Builder(this)
                .setTitle("Update available")
                .setMessage("A new launcher build ($number) is ready. Install it now?")
                .setPositiveButton("Install") { _, _ -> Updater.update(this) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() } }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun glowTimeText(): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())

    private fun buildGlowRoot(): FrameLayout {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#09090B")) }

        glowBackdrop = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        root.addView(glowBackdrop, FrameLayout.LayoutParams(-1, -1))
        // Dim the poster to about a third so the home controls sit on a calm background
        root.addView(View(this).apply { setBackgroundColor(Color.parseColor("#B809090B")) }, FrameLayout.LayoutParams(-1, -1))
        root.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#FF09090B"), Color.parseColor("#9909090B"), Color.parseColor("#0009090B")))
        }, FrameLayout.LayoutParams(-1, -1))
        root.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#B309090B"), Color.parseColor("#0009090B")))
        }, FrameLayout.LayoutParams(-1, -1))

        glowClock = TextView(this).apply {
            text = glowTimeText()
            setTextColor(Color.parseColor("#FAFAFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 96f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        root.addView(glowClock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dpPx(72); topMargin = dpPx(48)
        })

        val kicker = TextView(this).apply {
            text = "TRENDING ON BRODY'S TV"
            setTextColor(Color.parseColor("#C9CFE0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        glowTitle = TextView(this).apply {
            text = "Loading..."
            setTextColor(Color.parseColor("#FAFAFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 60f)
            typeface = Typeface.DEFAULT_BOLD
        }
        glowSub = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(kicker)
            addView(glowTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpPx(10) })
            addView(glowSub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpPx(10) })
        }
        root.addView(info, FrameLayout.LayoutParams(dpPx(820), -2, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dpPx(72); bottomMargin = dpPx(170)
        })

        glowContinue = TextView(this).apply {
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dpPx(16), dpPx(8), dpPx(16), dpPx(8))
            isFocusable = true
            isClickable = true
            visibility = View.GONE
            background = GradientDrawable().apply { cornerRadius = dpPx(16).toFloat(); setColor(Color.parseColor("#33000000")) }
            setOnClickListener {
                val id = continueMovieId ?: return@setOnClickListener
                recordMedia(AppCatalog.MBOX)
                runCatching { TvSystem.startActivityView(this@MainActivity, MovieBoxHistory.deepLink(id)) }
            }
            setOnFocusChangeListener { v, hasFocus ->
                (v.background as? GradientDrawable)?.setColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#33000000"))
                (v as TextView).setTextColor(Color.parseColor(if (hasFocus) "#000000" else "#E6FFFFFF"))
            }
        }
        root.addView(glowContinue, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            rightMargin = dpPx(72); topMargin = dpPx(60)
        })
        updateGlowContinue()

        val labels = listOf("Movies", "Series", "Live 24/7", "Apps")
        val actions: List<() -> Unit> = listOf(
            { openGlowTarget(BrodyContent.PKG) },
            { openGlowTarget(AppCatalog.MBOX) },
            { startActivity(Intent(this, ChannelsActivity::class.java)) },
            { showMoreApps() }
        )
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        glowItems.clear()
        labels.forEachIndexed { i, label ->
            val item = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
                setTextColor(Color.parseColor("#71717A"))
                setPadding(dpPx(28), dpPx(14), dpPx(28), dpPx(14))
                isFocusable = true
                isClickable = true
                setOnClickListener { runCatching { actions[i]() } }
                setOnFocusChangeListener { v, hasFocus ->
                    (v as TextView).setTextColor(Color.parseColor(if (hasFocus) "#FAFAFA" else "#71717A"))
                    v.background = if (hasFocus) GradientDrawable().apply {
                        gradientType = GradientDrawable.RADIAL_GRADIENT
                        gradientRadius = dpPx(170).toFloat()
                        colors = intArrayOf(Color.parseColor("#44C6F36B"), Color.parseColor("#00C6F36B"))
                    } else null
                }
            }
            glowItems.add(item)
            nav.addView(item, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpPx(20) })
        }
        root.addView(nav, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dpPx(60); bottomMargin = dpPx(48)
        })

        glowItems.firstOrNull()?.let { root.post { it.requestFocus() } }
        return root
    }

    private fun updateGlowHero() {
        val title = glowTitle ?: return
        val item = trendingMovies.firstOrNull() ?: return
        title.text = item.title
        glowSub?.text = if (item.mediaType == "tv") "Series" else "Movie"
        if (item.backdropUrl.isNotBlank()) glowBackdrop?.loadUrl(item.backdropUrl, 960, true)
    }

    /** Top-right line: the movie you last watched in MovieBox, with how far through it you are. */
    private fun updateGlowContinue() {
        val view = glowContinue ?: return
        val top = runCatching { MovieBoxHistory.list(this).firstOrNull() }.getOrNull()
        if (top == null) { view.visibility = View.GONE; return }
        view.text = "Continue · ${top.title} · ${top.percent}%"
        view.visibility = View.VISIBLE
    }

    private fun openGlowTarget(pkg: String) {
        val intent = launchIntentFor(pkg)
        if (intent == null) android.widget.Toast.makeText(this, "That app is not installed", android.widget.Toast.LENGTH_SHORT).show()
        else startActivity(intent)
    }

    override fun onResume() {
        super.onResume()
        maybeCheckForUpdate()
        glowClock?.text = glowTimeText()
        updateGlowContinue()
        TvSystem.clearBootToTv(this)
        Housekeeping.daily(this)
        refreshResumeBox()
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
        heroHandler.removeCallbacks(heroRunnable)
        if (receiverRegistered) {
            try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        heroHandler.removeCallbacksAndMessages(null)
        previewHandler.removeCallbacksAndMessages(null)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        scroll.smoothScrollTo(0, 0)
        refreshResumeBox()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {}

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
            OverlayPanel.Item("✨", "Home style", homeStyleMenuLabel()) { setHomeStyle(nextHomeStyle()) },
            OverlayPanel.Item("▶", "Movies app", "Which app the hero's Watch now opens") { pickTarget("movies", "Choose the app for Movies") },
            OverlayPanel.Item("📺", "Live app", "Which app the Live button opens") { pickTarget("live", "Choose the app for Live") },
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
        "digital" -> "Digital clock"; "nowplaying" -> "Now playing"; "dj" -> "DJ decks"; else -> "Analog clock"
    }

    /** Which screensaver face shows: a big analog clock, a big digital clock, the original now-playing card, or the
     *  AI DJ's two decks. */
    private fun showScreensaverStyle(back: () -> Unit) {
        val opts = listOf(
            "◷" to ("analog" to "Analog clock"), "◴" to ("digital" to "Digital clock"), "♪" to ("nowplaying" to "Now playing"),
            "🎧" to ("dj" to "DJ decks")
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
        if (event.action == KeyEvent.ACTION_DOWN) userInteracted = true
        val code = event.keyCode
        val firstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0

        // Source / Menu open their card, or close it when pressed again
        if (code == keySourceButton || code == KeyEvent.KEYCODE_TV_INPUT) {
            if (firstDown) { if (panel.isShowingKind("source")) panel.hide() else showSourcePanel() }
            return true
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (firstDown) { if (panel.isShowingKind("menu")) panel.hide() else showMenuPanel() }
            return true
        }
        if (panel.handleKey(event)) return true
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

    /** Rebuild the hero rotation: the resume movie (if any) first, then the trending titles. */
    private fun rebuildHeroItems() {
        val resume = MovieBoxHistory.list(this).firstOrNull()?.let {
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
            heroProgress.visibility = View.VISIBLE
            (heroProgressFill.layoutParams as LinearLayout.LayoutParams).weight = item.percent.coerceIn(1, 100).toFloat()
            (heroProgressRest.layoutParams as LinearLayout.LayoutParams).weight = (100 - item.percent).coerceIn(0, 99).toFloat()
            heroProgress.requestLayout()
        } else {
            watchButton.text = "Watch now"
            heroProgress.visibility = View.GONE
        }
    }

    private fun currentHeroResumeId(): String? = heroItems.getOrNull(currentHeroIndex)?.takeIf { it.resume }?.subjectId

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
                rebuildAppsRow()
                refreshResumeBox()
                if (focus) {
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
        rebuildAppsRow()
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
        val card = continueTileCard ?: return
        MovieBoxHistory.refresh(this) {
            runOnUiThread {
                val top = MovieBoxHistory.list(this).firstOrNull()
                if (top == null) { card.visibility = View.GONE; return@runOnUiThread }
                continueMovieId = top.subjectId
                updateGlowContinue()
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

    /** The label beside Watch now: how many matches are live (or coming up); hidden when PlayFy has none. */
    private fun refreshMatches() {
        if (!::matchesPill.isInitialized) return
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

    /** PlayFy's matches in a card: OK opens one in PlayFy; ◀/▶ pins it to the home screen; Refresh re-reads PlayFy. */
    private fun showMatches() {
        val items = AppCatalog.entries(this, AppCatalog.PLAYFY).map { m ->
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
        } + OverlayPanel.Item("↻", "Refresh from PlayFy", "Opens PlayFy for a few seconds") {
            Tapper.refresh(this, AppCatalog.PLAYFY)
        }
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

    /** Live: YouCine's channels in a card (when Live opens YouCine); any other Live app just opens. */
    private fun showLiveChannels() {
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
     * - Aurora (Brody source): best-effort exact open in Brody's TV. Brody has no confirmed public detail deep-link,
     *   so we try a direct VIEW intent with TMDB metadata, then fall back to launching Brody and running an in-app search.
     * - Classic/MovieBox source: exact MovieBox deep-link when subjectId is known, else resolve by title.
     */
    private fun openMovie(subjectId: String?, title: String) {
        val moviesPkg = targetPkg("movies")
        if (isAuroraHome() || moviesPkg == BrodyContent.PKG) {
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
        val id = prefs().getString("last_live_id", null) ?: return
        Thread {
            val ch = runCatching { BrodyContent.recentAndFavoriteChannels(this, 6) }
                .getOrDefault(emptyList()).firstOrNull { it.id == id }
            runOnUiThread {
                if (ch != null) openChannel(ch)
                else Toast.makeText(this, "Open Brody's TV from the Live row", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun refreshLiveChannels() {
        if (!::channelsRow.isInitialized || !isAuroraHome()) return
        Thread {
            val picks = runCatching { BrodyContent.recentAndFavoriteChannels(this, 6) }.getOrDefault(emptyList())
            runOnUiThread {
                val tiles = picks.map { ch ->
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
                channelsAdapter.tiles = tiles
                channelsAdapter.notifyDataSetChanged()
            }
        }.start()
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
            if (isMusicApp(pkg)) playMusicAppFromHome(pkg)        // music: just play, stay on the home screen
            else { recordMedia(pkg); TvSystem.resumeOrLaunch(this, pkg) }   // video: open it (resume if running)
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
     * Trending row. Aurora (Option 2): Brody's TV trending (local shelves), then TMDB fallback.
     * Classic: MovieBox trending (exact deep-link), then TMDB fallback.
     */
    private fun fetchTrending() {
        Thread {
            val brody = if (isAuroraHome()) runCatching { BrodyContent.trending(this) }.getOrDefault(emptyList()) else emptyList()
            val mb = if (brody.isEmpty()) runCatching { MovieBoxApi.trending(this) }.getOrDefault(emptyList()) else emptyList()
            runOnUiThread {
                when {
                    brody.isNotEmpty() -> {
                        trendingIsMovieBox = false
                        trendingMovies = brody.map {
                            TmdbItem(it.title, it.overview, it.backdropUrl ?: it.posterUrl ?: "", it.posterUrl ?: it.backdropUrl ?: "", it.mediaType, it.tmdbId.toString())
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
                    heroBackdropImage.postDelayed(hourlyTrending, 3_600_000L)
                }
            }
        }.start()
    }

    private fun fetchTmdbTrending() {
        Thread {
            try {
                val url = URL("https://api.themoviedb.org/3/trending/all/week?api_key=$tmdbApiKey")
                val conn = url.openConnection() as HttpsURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"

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

                        list.add(TmdbItem(title, overview, backdropUrl, tileUrl, mediaType))
                    }

                    runOnUiThread {
                        if (!trendingIsMovieBox) {          // don't clobber MovieBox's catalog-backed list
                            trendingMovies = list
                            trendingRetries = 0
                            updateHeroAndShelves()
                        }
                    }
                } else {
                    runOnUiThread { if (trendingMovies.isEmpty()) heroDesc.text = "Couldn't load trending titles (error $code)." }
                }
                conn.disconnect()
            } catch (e: Exception) {
                e.printStackTrace()
                // Common right after a reboot: the launcher is up before Wi-Fi connects. Retry a few times with a
                // growing delay instead of giving up, and only show the message once the retries are used up.
                runOnUiThread {
                    if (trendingRetries < trendingRetryDelays.size) {
                        heroDesc.text = "Loading trending titles…"
                        val delay = trendingRetryDelays[trendingRetries++]
                        heroBackdropImage.postDelayed({ if (trendingMovies.isEmpty()) fetchTmdbTrending() }, delay)
                    } else {
                        heroDesc.text = "Couldn't load trending titles. Check the TV's internet connection."
                    }
                }
            }
        }.start()
    }

    // Boot retry schedule: 3s, 6s, 10s, 20s, 30s (then stop; onResume retries again on the next visit)
    private var trendingRetries = 0
    private val trendingRetryDelays = longArrayOf(3000, 6000, 10000, 20000, 30000)

    private fun updateHeroAndShelves() {
        updateGlowHero()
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

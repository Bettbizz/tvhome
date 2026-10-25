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
    val mediaType: String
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
 * Small image loader for a low-RAM TV: 2 download threads max, 24 MB bitmap cache,
 * images decoded at reduced size in RGB_565 (half the memory of the default).
 * keepOld = keep the previous picture until the new one is ready, then fade it in (used for the full-screen backdrop).
 */
internal object ImageLoader {
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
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
        val circle = style == STYLE_CIRCLE
        val tileW = if (circle) 100 else 252
        val tileH = if (circle) 100 else 142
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
    private lateinit var resumeBox: LinearLayout
    private lateinit var resumeIcon: ImageView
    private lateinit var resumeTitle: TextView
    private lateinit var resumeAppLabel: TextView
    private lateinit var appsRow: RecyclerView
    private lateinit var topPicksRow: RecyclerView
    private lateinit var inputsRow: RecyclerView
    private lateinit var inputsLabel: TextView
    private lateinit var favoritesRow: RecyclerView

    private val favoritesAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private val topPicksAdapter by lazy { TileAdapter(this, STYLE_CARD) }
    private val appsAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private val inputsAdapter by lazy { TileAdapter(this, STYLE_CIRCLE) }
    private var apps: List<AppItem> = emptyList()
    private var trendingMovies: List<TmdbItem> = emptyList()

    private var currentHeroIndex = 0
    private val heroHandler = Handler(Looper.getMainLooper())
    private lateinit var heroRunnable: Runnable
    private val previewHandler = Handler(Looper.getMainLooper())
    private var previewRunnable: Runnable? = null

    // Backdrop changes every 12 seconds, and holds still while you are on the Watch button, the resume box or the trending row
    private val heroIntervalMs = 12000L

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

        val profileAvatar = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#3B82F6"))
            roundClip(this, 0.5f)
            isFocusable = true
            isClickable = true
            setOnClickListener { showProfileMenu() }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.15f else 1f).scaleY(if (hasFocus) 1.15f else 1f).setDuration(120).start()
            }
        }
        navBar.addView(profileAvatar, LinearLayout.LayoutParams(dpPx(36), dpPx(36)))

        val navTabs = listOf("Search", "Home", "Live", "Apps")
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
                        "Live" -> openTarget("live", "Live")
                        "Apps" -> scroll.smoothScrollTo(0, appsRow.top)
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
            setOnClickListener { openTarget("movies", "Movies") }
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

        val heroTextLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroKicker)
            addView(heroTitle)
            addView(heroDesc)
            val bp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            bp.topMargin = dpPx(16)
            addView(watchButton, bp)
        }

        // "Continue watching" card: app icon + app name, on the right of the hero text
        resumeIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(resumeIcon, 0.22f)
        resumeAppLabel = TextView(this).apply {
            text = "CONTINUE WATCHING"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
        }
        resumeTitle = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val resumeTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(resumeAppLabel)
            addView(resumeTitle)
        }

        resumeBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(14), dpPx(10), dpPx(14), dpPx(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(14).toFloat()
                setColor(Color.parseColor("#CC1E2433"))
                setStroke(dpPx(2), Color.parseColor("#3B82F6"))
            }
            visibility = View.GONE
            addView(resumeIcon, LinearLayout.LayoutParams(dpPx(44), dpPx(44)))
            val tp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            tp.leftMargin = dpPx(12)
            addView(resumeTexts, tp)
            layoutParams = LinearLayout.LayoutParams(dpPx(250), dpPx(72))

            isFocusable = true
            isClickable = true
            setOnFocusChangeListener { v, hasFocus ->
                val bg = v.background as? GradientDrawable
                bg?.setStroke(
                    dpPx(if (hasFocus) 3 else 2),
                    Color.parseColor(if (hasFocus) "#FFFFFF" else "#3B82F6")
                )
            }
        }

        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            clipChildren = false
            setPadding(sidePad(), 0, sidePad(), 0)
            addView(heroTextLayout, LinearLayout.LayoutParams(dpPx(640), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(resumeBox)
        }
        contentContainer.addView(heroRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // --- 3. CONTENT ROWS ---
        topPicksRow = makeRow(topPicksAdapter)
        favoritesRow = makeRow(favoritesAdapter)
        appsRow = makeRow(appsAdapter)
        inputsLabel = sectionLabel("Inputs & Sources")
        inputsRow = makeRow(inputsAdapter)

        val hint = TextView(this).apply {
            text = "Hold OK on an app to add or remove it from Favorites  •  Hold OK on Live or Watch now to choose which app they open"
            setTextColor(Color.parseColor("#66FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(sidePad(), dpPx(8), sidePad(), 0)
        }

        contentContainer.addView(
            sectionLabel("Trending Movies & TV"),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpPx(32)
            }
        )
        contentContainer.addView(topPicksRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(184)))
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
        fetchTmdbTrending()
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
        // The slideshow only runs while the launcher is on screen
        userInteracted = false
        heroHandler.removeCallbacks(heroRunnable)
        heroHandler.postDelayed(heroRunnable, heroIntervalMs)
    }

    override fun onResume() {
        super.onResume()
        TvSystem.clearBootToTv(this)
        refreshResumeBox()
    }

    override fun onStop() {
        super.onStop()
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
            actions.add { openTarget("movies", "Movies") }
        }
        labels.add("Open the Movies app to search there")
        actions.add { openTarget("movies", "Movies") }
        AlertDialog.Builder(this)
            .setTitle("Results for \"${raw.trim()}\"")
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun showProfileMenu() {
        val items = arrayOf(
            "Choose the Movies app",
            "Choose the Live app",
            "Clear Continue Watching",
            "Clear Favorites",
            "Accounts & sign-in",
            "TV settings",
            if (TvSystem.arcAutoEnabled(this)) "Home theatre sound: Auto (ARC) - turn off" else "Home theatre sound: Off - turn on Auto (ARC)"
        )
        AlertDialog.Builder(this)
            .setTitle("Bizzfy TV")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickTarget("movies", "Choose the app for Movies")
                    1 -> pickTarget("live", "Choose the app for Live")
                    2 -> {
                        prefs().edit().remove("last_media_pkg").remove("last_media_time").apply()
                        refreshResumeBox()
                        Toast.makeText(this, "Continue Watching cleared", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        prefs().edit().remove("favs").apply()
                        rebuildAppsRow()
                        Toast.makeText(this, "Favorites cleared", Toast.LENGTH_SHORT).show()
                    }
                    4 -> try { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) } catch (_: Exception) {
                        Toast.makeText(this, "Can't open Accounts on this TV", Toast.LENGTH_SHORT).show()
                    }
                    5 -> try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
                    6 -> {
                        val on = !TvSystem.arcAutoEnabled(this)
                        TvSystem.setArcAuto(this, on)
                        Toast.makeText(
                            this,
                            if (on) "Sound will switch back to the home theatre whenever it is on" else "Automatic home theatre sound is off",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    // ---------- Hero backdrop slideshow ----------

    // The launcher gives the Watch button focus when it opens, so only pause once you have pressed a remote key
    private var userInteracted = false

    // ---------- Source and Menu buttons -> our floating panels ----------
    // The Source key arrives as key code 2001. The firmware's own overlays (HotkeyService in com.hikeen.tvsettings)
    // are full-height native panels, so the launcher shows its own cards and only uses the firmware for the actions.
    private val keySourceButton = 2001
    private lateinit var panel: OverlayPanel

    /** The firmware's hotkey overlays: 2001 source list, 2000 picture mode, 2003 sound mode, 223 sleep timer. */
    private fun showTvHotkey(keyCode: Int) {
        try {
            val intent = Intent().apply {
                setClassName("com.hikeen.tvsettings", "com.hikeen.tvsettings.menu.HotkeyService")
                putExtra("keyevent_keycode", keyCode)
                putExtra("keyevent_keystate", 1)
            }
            startService(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not open that TV setting: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSourceList() = showTvHotkey(keySourceButton)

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
                    panel.focus(i)
                }
            }
        }
    }

    private fun showMenuPanel() {
        val items = listOf(
            OverlayPanel.Item("◐", "Picture mode", "Standard, vivid, soft…") { showTvHotkey(2000) },
            OverlayPanel.Item("♪", "Sound mode", "Standard, music, movie…") { showTvHotkey(2003) },
            OverlayPanel.Item("🔊", "Sound output", "…") { toggleSoundOutput() },
            OverlayPanel.Item("☾", "Sleep timer") { showTvHotkey(223) },
            OverlayPanel.Item("☰", "Picture & sound settings", "Brightness, contrast, balance…") { openTvMenu() },
            OverlayPanel.Item("⚙", "All settings", "Network, apps, system") {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
            }
        )
        panel.show("menu", "Menu", items)
        TvSystem.soundOnHomeTheatre(this) { ht ->
            runOnUiThread {
                if (panel.isShowingKind("menu")) {
                    panel.setDetail(2, when (ht) { true -> "Home theatre"; false -> "TV speakers"; else -> null })
                }
            }
        }
    }

    private fun toggleSoundOutput() {
        TvSystem.soundOnHomeTheatre(this) { ht ->
            val toHomeTheatre = ht != true
            TvSystem.setSoundOnHomeTheatre(this, toHomeTheatre) { htOn ->
                runOnUiThread {
                    val msg = when {
                        !toHomeTheatre -> "Sound: TV speakers"
                        htOn -> "Sound: home theatre"
                        else -> "Home theatre is off. Sound will move to it when it is switched on."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** The TV's full Picture / Sound / Lock / Settings menu (it can only open at its top level). */
    private fun openTvMenu() {
        try {
            startActivity(
                Intent().setClassName("com.hikeen.tvsettings", "com.hikeen.tvsettings.menu.SettingsActivity")
                    .putExtra("keyevent_keycode", KeyEvent.KEYCODE_MENU)
            )
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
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
        userInteracted && (watchButton.hasFocus() || resumeBox.hasFocus() || topPicksRow.hasFocus())

    private fun initHeroCycler() {
        heroRunnable = object : Runnable {
            override fun run() {
                if (trendingMovies.isNotEmpty() && !heroPaused()) {
                    currentHeroIndex = (currentHeroIndex + 1) % trendingMovies.size
                    updateHeroBanner(trendingMovies[currentHeroIndex])
                }
                heroHandler.postDelayed(this, heroIntervalMs)
            }
        }
    }

    private fun updateHeroBanner(movie: TmdbItem) {
        heroTitle.text = movie.title
        heroDesc.text = movie.overview
        heroKicker.text = "TRENDING ${movie.mediaType.uppercase()}"
        if (movie.backdropUrl.isNotEmpty()) {
            heroBackdropImage.loadUrl(movie.backdropUrl, 1280, true)
        }
    }

    /** Called when a trending card gets focus: show it as the backdrop (after a short pause so fast scrolling stays smooth). */
    private fun previewHero(index: Int) {
        val old = previewRunnable
        if (old != null) previewHandler.removeCallbacks(old)
        val r = Runnable {
            if (index >= 0 && index < trendingMovies.size) {
                currentHeroIndex = index
                updateHeroBanner(trendingMovies[index])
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

    private fun rebuildAppsRow() {
        appsAdapter.tiles = apps.map { app ->
            Tile(app.label, app.icon, null, null, { launch(app) }, { toggleFavorite(app) })
        }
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
        try {
            prefs().edit().putString("last", item.key).apply()
            recordMedia(item.component.packageName)
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(item.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(intent)
        } catch (_: Exception) {}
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

    // ---------- Configurable shortcuts (Movies / Live) ----------

    private fun targetPkg(slot: String): String =
        prefs().getString("target_$slot", null) ?: defaultTargets[slot] ?: ""

    private fun openTarget(slot: String, name: String) {
        val pkg = targetPkg(slot)
        val intent = if (pkg.isEmpty()) null else packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            Toast.makeText(this, "$name app not found. Please choose one.", Toast.LENGTH_SHORT).show()
            pickTarget(slot, "Choose the app for $name")
            return
        }
        recordMedia(pkg)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Can't open $name", Toast.LENGTH_SHORT).show()
        }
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

    // ---------- Continue watching ----------

    private fun mediaPackages(): Set<String> {
        val s = HashSet<String>(defaultMediaPackages)
        s.add(targetPkg("movies"))
        s.add(targetPkg("live"))
        s.remove("")
        return s
    }

    /** Remember the last media app opened from this launcher. */
    private fun recordMedia(pkg: String) {
        if (pkg in mediaPackages()) {
            prefs().edit()
                .putString("last_media_pkg", pkg)
                .putLong("last_media_time", System.currentTimeMillis())
                .apply()
        }
    }

    /**
     * Optional, more accurate source: Android's usage log (also sees apps opened some other way).
     * It only works after you allow it once with adb (see the instructions); otherwise it returns nothing.
     */
    @Suppress("DEPRECATION")
    private fun lastForegroundMedia(media: Set<String>): Pair<String, Long>? {
        try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
            val end = System.currentTimeMillis()
            val events = usm.queryEvents(end - 12L * 60L * 60L * 1000L, end) ?: return null
            val e = UsageEvents.Event()
            var pkg: String? = null
            var time = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && e.packageName in media) {
                    pkg = e.packageName
                    time = e.timeStamp
                }
            }
            return if (pkg != null) Pair(pkg, time) else null
        } catch (_: Exception) {
            return null
        }
    }

    private fun refreshResumeBox() {
        try {
            val media = mediaPackages()
            var bestPkg: String? = prefs().getString("last_media_pkg", null)
            var bestTime = prefs().getLong("last_media_time", 0L)
            val usage = lastForegroundMedia(media)
            if (usage != null && usage.second > bestTime) {
                bestPkg = usage.first
                bestTime = usage.second
            }
            val pkg = bestPkg
            if (pkg == null || packageManager.getLaunchIntentForPackage(pkg) == null) {
                resumeBox.visibility = View.GONE
                return
            }
            val label = try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) {
                pkg
            }
            try {
                resumeIcon.setImageDrawable(packageManager.getApplicationIcon(pkg))
            } catch (_: Exception) {
            }
            resumeAppLabel.text = "CONTINUE WATCHING"
            resumeTitle.text = label
            resumeBox.setOnClickListener {
                recordMedia(pkg)
                try {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) startActivity(intent)
                } catch (_: Exception) {
                }
            }
            resumeBox.visibility = View.VISIBLE
        } catch (_: Exception) {
        }
    }

    // ---------- TMDB ----------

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
                        trendingMovies = list
                        updateHeroAndShelves()
                    }
                } else {
                    runOnUiThread { heroDesc.text = "Couldn't load trending titles (error $code)." }
                }
                conn.disconnect()
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread { heroDesc.text = "Couldn't load trending titles. Check the TV's internet connection." }
            }
        }.start()
    }

    private fun updateHeroAndShelves() {
        if (trendingMovies.isNotEmpty()) {
            currentHeroIndex = 0
            updateHeroBanner(trendingMovies[0])

            topPicksAdapter.tiles = trendingMovies.mapIndexed { index, movie ->
                Tile(
                    label = movie.title,
                    iconDrawable = null,
                    imageUrl = movie.tileUrl.ifEmpty { null },
                    glyph = if (movie.tileUrl.isEmpty()) movie.title.take(2).uppercase() else null,
                    onClick = { openTarget("movies", "Movies") },
                    onFocused = { previewHero(index) }
                )
            }
            topPicksAdapter.notifyDataSetChanged()
        }
    }
}
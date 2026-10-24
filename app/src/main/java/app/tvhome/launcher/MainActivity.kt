package app.tvhome.launcher

import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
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
import java.util.Calendar
import javax.net.ssl.HttpsURLConnection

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
    val posterUrl: String,
    val mediaType: String
)

internal class Tile(
    val label: String,
    val iconDrawable: Drawable?,
    val imageUrl: String?,
    val glyph: String?,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null
)

internal class VH(
    val root: LinearLayout,
    val icon: ImageView,
    val glyph: TextView,
    val label: TextView
) : RecyclerView.ViewHolder(root)

internal fun Context.dpPx(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

internal fun roundClip(v: View, fraction: Float) {
    v.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, view.width * fraction)
        }
    }
    v.clipToOutline = true
}

internal fun ImageView.loadUrl(url: String) {
    if (url.isEmpty()) return
    tag = url
    setImageDrawable(null)
    Thread {
        try {
            val bmp = BitmapFactory.decodeStream(URL(url).openStream())
            post {
                if (tag == url && bmp != null) {
                    setImageBitmap(bmp)
                }
            }
        } catch (_: Exception) {}
    }.start()
}

internal class TileAdapter(private val ctx: Context, private val isCircleRow: Boolean = false) : RecyclerView.Adapter<VH>() {
    var tiles: List<Tile> = emptyList()

    override fun getItemCount(): Int = tiles.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val icon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        if (isCircleRow) {
            roundClip(icon, 0.5f)
        } else {
            icon.clipToOutline = false
        }

        val glyph = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        val cardContent = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = if (isCircleRow) ctx.dpPx(36).toFloat() else 0f
                setColor(Color.parseColor("#202433"))
            }
        }
        
        val width = if (isCircleRow) 90 else 110
        val height = if (isCircleRow) 90 else 165
        val imgWidth = if (isCircleRow) 72 else 110
        val imgHeight = if (isCircleRow) 72 else 165

        cardContent.addView(icon, FrameLayout.LayoutParams(ctx.dpPx(imgWidth), ctx.dpPx(imgHeight), Gravity.CENTER))
        cardContent.addView(
            glyph,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val label = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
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
                ctx.dpPx(width), 
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = ctx.dpPx(12)
            }
        }

        val cardParams = LinearLayout.LayoutParams(ctx.dpPx(width), ctx.dpPx(height))
        root.addView(cardContent, cardParams)

        val labelParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dpPx(4)
        }
        root.addView(label, labelParams)

        root.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.1f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.translationZ = if (hasFocus) 16f else 0f
            
            cardContent.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = if (isCircleRow) ctx.dpPx(36).toFloat() else 0f
                setColor(Color.parseColor(if (hasFocus) "#3A4158" else "#202433"))
                setStroke(if (hasFocus) ctx.dpPx(3) else 0, Color.WHITE)
            }
            label.setTextColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#B3FFFFFF"))
        }
        return VH(root, icon, glyph, label)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = tiles[position]
        if (t.imageUrl != null) {
            holder.icon.visibility = View.VISIBLE
            holder.icon.loadUrl(t.imageUrl)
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
    private lateinit var heroCardBg: FrameLayout
    private lateinit var heroBackdropImage: ImageView
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroDesc: TextView
    private lateinit var resumeBox: LinearLayout
    private lateinit var resumeTitle: TextView
    private lateinit var resumeAppLabel: TextView
    private lateinit var appsRow: RecyclerView
    private lateinit var topPicksRow: RecyclerView
    private lateinit var inputsRow: RecyclerView
    private lateinit var inputsLabel: TextView

    private val topPicksAdapter by lazy { TileAdapter(this, false) }
    private val appsAdapter by lazy { TileAdapter(this, true) }
    private val inputsAdapter by lazy { TileAdapter(this, false) }
    private var apps: List<AppItem> = emptyList()
    private var trendingMovies: List<TmdbItem> = emptyList()
    
    private var currentHeroIndex = 0
    private val heroHandler = Handler(Looper.getMainLooper())
    private lateinit var heroRunnable: Runnable

    private val TMDB_API_KEY = "270da47d83169f9835203d575c1a7d75"

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)
    private fun pinnedSet(): Set<String> = prefs().getStringSet("pins", emptySet()) ?: emptySet()

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#DEFFFFFF"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dpPx(16), 0, dpPx(8))
    }

    private fun makeRow(a: TileAdapter): RecyclerView = RecyclerView(this).apply {
        layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
        this.adapter = a
        clipToPadding = false
        clipChildren = false
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0D14"))
        }

        val contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(dpPx(48), dpPx(24), dpPx(48), dpPx(48))
        }

        // --- 1. TOP NAVIGATION BAR ---
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dpPx(16))
        }

        val profileAvatar = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#3B82F6"))
            roundClip(this, 0.5f)
            isFocusable = true
            isClickable = true
            setOnClickListener { Toast.makeText(this@MainActivity, "Profiles & Accounts", Toast.LENGTH_SHORT).show() }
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
                    setColor(Color.parseColor(if (index == 1) "#FFFFFF" else "#1F2430"))
                }
                setOnClickListener {
                    when (tab) {
                        "Search" -> Toast.makeText(this@MainActivity, "Opening Search...", Toast.LENGTH_SHORT).show()
                        "Home" -> { scroll.smoothScrollTo(0, 0); heroCardBg.requestFocus() }
                        "Live" -> {
                            val intent = packageManager.getLaunchIntentForPackage("com.world.youcinetv")
                            try { if (intent != null) startActivity(intent) else Toast.makeText(this@MainActivity, "YouCine not found", Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
                        }
                        "Apps" -> scroll.smoothScrollTo(0, appsRow.top)
                    }
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().scaleX(if (hasFocus) 1.08f else 1f).scaleY(if (hasFocus) 1.08f else 1f).setDuration(120).start()
                    val bg = background as? GradientDrawable
                    bg?.setColor(Color.parseColor(if (hasFocus) "#3A4158" else if (index == 1) "#FFFFFF" else "#1F2430"))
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
            setPadding(dpPx(8), dpPx(4), dpPx(8), dpPx(4))
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.15f else 1f).scaleY(if (hasFocus) 1.15f else 1f).setDuration(120).start()
            }
        }
        navBar.addView(settingsIcon)

        val clock = TextClock(this).apply {
            setFormat12Hour("h:mm")
            setFormat24Hour("HH:mm")
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpPx(16), 0, dpPx(12), 0)
        }
        val brandLabel = TextView(this).apply {
            text = "Google TV"
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        navBar.addView(clock)
        navBar.addView(brandLabel)

        contentContainer.addView(navBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))


        // --- 2. CINEMATIC HERO BANNER & RESUME BOX ---
        heroBackdropImage = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }

        heroKicker = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
        }
        heroTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        heroDesc = TextView(this).apply {
            text = "Loading latest entertainment releases..."
            setTextColor(Color.parseColor("#DDFFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        val heroTextLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroKicker)
            addView(heroTitle)
            addView(heroDesc)
            val p = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            p.leftMargin = dpPx(20)
            layoutParams = p
        }

        // Left Side PiP-style "Resume Playing" Floating Card inside Hero Banner
        resumeAppLabel = TextView(this).apply {
            text = "RESUME"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
        }
        resumeTitle = TextView(this).apply {
            text = "No Active Media"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        resumeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(14), dpPx(10), dpPx(14), dpPx(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(8).toFloat()
                setColor(Color.parseColor("#CC1E2433"))
                setStroke(dpPx(2), Color.parseColor("#3B82F6"))
            }
            visibility = View.GONE // Hidden by default until active media is found
            addView(resumeAppLabel)
            addView(resumeTitle)
            val p = LinearLayout.LayoutParams(dpPx(200), dpPx(70))
            layoutParams = p
            
            isFocusable = true
            isClickable = true
            setOnClickListener {
                val lastPkg = prefs().getString("last_active_media_pkg", "") ?: ""
                if (lastPkg.isNotEmpty()) {
                    try {
                        val intent = packageManager.getLaunchIntentForPackage(lastPkg)
                        if (intent != null) startActivity(intent)
                    } catch (_: Exception) {}
                }
            }
        }

        val heroInnerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(32), dpPx(24), dpPx(32), dpPx(24))
            addView(resumeBox)
            addView(heroTextLayout)
        }

        heroCardBg = FrameLayout(this).apply {
            isFocusable = true
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 0f
                setColor(Color.parseColor("#0A0D14"))
            }
            setOnClickListener {
                openMovieBox(heroTitle.text.toString())
            }
        }

        val fadeOverlay = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#300A0D14"), Color.parseColor("#990A0D14"), Color.parseColor("#FF0A0D14"))
            )
        }

        heroCardBg.addView(heroBackdropImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        heroCardBg.addView(fadeOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        heroCardBg.addView(heroInnerRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        heroCardBg.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.02f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
        }

        contentContainer.addView(heroCardBg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(310)).apply { topMargin = dpPx(8) })


        // --- 3. CONTENT ROWS ---
        topPicksRow = makeRow(topPicksAdapter)
        appsRow = makeRow(appsAdapter)
        inputsLabel = sectionLabel("Inputs & Sources")
        inputsRow = makeRow(inputsAdapter)

        contentContainer.addView(sectionLabel("Trending Movies & TV"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(topPicksRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(195)))
        contentContainer.addView(sectionLabel("Your apps"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(appsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(130)))
        contentContainer.addView(inputsLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(inputsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(130)))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(contentContainer)
        }

        rootLayout.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(rootLayout)

        loadApps(true)
        fetchTmdbTrending()
        startHeroCycler()
    }

    override fun onResume() {
        super.onResume()
        checkRecentMediaApp()
    }

    private fun checkRecentMediaApp() {
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = am.getRunningTasks(3)
            val mediaPackages = mapOf(
                "com.community.mbox.tv" to "MovieBoxTV",
                "com.world.youcinetv" to "YouCine",
                "io.gh.reisxd.tizentube.cobalt" to "TizenTube",
                "com.playfy.tv" to "Playfy TV"
            )

            for (task in tasks) {
                val pkg = task.topActivity?.packageName ?: continue
                if (pkg in mediaPackages) {
                    val appName = mediaPackages[pkg]!!
                    prefs().edit().putString("last_active_media_pkg", pkg).apply()
                    
                    resumeAppLabel.text = "CONTINUE WATCHING • $appName"
                    resumeTitle.text = "Tap to Resume Stream"
                    resumeBox.visibility = View.VISIBLE
                    return
                }
            }
        } catch (_: Exception) {}
    }

    private fun startHeroCycler() {
        heroRunnable = object : Runnable {
            override fun run() {
                if (trendingMovies.isNotEmpty()) {
                    currentHeroIndex = (currentHeroIndex + 1) % trendingMovies.size
                    updateHeroBanner(trendingMovies[currentHeroIndex])
                }
                heroHandler.postDelayed(this, 6000)
            }
        }
        heroHandler.postDelayed(heroRunnable, 6000)
    }

    private fun updateHeroBanner(movie: TmdbItem) {
        heroTitle.text = movie.title
        heroDesc.text = movie.overview
        heroKicker.text = "TRENDING ${movie.mediaType.uppercase()} • WATCH NOW"
        if (movie.backdropUrl.isNotEmpty()) {
            heroBackdropImage.loadUrl(movie.backdropUrl)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        heroHandler.removeCallbacks(heroRunnable)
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
    }

    override fun onStop() {
        super.onStop()
        if (receiverRegistered) {
            try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        scroll.smoothScrollTo(0, 0)
        checkRecentMediaApp()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {}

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
            val pinned = pinnedSet()
            val sorted = found.sortedWith(
                compareBy<AppItem>({ it.key !in pinned }, { it.label.lowercase() })
            )
            runOnUiThread {
                apps = sorted
                rebuildAppsRow()
                if (focus) {
                    scroll.postDelayed({ heroCardBg.requestFocus() }, 150)
                }
            }
        }.start()
    }

    private fun fetchTmdbTrending() {
        Thread {
            try {
                val url = URL("https://api.themoviedb.org/3/trending/all/week?api_key=$TMDB_API_KEY")
                val conn = url.openConnection() as HttpsURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.requestMethod = "GET"
                
                if (conn.responseCode == 200) {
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
                        val posterUrl = if (posterPath.isNotEmpty()) "https://image.tmdb.org/t/p/w300$posterPath" else ""

                        list.add(TmdbItem(title, overview, backdropUrl, posterUrl, mediaType))
                    }

                    runOnUiThread {
                        trendingMovies = list
                        updateHeroAndShelves()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }.start()
    }

    private fun rebuildAppsRow() {
        appsAdapter.tiles = apps.map { app ->
            Tile(app.label, app.icon, null, null, { launch(app) }, { togglePin(app) })
        }
        appsAdapter.notifyDataSetChanged()

        val inputs = queryInputs()
        inputsAdapter.tiles = inputs
        inputsAdapter.notifyDataSetChanged()
        inputsLabel.visibility = if (inputs.isEmpty()) View.GONE else View.VISIBLE
        inputsRow.visibility = if (inputs.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateHeroAndShelves() {
        if (trendingMovies.isNotEmpty()) {
            currentHeroIndex = 0
            updateHeroBanner(trendingMovies[0])

            topPicksAdapter.tiles = trendingMovies.map { movie ->
                Tile(
                    label = movie.title,
                    iconDrawable = null,
                    imageUrl = movie.posterUrl.ifEmpty { null },
                    glyph = if (movie.posterUrl.isEmpty()) movie.title.take(2).uppercase() else null,
                    onClick = {
                        openMovieBox(movie.title)
                    }
                )
            }
            topPicksAdapter.notifyDataSetChanged()
        }
    }

    private fun openMovieBox(movieTitle: String) {
        val intent = packageManager.getLaunchIntentForPackage("com.community.mbox.tv")
        try {
            if (intent != null) startActivity(intent) else Toast.makeText(this, "MovieBoxTV not found", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    private fun queryInputs(): List<Tile> {
        val out = ArrayList<Tile>()
        try {
            val tim = getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return out
            for (info in tim.tvInputList) {
                if (!info.isPassthroughInput) continue
                val name = (info.loadCustomLabel(this) ?: info.loadLabel(this))?.toString() ?: info.id
                val id = info.id
                out.add(Tile(name, null, null, name.take(3).uppercase(), { openInput(id, name) }))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun openInput(inputId: String, name: String) {
        try {
            val uri = TvContract.buildChannelUriForPassthroughInput(inputId)
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    private fun launch(item: AppItem) {
        try {
            prefs().edit().putString("last", item.key).apply()
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(item.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun togglePin(item: AppItem) {
        val pins = HashSet<String>(pinnedSet())
        val nowPinned = if (pins.remove(item.key)) false else pins.add(item.key)
        prefs().edit().putStringSet("pins", pins).apply()
        Toast.makeText(this, if (nowPinned) "${item.label} pinned" else "${item.label} unpinned", Toast.LENGTH_SHORT).show()
        loadApps(false)
    }
}
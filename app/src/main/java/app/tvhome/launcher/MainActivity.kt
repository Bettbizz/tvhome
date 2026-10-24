package app.tvhome.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.os.Bundle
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
    val mediaType: String
)

internal class Tile(
    val label: String,
    val icon: Drawable?,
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
            roundClip(icon, 0.15f)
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
                cornerRadius = if (isCircleRow) ctx.dpPx(36).toFloat() else ctx.dpPx(12).toFloat()
                setColor(Color.parseColor("#202433"))
            }
        }
        
        val size = if (isCircleRow) 72 else 140
        val imgSize = if (isCircleRow) 72 else 120
        cardContent.addView(icon, FrameLayout.LayoutParams(ctx.dpPx(imgSize), ctx.dpPx(imgSize), Gravity.CENTER))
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
                ctx.dpPx(if (isCircleRow) 90 else 160), 
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = ctx.dpPx(14)
            }
        }

        val cardParams = LinearLayout.LayoutParams(ctx.dpPx(size), ctx.dpPx(size))
        root.addView(cardContent, cardParams)

        val labelParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = ctx.dpPx(6)
        }
        root.addView(label, labelParams)

        root.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.12f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.translationZ = if (hasFocus) 16f else 0f
            
            cardContent.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = if (isCircleRow) ctx.dpPx(36).toFloat() else ctx.dpPx(12).toFloat()
                setColor(Color.parseColor(if (hasFocus) "#3A4158" else "#202433"))
                setStroke(if (hasFocus) ctx.dpPx(3) else 0, Color.WHITE)
            }
            label.setTextColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#B3FFFFFF"))
        }
        return VH(root, icon, glyph, label)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = tiles[position]
        if (t.icon != null) {
            holder.icon.visibility = View.VISIBLE
            holder.icon.setImageDrawable(t.icon)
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
            if (lc != null) {
                lc()
                true
            } else {
                false
            }
        }
    }
}

class MainActivity : Activity() {

    private lateinit var scroll: ScrollView
    private lateinit var heroCardBg: FrameLayout
    private lateinit var heroIcon: ImageView
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroDesc: TextView
    private lateinit var appsRow: RecyclerView
    private lateinit var topPicksRow: RecyclerView
    private lateinit var inputsRow: RecyclerView
    private lateinit var inputsLabel: TextView

    private val topPicksAdapter by lazy { TileAdapter(this, false) }
    private val appsAdapter by lazy { TileAdapter(this, true) }
    private val inputsAdapter by lazy { TileAdapter(this, false) }
    private var apps: List<AppItem> = emptyList()
    private var trendingMovies: List<TmdbItem> = emptyList()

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

        // --- 1. TOP NAVIGATION BAR ---
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(48), dpPx(24), dpPx(48), 0)
        }

        val profileAvatar = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#3B82F6"))
            roundClip(this, 0.5f)
            isFocusable = true
            isClickable = true
            setOnClickListener { Toast.makeText(this@MainActivity, "Profiles & Accounts", Toast.LENGTH_SHORT).show() }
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
                        "Live" -> Toast.makeText(this@MainActivity, "Opening Live Channels...", Toast.LENGTH_SHORT).show()
                        "Apps" -> scroll.smoothScrollTo(0, appsRow.top)
                    }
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding(dpPx(8), dpPx(4), dpPx(8), dpPx(4))
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (e: Exception) {}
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


        // --- 2. CINEMATIC HERO BANNER ---
        heroIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(heroIcon, 0.15f)

        heroKicker = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
        }
        heroTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        heroDesc = TextView(this).apply {
            text = "Loading latest entertainment releases..."
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        val heroTextLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroKicker)
            addView(heroTitle)
            addView(heroDesc)
        }

        heroCardBg = FrameLayout(this).apply {
            setPadding(dpPx(32), dpPx(24), dpPx(32), dpPx(24))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#CC0F1420"), Color.parseColor("#440F1420"))
            ).apply { cornerRadius = dpPx(16).toFloat() }
            isFocusable = true
            isClickable = true
        }
        
        val heroInnerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(heroIcon, LinearLayout.LayoutParams(dpPx(110), dpPx(70)))
            val tParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dpPx(24) }
            addView(heroTextLayout, tParams)
        }
        heroCardBg.addView(heroInnerRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        heroCardBg.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.02f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
        }


        // --- 3. CONTENT ROWS ---
        topPicksRow = makeRow(topPicksAdapter)
        appsRow = makeRow(appsAdapter)
        inputsLabel = sectionLabel("Inputs & Sources")
        inputsRow = makeRow(inputsAdapter)

        val contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(dpPx(48), dpPx(20), dpPx(48), dpPx(48))
            
            addView(heroCardBg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(140)).apply { topMargin = dpPx(16) })
            addView(sectionLabel("Trending Movies & TV"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(topPicksRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(120)))
            addView(sectionLabel("Your apps"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(appsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(110)))
            addView(inputsLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(inputsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(120)))
        }

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, dpPx(70), 0, 0)
            addView(contentContainer)
        }

        rootLayout.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootLayout.addView(navBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(70)))

        setContentView(rootLayout)
        
        loadApps(true)
        fetchTmdbTrending()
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
                conn.requestMethod = "GET"
                val responseString = conn.inputStream.bufferedReader().use { it.readText() }
                
                val json = JSONObject(responseString)
                val results = json.getJSONArray("results")
                val list = ArrayList<TmdbItem>()

                for (i in 0 until results.length()) {
                    val item = results.getJSONObject(i)
                    val title = item.optString("title").ifEmpty { item.optString("name", "Unknown Title") }
                    val overview = item.optString("overview", "")
                    val backdropPath = item.optString("backdrop_path", "")
                    val mediaType = item.optString("media_type", "movie")
                    val backdropUrl = if (backdropPath.isNotEmpty()) "https://image.tmdb.org/t/p/w500$backdropPath" else ""

                    list.add(TmdbItem(title, overview, backdropUrl, mediaType))
                }

                runOnUiThread {
                    trendingMovies = list
                    updateHeroAndShelves()
                }
            } catch (e: Exception) {
                // Handle offline or bad request gracefully
            }
        }.start()
    }

    private fun rebuildAppsRow() {
        appsAdapter.tiles = apps.map { app ->
            Tile(app.label, app.icon, null, { launch(app) }, { togglePin(app) })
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
            val featured = trendingMovies[0]
            heroTitle.text = featured.title
            heroDesc.text = featured.overview
            heroKicker.text = "TRENDING ${featured.mediaType.uppercase()} • WATCH NOW"

            // Populate Top Picks Shelf with TMDB items
            topPicksAdapter.tiles = trendingMovies.map { movie ->
                Tile(
                    label = movie.title,
                    icon = null,
                    glyph = movie.title.take(2).uppercase(),
                    onClick = {
                        Toast.makeText(this, "Selected: ${movie.title}", Toast.LENGTH_SHORT).show()
                    }
                )
            }
            topPicksAdapter.notifyDataSetChanged()
        }
    }

    private fun queryInputs(): List<Tile> {
        val out = ArrayList<Tile>()
        try {
            val tim = getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return out
            for (info in tim.tvInputList) {
                if (!info.isPassthroughInput) continue
                val name = (info.loadCustomLabel(this) ?: info.loadLabel(this))?.toString() ?: info.id
                val id = info.id
                out.add(Tile(name, null, name.take(3).uppercase(), { openInput(id, name) }))
            }
        } catch (e: Exception) {}
        return out
    }

    private fun openInput(inputId: String, name: String) {
        try {
            val uri = TvContract.buildChannelUriForPassthroughInput(inputId)
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Can't switch to $name", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launch(item: AppItem) {
        try {
            prefs().edit().putString("last", item.key).apply()
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(item.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Can't open ${item.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePin(item: AppItem) {
        val pins = HashSet<String>(pinnedSet())
        val nowPinned = if (pins.remove(item.key)) false else pins.add(item.key)
        prefs().edit().putStringSet("pins", pins).apply()
        Toast.makeText(this, if (nowPinned) "${item.label} pinned" else "${item.label} unpinned", Toast.LENGTH_SHORT).show()
        loadApps(false)
    }
}
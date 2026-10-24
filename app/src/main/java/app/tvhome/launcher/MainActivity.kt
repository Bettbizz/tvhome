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
import android.graphics.drawable.LayerDrawable
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.os.Bundle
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
import java.util.Calendar

internal data class AppItem(
    val label: String,
    val component: ComponentName,
    val icon: Drawable
) {
    val key: String get() = component.flattenToString()
}

/** One tile in a row: an app (icon) or an input (text glyph). */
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

/**
 * "Liquid glass" without any real blur (cheap on a weak GPU):
 * a translucent diagonal gradient, a thin bright rim, and a soft shine across the top half.
 */
internal fun glass(ctx: Context, radiusDp: Int, heightDp: Int, bright: Boolean, tint: Boolean = false): Drawable {
    val r = ctx.dpPx(radiusDp).toFloat()
    val c1: String
    val c2: String
    if (tint) {
        c1 = if (bright) "#AA7C6BFF" else "#667C6BFF"
        c2 = if (bright) "#55FF6FB5" else "#22FF6FB5"
    } else {
        c1 = if (bright) "#88FFFFFF" else "#44FFFFFF"
        c2 = if (bright) "#44FFFFFF" else "#14FFFFFF"
    }
    val base = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.parseColor(c1), Color.parseColor(c2))
    ).apply {
        cornerRadius = r
        setStroke(
            ctx.dpPx(if (bright) 3 else 1),
            Color.parseColor(if (bright) "#EEFFFFFF" else "#55FFFFFF")
        )
    }
    val shine = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor("#55FFFFFF"), Color.parseColor("#00FFFFFF"))
    ).apply { cornerRadius = r }
    val layers = LayerDrawable(arrayOf<Drawable>(base, shine))
    layers.setLayerInset(1, ctx.dpPx(3), ctx.dpPx(3), ctx.dpPx(3), ctx.dpPx(heightDp / 2))
    return layers
}

internal class TileAdapter(private val ctx: Context) : RecyclerView.Adapter<VH>() {
    var tiles: List<Tile> = emptyList()

    override fun getItemCount(): Int = tiles.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val icon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        roundClip(icon, 0.225f)

        val glyph = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        val glassBox = FrameLayout(ctx)
        glassBox.background = glass(ctx, 30, 120, false)
        glassBox.addView(icon, FrameLayout.LayoutParams(ctx.dpPx(84), ctx.dpPx(84), Gravity.CENTER))
        glassBox.addView(
            glyph,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val label = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 2f, Color.parseColor("#99000000"))
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dpPx(8), ctx.dpPx(8), ctx.dpPx(8), ctx.dpPx(8))
            isFocusable = true
            isClickable = true
            isLongClickable = true
            layoutParams = RecyclerView.LayoutParams(ctx.dpPx(136), RecyclerView.LayoutParams.WRAP_CONTENT)
        }
        root.addView(glassBox, LinearLayout.LayoutParams(ctx.dpPx(120), ctx.dpPx(120)))
        val labelParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        labelParams.topMargin = ctx.dpPx(8)
        root.addView(label, labelParams)

        root.setOnFocusChangeListener { v, hasFocus ->
            val s = if (hasFocus) 1.12f else 1f
            v.animate().scaleX(s).scaleY(s).setDuration(140).start()
            v.translationZ = if (hasFocus) 12f else 0f
            glassBox.background = glass(ctx, 30, 120, hasFocus)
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
            holder.label.visibility = View.INVISIBLE
            holder.label.text = ""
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

/**
 * Google-TV-style home: greeting + clock, a large "Continue" card, a row of apps, a row of inputs.
 * OK opens, long-press OK on an app pins it to the front.
 */
class MainActivity : Activity() {

    private lateinit var scroll: ScrollView
    private lateinit var greetingView: TextView
    private lateinit var heroCard: LinearLayout
    private lateinit var heroIcon: ImageView
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var appsRow: RecyclerView
    private lateinit var inputsLabel: TextView
    private lateinit var inputsRow: RecyclerView

    private val appsAdapter by lazy { TileAdapter(this) }
    private val inputsAdapter by lazy { TileAdapter(this) }
    private var apps: List<AppItem> = emptyList()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)

    private fun pinnedSet(): Set<String> = prefs().getStringSet("pins", emptySet()) ?: emptySet()

    private fun greeting(): String {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            h < 12 -> "Good morning"
            h < 18 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#CCFFFFFF"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dpPx(8), dpPx(20), dpPx(8), 0)
    }

    private fun makeRow(a: TileAdapter): RecyclerView = RecyclerView(this).apply {
        layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
        this.adapter = a
        clipToPadding = false
        clipChildren = false
        setPadding(dpPx(8), dpPx(12), dpPx(8), dpPx(12))
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#070B18"), Color.parseColor("#1B1048"), Color.parseColor("#3D1A66"))
        )

        greetingView = TextView(this).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        }
        val clock = TextClock(this).apply {
            setFormat12Hour("h:mm")
            setFormat24Hour("HH:mm")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        val date = TextClock(this).apply {
            setFormat12Hour("EEEE, d MMMM")
            setFormat24Hour("EEEE, d MMMM")
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(8), 0, dpPx(8), dpPx(16))
            addView(greetingView)
            addView(clock)
            addView(date)
        }

        // --- Hero card
        heroIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(heroIcon, 0.225f)
        heroKicker = TextView(this).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            letterSpacing = 0.15f
            typeface = Typeface.DEFAULT_BOLD
        }
        heroTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val heroSub = TextView(this).apply {
            text = "Press OK to open"
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        val heroText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroKicker)
            addView(heroTitle)
            addView(heroSub)
        }
        heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(32), dpPx(24), dpPx(32), dpPx(24))
            isFocusable = true
            isClickable = true
        }
        heroCard.background = glass(this, 36, 220, false, true)
        heroCard.addView(heroIcon, LinearLayout.LayoutParams(dpPx(150), dpPx(150)))
        val heroTextParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        heroTextParams.leftMargin = dpPx(32)
        heroCard.addView(heroText, heroTextParams)
        heroCard.setOnFocusChangeListener { v, hasFocus ->
            val s = if (hasFocus) 1.03f else 1f
            v.animate().scaleX(s).scaleY(s).setDuration(140).start()
            heroCard.background = glass(this, 36, 220, hasFocus, true)
        }

        // --- Rows
        appsRow = makeRow(appsAdapter)
        inputsLabel = sectionLabel("Inputs")
        inputsRow = makeRow(inputsAdapter)

        val hint = TextView(this).apply {
            text = "Hold OK on an app to pin it to the front"
            setTextColor(Color.parseColor("#55FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dpPx(8), dpPx(16), dpPx(8), 0)
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(dpPx(56), dpPx(36), dpPx(56), dpPx(48))
        }
        val matchWrap = ViewGroup.LayoutParams.MATCH_PARENT
        content.addView(header, LinearLayout.LayoutParams(matchWrap, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(heroCard, LinearLayout.LayoutParams(matchWrap, dpPx(220)))
        content.addView(sectionLabel("Apps"), LinearLayout.LayoutParams(matchWrap, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(appsRow, LinearLayout.LayoutParams(matchWrap, dpPx(190)))
        content.addView(inputsLabel, LinearLayout.LayoutParams(matchWrap, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(inputsRow, LinearLayout.LayoutParams(matchWrap, dpPx(190)))
        content.addView(hint, LinearLayout.LayoutParams(matchWrap, ViewGroup.LayoutParams.WRAP_CONTENT))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(content)
        }

        val root = FrameLayout(this)
        root.background = bg
        root.addView(
            scroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(root)

        loadApps(true)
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

    override fun onResume() {
        super.onResume()
        greetingView.text = greeting()
    }

    override fun onRestart() {
        super.onRestart()
        loadApps(false)
    }

    override fun onStop() {
        super.onStop()
        if (receiverRegistered) {
            try {
                unregisterReceiver(packageReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Home pressed while we're already showing: back to the top
        scroll.smoothScrollTo(0, 0)
        focusFirst()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // A home screen has nowhere to go "back" to; ignore.
    }

    private fun focusFirst() {
        scroll.postDelayed({
            if (heroCard.visibility == View.VISIBLE) {
                heroCard.requestFocus()
            } else {
                appsRow.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }, 150)
    }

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
                rebuild()
                if (focus) focusFirst()
            }
        }.start()
    }

    private fun rebuild() {
        // Apps row
        appsAdapter.tiles = apps.map { app ->
            Tile(app.label, app.icon, null, { launch(app) }, { togglePin(app) })
        }
        appsAdapter.notifyDataSetChanged()

        // Hero card: last opened app, else first pinned, else first app
        val last = prefs().getString("last", null)
        val pins = pinnedSet()
        val feature = apps.firstOrNull { it.key == last }
            ?: apps.firstOrNull { it.key in pins }
            ?: apps.firstOrNull()
        if (feature == null) {
            heroCard.visibility = View.GONE
        } else {
            heroCard.visibility = View.VISIBLE
            heroIcon.setImageDrawable(feature.icon)
            heroTitle.text = feature.label
            heroKicker.text = if (last != null && feature.key == last) "CONTINUE" else "FEATURED"
            heroCard.setOnClickListener { launch(feature) }
        }

        // Inputs row (HDMI, AV, ...), only if the TV reports any
        val inputs = queryInputs()
        inputsAdapter.tiles = inputs
        inputsAdapter.notifyDataSetChanged()
        val vis = if (inputs.isEmpty()) View.GONE else View.VISIBLE
        inputsLabel.visibility = vis
        inputsRow.visibility = vis
    }

    private fun queryInputs(): List<Tile> {
        val out = ArrayList<Tile>()
        try {
            val tim = getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return out
            for (info in tim.tvInputList) {
                if (!info.isPassthroughInput) continue
                val name = (info.loadCustomLabel(this) ?: info.loadLabel(this))?.toString() ?: info.id
                val id = info.id
                out.add(Tile(name, null, name, { openInput(id, name) }))
            }
        } catch (e: Exception) {
            // Not available on this firmware: leave the row hidden
        }
        return out
    }

    private fun openInput(inputId: String, name: String) {
        try {
            val uri = TvContract.buildChannelUriForPassthroughInput(inputId)
            startActivity(
                Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Can't switch to $name from here yet", Toast.LENGTH_LONG).show()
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
        Toast.makeText(
            this,
            if (nowPinned) "${item.label} pinned to the front" else "${item.label} unpinned",
            Toast.LENGTH_SHORT
        ).show()
        loadApps(false)
    }
}
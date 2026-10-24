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
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

internal data class AppItem(
    val label: String,
    val component: ComponentName,
    val icon: Drawable
) {
    val key: String get() = component.flattenToString()
}

internal class VH(
    val root: LinearLayout,
    val icon: ImageView,
    val label: TextView
) : RecyclerView.ViewHolder(root)

/**
 * A small, light home screen: clock on top, a grid of rounded "squircle" app tiles below.
 * - D-pad moves focus (focused tile grows and gets a soft highlight)
 * - OK opens an app
 * - Long-press OK pins/unpins an app to the front
 */
class MainActivity : Activity() {

    private lateinit var recycler: RecyclerView
    private val appAdapter = Adapter()
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#0B1020"), Color.parseColor("#1E1250"), Color.parseColor("#4A1D6B"))
        )

        val clock = TextClock(this).apply {
            setFormat12Hour("h:mm")
            setFormat24Hour("HH:mm")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 64f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        val date = TextClock(this).apply {
            setFormat12Hour("EEEE, d MMMM")
            setFormat24Hour("EEEE, d MMMM")
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        }
        val hint = TextView(this).apply {
            text = "Hold OK on an app to pin it to the front"
            setTextColor(Color.parseColor("#66FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(64), dp(40), dp(64), dp(8))
            addView(clock)
            addView(date)
            addView(hint)
        }

        recycler = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 6)
            adapter = appAdapter
            clipToPadding = false
            setPadding(dp(48), dp(24), dp(48), dp(48))
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        column.addView(recycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(
            column,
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
        // Home pressed while we're already showing: jump back to the first tile
        recycler.scrollToPosition(0)
        focusFirst()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // A home screen has nowhere to go "back" to; ignore.
    }

    private fun focusFirst() {
        recycler.postDelayed({
            recycler.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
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
            val apps = queryApps()
            val pinned: Set<String> = prefs().getStringSet("pins", emptySet()) ?: emptySet()
            val sorted = apps.sortedWith(
                compareBy<AppItem>({ it.key !in pinned }, { it.label.lowercase() })
            )
            runOnUiThread {
                appAdapter.items = sorted
                appAdapter.notifyDataSetChanged()
                if (focus) focusFirst()
            }
        }.start()
    }

    private fun launch(item: AppItem) {
        try {
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(item.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Can't open ${item.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePin(item: AppItem) {
        val pins = HashSet<String>(prefs().getStringSet("pins", emptySet()) ?: emptySet())
        val nowPinned = if (pins.remove(item.key)) false else pins.add(item.key)
        prefs().edit().putStringSet("pins", pins).apply()
        Toast.makeText(
            this,
            if (nowPinned) "${item.label} pinned to the front" else "${item.label} unpinned",
            Toast.LENGTH_SHORT
        ).show()
        loadApps(false)
    }

    private inner class Adapter : RecyclerView.Adapter<VH>() {
        var items: List<AppItem> = emptyList()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val icon = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#262633"))
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, view.width * 0.225f)
                    }
                }
                clipToOutline = true
            }
            val label = TextView(this@MainActivity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setShadowLayer(4f, 0f, 2f, Color.parseColor("#99000000"))
            }
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(14), dp(8), dp(12))
                isFocusable = true
                isClickable = true
                isLongClickable = true
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            root.addView(icon, LinearLayout.LayoutParams(dp(112), dp(112)))
            val labelParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            labelParams.topMargin = dp(10)
            root.addView(label, labelParams)

            val ring = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(Color.parseColor("#33FFFFFF"))
            }
            root.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.1f else 1f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
                v.translationZ = if (hasFocus) 8f else 0f
                v.background = if (hasFocus) ring else null
            }
            return VH(root, icon, label)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.icon.setImageDrawable(item.icon)
            holder.label.text = item.label
            holder.root.setOnClickListener { launch(item) }
            holder.root.setOnLongClickListener {
                togglePin(item)
                true
            }
        }
    }
}

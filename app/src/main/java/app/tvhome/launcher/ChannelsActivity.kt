package app.tvhome.launcher

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

class ChannelsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0A0D14")) }
        val aura = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor("#553A7BFF"), Color.parseColor("#00FF7A59"), Color.parseColor("#0010D4B0")))
        }
        root.addView(aura, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(28), dp(36), dp(28))
        }

        val title = TextView(this).apply {
            text = "24/7 Channels"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f); typeface = Typeface.DEFAULT_BOLD
        }
        val sub = TextView(this).apply {
            text = "Brody's TV live lineups • OK to open • long press to favorite"
            setTextColor(Color.parseColor("#B3FFFFFF")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(18))
        }
        val empty = TextView(this).apply {
            text = "No 24/7 channels found yet.\nOpen Brody's TV once so it loads its lineups, then come back here."
            setTextColor(Color.parseColor("#B3FFFFFF")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, dp(28), 0, 0)
            visibility = View.GONE
        }
        content.addView(title)
        content.addView(sub)
        content.addView(empty)

        val list = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@ChannelsActivity, 5)
            clipChildren = false
            clipToPadding = false
        }
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(content) }
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        Thread {
            val channels = BrodyContent.allChannels(this)
            runOnUiThread {
                empty.visibility = if (channels.isEmpty()) View.VISIBLE else View.GONE
                list.visibility = if (channels.isEmpty()) View.GONE else View.VISIBLE
                list.adapter = ChannelGridAdapter(channels,
                    onOpen = { ch ->
                        BrodyContent.markRecentChannel(this, ch.id)
                        openChannel(ch)
                    },
                    onFav = { ch ->
                        val now = BrodyContent.toggleFavoriteChannel(this, ch.id)
                        android.widget.Toast.makeText(this, if (now) "Favorited ${ch.name}" else "Removed ${ch.name}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }.start()
    }

    private fun openChannel(ch: BrodyContent.Channel) {
        // Best-effort: Brody has no public per-channel deep link. Open Brody.
        // We mark recent so Home can show it; user lands in Brody near live/lineups.
        val intent = packageManager.getLaunchIntentForPackage(BrodyContent.PKG)
            ?: packageManager.getLeanbackLaunchIntentForPackage(BrodyContent.PKG)
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            android.widget.Toast.makeText(this, "Brody's TV not installed", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private class VH(val root: FrameLayout, val img: ImageView, val name: TextView, val meta: TextView, val badge: TextView) : RecyclerView.ViewHolder(root)

    private inner class ChannelGridAdapter(
        private val items: List<BrodyContent.Channel>,
        private val onOpen: (BrodyContent.Channel) -> Unit,
        private val onFav: (BrodyContent.Channel) -> Unit
    ) : RecyclerView.Adapter<VH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = FrameLayout(parent.context)
            val img = ImageView(parent.context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            val shade = View(parent.context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.parseColor("#CC090D16")))
            }
            val name = TextView(parent.context).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = Typeface.DEFAULT_BOLD; maxLines = 2 }
            val meta = TextView(parent.context).apply { setTextColor(Color.parseColor("#CCFFFFFF")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f); maxLines = 1 }
            val badge = TextView(parent.context).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f); typeface = Typeface.DEFAULT_BOLD; setPadding(dp(8), dp(4), dp(8), dp(4)) }
            val text = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(meta) }
            card.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            card.addView(shade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            card.addView(text, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(10),0,dp(10),dp(10)) })
            card.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8),dp(8),0,0) })
            card.isFocusable = true; card.isFocusableInTouchMode = true
            card.background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor("#202433")) }
            card.clipToOutline = true
            val lp = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150))
            lp.setMargins(dp(6), dp(6), dp(6), dp(6))
            card.layoutParams = lp
            return VH(card, img, name, meta, badge)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val ch = items[position]
            h.name.text = ch.name
            h.meta.text = ch.lineupName
            val fav = BrodyContent.isFavorite(this@ChannelsActivity, ch.id)
            h.badge.text = if (fav) "★ FAV" else "24/7"
            h.badge.background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor(if (fav) "#CCB45309" else "#66000000")) }
            val url = ch.poster ?: ch.backdrop
            if (url != null) h.img.loadUrl(url, 300) else h.img.setImageDrawable(null)
            h.root.setOnClickListener { onOpen(ch) }
            h.root.setOnLongClickListener { onFav(ch); notifyItemChanged(h.bindingAdapterPosition); true }
            h.root.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.06f else 1f).scaleY(if (hasFocus) 1.06f else 1f).setDuration(120).start()
                (v.background as? GradientDrawable)?.setStroke(if (hasFocus) dp(3) else 0, Color.WHITE)
            }
        }
    }
}

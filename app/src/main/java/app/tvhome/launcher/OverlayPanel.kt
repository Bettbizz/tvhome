package app.tvhome.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Small floating card at the top left (below the navigation bar), used for the Source and Menu buttons instead of
 * the TV's own full-height panels, both on the home screen and over other apps (see InputSwitchService).
 * It tracks the highlighted row itself rather than relying on window focus, so it works in an overlay window that
 * never gets focus. The remote moves inside the card only; Back, the same button again, or 8 s idle close it.
 */
internal class OverlayPanel(private val ctx: Context, private val host: FrameLayout) {

    /**
     * onAdjust: for value rows (brightness, EQ band...): called with -1 / +1 on Left / Right, returns the new detail
     * text. OK on such a row runs onClick without closing the card.
     */
    class Item(
        val icon: String,
        val title: String,
        var detail: String? = null,
        val onAdjust: ((Int) -> String?)? = null,
        val onClick: () -> Unit = {}
    )

    private class Row(val view: LinearLayout, val icon: TextView, val title: TextView, val detail: TextView, val item: Item)

    private var card: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var rows: List<Row> = emptyList()
    private var selected = 0
    private var kind: String? = null
    private var previousFocus: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { hide() }

    /** Show the card just below this view (cleared when the card closes for good). */
    var anchor: View? = null

    /** Called after the card closes (the overlay window removes itself then). */
    var onHidden: (() -> Unit)? = null

    val isShowing: Boolean get() = card != null
    fun isShowingKind(k: String): Boolean = kind == k

    private fun dp(v: Int): Int = ctx.dpPx(v)

    /** Row background: transparent, or a soft light pill with a thin white edge when highlighted. */
    private fun rowBg(highlighted: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(if (highlighted) Color.parseColor("#33FFFFFF") else Color.TRANSPARENT)
        setStroke(if (highlighted) dp(2) else 0, Color.parseColor("#CCFFFFFF"))
    }

    private fun paint(r: Row, highlighted: Boolean) {
        r.view.background = rowBg(highlighted)
        r.title.setTextColor(Color.parseColor(if (highlighted) "#FFFFFF" else "#E6FFFFFF"))
        r.icon.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (highlighted) "#3B82F6" else "#2A3142"))
        }
    }

    private var back: (() -> Unit)? = null

    /**
     * back: for a sub-card, how to reopen its parent. It adds a "Back" row at the end, and the remote's Back key
     * then goes up one card instead of closing everything.
     */
    /** compact: smaller rows for long lists (songs), still readable from the sofa. */
    fun show(
        k: String, title: String, items: List<Item>, selectedIndex: Int = 0, back: (() -> Unit)? = null,
        compact: Boolean = false
    ) {
        // Replacing one card with another (Menu -> Sound -> Equalizer) keeps the overlay and the saved focus
        hide(false)
        kind = k
        this.back = back
        val allItems = if (back == null) items else items + Item("←", "Back") { back() }
        if (previousFocus == null) previousFocus = host.findFocus()

        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(16), dp(10), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#FF161B27"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            elevation = dp(24).toFloat()
            alpha = 0f
            translationX = -dp(24).toFloat()
        }

        c.addView(TextView(ctx).apply {
            text = title.uppercase()
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.14f
            setPadding(dp(14), 0, dp(14), dp(10))
        })

        // Rows scroll inside the card when there are more than fit below the navigation bar
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val sv = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
        }
        c.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll = sv

        val newRows = ArrayList<Row>()
        for (item in allItems) {
            val iconView = TextView(ctx).apply {
                text = item.icon
                setTextColor(Color.WHITE)
                // Letter icons (H1, AV) small; single symbols (◐, ♪) a bit larger
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (item.icon.length == 1) 15f else if (compact) 10f else 11f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
            }
            val titleView = TextView(ctx).apply {
                text = item.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13f else 16f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val detailView = TextView(ctx).apply {
                text = item.detail ?: ""
                setTextColor(Color.parseColor("#99FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = if (item.detail.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView)
                addView(detailView)
            }
            val rowView = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (compact) setPadding(dp(10), dp(4), dp(10), dp(4)) else setPadding(dp(12), dp(8), dp(12), dp(8))
                val iconSize = if (compact) dp(26) else dp(34)
                addView(iconView, LinearLayout.LayoutParams(iconSize, iconSize))
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(12)
                })
            }
            list.addView(rowView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (compact) dp(1) else dp(2)
            })
            newRows.add(Row(rowView, iconView, titleView, detailView, item))
        }
        rows = newRows

        // Usually top left; with an anchor (the Listen tile's playlist button) just below that view, same width
        val a = anchor
        val lp = if (a != null && a.isAttachedToWindow) {
            val hostAt = IntArray(2).also { host.getLocationInWindow(it) }
            val at = IntArray(2).also { a.getLocationInWindow(it) }
            FrameLayout.LayoutParams(a.width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.TOP).apply {
                leftMargin = at[0] - hostAt[0]
                topMargin = at[1] - hostAt[1] + a.height + dp(10)
                bottomMargin = dp(24)
            }
        } else {
            FrameLayout.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.TOP).apply {
                leftMargin = dp(32)
                topMargin = dp(96)
                bottomMargin = dp(32)
            }
        }
        host.addView(c, lp)
        card = c
        // The home screen keeps its own focus out of the way while the card is open
        previousFocus?.clearFocus()
        select(selectedIndex)
        c.animate().alpha(1f).translationX(0f).setDuration(160).start()
        restartTimer()
    }

    fun select(index: Int) {
        if (rows.isEmpty()) return
        selected = ((index % rows.size) + rows.size) % rows.size
        rows.forEachIndexed { i, r -> paint(r, i == selected) }
        // Keep the highlighted row in view with one exact move per key press. smoothScrollTo is animated, and
        // calling it again while the previous animation is still running reads a mid-animation scrollY and
        // overshoots — the classic "one press jumps two rows" bug on TV lists (fixed by scrolling instantly).
        val sv = scroll ?: return
        val row = rows[selected].view
        sv.post {
            val maxScroll = ((sv.getChildAt(0)?.height ?: 0) - sv.height).coerceAtLeast(0)
            val target = when {
                row.top < sv.scrollY -> row.top
                row.bottom > sv.scrollY + sv.height -> row.bottom - sv.height
                else -> sv.scrollY
            }.coerceIn(0, maxScroll)
            if (target != sv.scrollY) sv.scrollTo(0, target)
        }
    }

    /** Update the small grey line under an item while the card is open (for values read in the background). */
    fun setDetail(index: Int, text: String?) {
        val r = rows.getOrNull(index) ?: return
        r.detail.text = text ?: ""
        r.detail.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun hide() = hide(true)

    private fun hide(notify: Boolean) {
        val c = card ?: return
        handler.removeCallbacks(autoHide)
        stopRepeat()
        card = null
        kind = null
        rows = emptyList()
        host.removeView(c)
        if (notify) notifyHidden()
    }

    /** The card is gone for good: give focus back to the screen and let the overlay window go. */
    private fun notifyHidden() {
        back = null
        anchor = null
        previousFocus?.requestFocus()
        previousFocus = null
        onHidden?.invoke()
    }

    private var repeatKey = 0
    private val repeater = object : Runnable {
        override fun run() {
            if (card == null || repeatKey == 0) return
            step(repeatKey, true)
            handler.postDelayed(this, 90)
        }
    }

    private fun stopRepeat() {
        handler.removeCallbacks(repeater)
        repeatKey = 0
    }

    /** One move: Up/Down change the highlighted row (wrapping on single presses only), Left/Right adjust a value row. */
    private fun step(keyCode: Int, repeating: Boolean) {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val next = selected + if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                if (repeating && (next < 0 || next >= rows.size)) return
                select(next)
            }
            else -> {
                val adjust = rows.getOrNull(selected)?.item?.onAdjust ?: return
                adjust(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)?.let { setDetail(selected, it) }
            }
        }
        restartTimer()
    }

    private fun restartTimer() {
        handler.removeCallbacks(autoHide)
        // Cards with Left/Right value rows stay longer: adjusting and listening takes time
        handler.postDelayed(autoHide, if (rows.any { it.item.onAdjust != null }) 20000L else 12000L)
    }

    /** Remote keys while the card is open; true = consumed. Volume, Home etc. are left to the TV. */
    fun handleKey(event: KeyEvent): Boolean {
        if (card == null) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (!down) {
                    val parent = back
                    if (parent != null) {
                        hide(false)
                        parent()
                        if (card == null) notifyHidden()
                    } else {
                        hide()
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                // Holding a direction repeats it. Our own repeat: keys filtered by the accessibility helper get no
                // repeats from Android, and the activity's own repeats are ignored so both places behave the same.
                if (down) {
                    if (event.repeatCount == 0) {
                        step(event.keyCode, false)
                        repeatKey = event.keyCode
                        handler.removeCallbacks(repeater)
                        handler.postDelayed(repeater, 400)
                    }
                } else if (event.keyCode == repeatKey) {
                    stopRepeat()
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!down) {
                    val item = rows.getOrNull(selected)?.item
                    if (item?.onAdjust != null) {
                        item.onClick()
                        restartTimer()
                    } else {
                        // The action may open another card in its place; only close the overlay if it did not
                        hide(false)
                        item?.onClick?.invoke()
                        if (card == null) notifyHidden()
                    }
                }
            }
            else -> return false
        }
        return true
    }
}

package app.tvhome.launcher

import android.app.Activity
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
import android.widget.TextView

/**
 * Small floating card on the right of the screen, used for the Source and Menu buttons instead of the TV's own
 * full-height panels. The remote moves inside the card only; Back, the same button again, or 8 s idle close it.
 */
internal class OverlayPanel(private val activity: Activity, private val host: FrameLayout) {

    class Item(val icon: String, val title: String, var detail: String? = null, val onClick: () -> Unit)

    private var card: LinearLayout? = null
    private var rows: List<LinearLayout> = emptyList()
    private var detailViews: List<TextView> = emptyList()
    private var kind: String? = null
    private var previousFocus: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { hide() }

    val isShowing: Boolean get() = card != null
    fun isShowingKind(k: String): Boolean = kind == k

    private fun dp(v: Int): Int = activity.dpPx(v)

    /** Row background: transparent, or a soft light pill with a thin white edge when focused. */
    private fun rowBg(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(if (focused) Color.parseColor("#33FFFFFF") else Color.TRANSPARENT)
        setStroke(if (focused) dp(2) else 0, Color.parseColor("#CCFFFFFF"))
    }

    fun show(k: String, title: String, items: List<Item>, selected: Int = 0) {
        hide()
        kind = k
        previousFocus = activity.currentFocus

        val c = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(16), dp(10), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#FF161B27"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            elevation = dp(24).toFloat()
            alpha = 0f
            translationX = dp(24).toFloat()
        }

        c.addView(TextView(activity).apply {
            text = title.uppercase()
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.14f
            setPadding(dp(14), 0, dp(14), dp(10))
        })

        val newRows = ArrayList<LinearLayout>()
        val newDetails = ArrayList<TextView>()
        for (item in items) {
            val iconView = TextView(activity).apply {
                text = item.icon
                setTextColor(Color.WHITE)
                // Letter icons (H1, AV) small; single symbols (◐, ♪) a bit larger
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (item.icon.length == 1) 15f else 11f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#2A3142"))
                }
            }
            val titleView = TextView(activity).apply {
                text = item.title
                setTextColor(Color.parseColor("#E6FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val detailView = TextView(activity).apply {
                text = item.detail ?: ""
                setTextColor(Color.parseColor("#99FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                visibility = if (item.detail.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            val texts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView)
                addView(detailView)
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isFocusable = true
                isClickable = true
                background = rowBg(false)
                addView(iconView, LinearLayout.LayoutParams(dp(34), dp(34)))
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(12)
                })
                setOnClickListener {
                    hide()
                    item.onClick()
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = rowBg(hasFocus)
                    titleView.setTextColor(Color.parseColor(if (hasFocus) "#FFFFFF" else "#E6FFFFFF"))
                    iconView.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(if (hasFocus) "#3B82F6" else "#2A3142"))
                    }
                }
            }
            c.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
            newRows.add(row)
            newDetails.add(detailView)
        }
        rows = newRows
        detailViews = newDetails

        host.addView(c, FrameLayout.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(32)
        })
        card = c
        c.animate().alpha(1f).translationX(0f).setDuration(160).start()
        rows.getOrNull(selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0)))?.requestFocus()
        restartTimer()
    }

    /** Update the small grey line under an item while the card is open (for values read in the background). */
    fun setDetail(index: Int, text: String?) {
        val v = detailViews.getOrNull(index) ?: return
        v.text = text ?: ""
        v.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun focus(index: Int) {
        rows.getOrNull(index)?.requestFocus()
    }

    fun hide() {
        val c = card ?: return
        handler.removeCallbacks(autoHide)
        card = null
        kind = null
        rows = emptyList()
        detailViews = emptyList()
        host.removeView(c)
        previousFocus?.requestFocus()
        previousFocus = null
    }

    private fun restartTimer() {
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, 8000)
    }

    /** Called from the activity's dispatchKeyEvent while the card is open; true = consumed. */
    fun handleKey(event: KeyEvent): Boolean {
        if (card == null) return false
        restartTimer()
        val down = event.action == KeyEvent.ACTION_DOWN
        // The home screen can grab focus back right after it starts; the first key then just moves focus into the card
        if (rows.none { it.hasFocus() } && event.keyCode != KeyEvent.KEYCODE_BACK) {
            if (down) rows.firstOrNull()?.requestFocus()
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (!down) hide()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) {
                    val i = rows.indexOfFirst { it.hasFocus() }
                    val next = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) i - 1 else i + 1
                    // Wrap around inside the card instead of letting focus escape to the home screen
                    rows.getOrNull(if (next < 0) rows.size - 1 else if (next >= rows.size) 0 else next)?.requestFocus()
                }
                return true
            }
        }
        return false
    }
}

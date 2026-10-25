package app.tvhome.launcher

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout

/**
 * Accessibility helper, enabled with adb (TvSystem keeps it enabled):
 * - Menu card over other apps: the Menu key in any player app opens our Menu card in an overlay window, and the
 *   remote drives the card while it is open (the window never takes focus, the keys are filtered here).
 *   The home screen and the TV's own sources (HDMI, TV) keep their own Menu handling.
 * - Input tiles fallback: when switching through adb is not possible, the launcher opens the firmware's source list
 *   (HotkeyService in com.hikeen.tvsettings) and this service clicks the requested entry as soon as it appears.
 */
class InputSwitchService : AccessibilityService() {

    companion object {
        private var instance: InputSwitchService? = null
        private var pendingEntry: String? = null
        private var pendingUntil = 0L

        fun isRunning(): Boolean = instance != null

        /** Remember which entry to click; the request expires after 5 s so a later Source press is left alone. */
        fun request(entry: String) {
            pendingEntry = entry
            pendingUntil = SystemClock.uptimeMillis() + 5000
        }

        // Apps whose own Menu key we leave alone: this launcher, the TV player (sources) and the TV's settings
        private val keepOwnMenu = setOf(
            "app.tvhome.launcher",
            "com.hisilicon.tvui",
            "com.hikeen.tvsettings",
            "com.hikeen.tv.factorymenu"
        )
    }

    private var overlay: FrameLayout? = null
    private var panel: OverlayPanel? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        removeOverlay()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // Home: a short press goes on as a normal Home; held for 600 ms it opens our Recent apps card instead of the
    // TV's own recents screen (the firmware opens that from its Home handling, which runs after this filter).
    private var homeHeld = false
    private val homeLongPress = Runnable {
        homeHeld = true
        showRecents()
    }

    private fun handleHome(event: KeyEvent): Boolean {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                homeHeld = false
                mainHandler.removeCallbacks(homeLongPress)
                mainHandler.postDelayed(homeLongPress, 600)
            }
            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(homeLongPress)
                if (!homeHeld) {
                    panel?.hide()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }
        }
        return true
    }

    private fun showRecents() {
        val host = overlay ?: addOverlay() ?: run { performGlobalAction(GLOBAL_ACTION_RECENTS); return }
        val p = panel ?: OverlayPanel(this, host).also {
            it.onHidden = { removeOverlay() }
            panel = it
        }
        val recent = try { RecentApps.entries(this).map { it.first } } catch (_: Exception) { emptyList() }
        val items = recent.take(7).map { pkg ->
            val label = WatchListen.appLabel(this, pkg)
            OverlayPanel.Item(label.take(2).uppercase(), label) { TvSystem.launchApp(this, pkg) }
        }.toMutableList()
        if (items.isEmpty()) {
            items.add(OverlayPanel.Item("–", "No recent apps"))
        } else {
            items.add(OverlayPanel.Item("✕", "Clear all", "Close all ${recent.size} apps") {
                TvSystem.closeApps(this, recent)
                RecentApps.clear(this)
                android.widget.Toast.makeText(this, "Recent apps cleared", android.widget.Toast.LENGTH_SHORT).show()
            })
        }
        p.show("recents", "Recent apps", items)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_HOME) return handleHome(event)
        val p = panel
        if (p != null && p.isShowing) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) p.hide()
                return true
            }
            return p.handleKey(event)
        }
        if (event.keyCode != KeyEvent.KEYCODE_MENU) return false
        val top = topPackage() ?: return false
        if (top in keepOwnMenu) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showMenu(top)
        return true
    }

    private fun topPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (_: Exception) {
        null
    }

    private fun showMenu(top: String) {
        val host = overlay ?: addOverlay() ?: return
        val p = panel ?: OverlayPanel(this, host).also {
            it.onHidden = { removeOverlay() }
            panel = it
        }
        // Not host.post: the overlay is removed as soon as the card closes, and results (toasts) arrive after that
        TvMenus.showMenu(this, p, top) { f -> mainHandler.post(f) }
    }

    /** Full-screen, untouchable, never-focused window that only holds the card. */
    private fun addOverlay(): FrameLayout? {
        return try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val host = FrameLayout(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(host, lp)
            overlay = host
            host
        } catch (_: Exception) {
            null
        }
    }

    private fun removeOverlay() {
        val host = overlay ?: return
        overlay = null
        panel = null
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(host)
        } catch (_: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { RecentApps.record(this, it) }
        }
        val entry = pendingEntry ?: return
        if (SystemClock.uptimeMillis() > pendingUntil) {
            pendingEntry = null
            return
        }
        for (w in windows) {
            val root = w.root ?: continue
            if (root.packageName?.toString() != "com.hikeen.tvsettings") continue
            val match = root.findAccessibilityNodeInfosByText(entry).firstOrNull { it.text?.toString() == entry } ?: continue
            var node: AccessibilityNodeInfo? = match
            while (node != null && !node.isClickable) node = node.parent
            if (node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                pendingEntry = null
                return
            }
        }
    }
}

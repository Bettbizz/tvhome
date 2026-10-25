package app.tvhome.launcher

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Switches the TV to one input from the launcher's input tiles.
 * Normal apps may not switch inputs on this TV, but the firmware's source list (HotkeyService in com.hikeen.tvsettings)
 * can, so the launcher opens that list and this service clicks the requested entry as soon as the list appears.
 * Enabled once with adb: settings put secure enabled_accessibility_services ...:app.tvhome.launcher/.InputSwitchService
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
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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

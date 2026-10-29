package app.tvhome.launcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Turns the launcher's own helpers back on without adb: the accessibility helper (remote buttons, input switching,
 * screensaver) and the music listener (Spotify / now playing). As a system app the launcher holds
 * WRITE_SECURE_SETTINGS (privapp-permissions-bizzfy.xml), so it writes the settings itself - after an update,
 * which drops the helper, and on every start in case something (a factory reset) cleared them.
 */
internal object SelfRepair {
    private const val A11Y = "app.tvhome.launcher/.InputSwitchService"
    private const val LISTENER = "app.tvhome.launcher/app.tvhome.launcher.MusicListener"

    private fun allowed(ctx: Context) =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    /** rebind: take the accessibility helper out and put it back, so Android connects the freshly updated copy. */
    fun run(ctx: Context, rebind: Boolean = false) {
        if (!allowed(ctx)) return
        val cr = ctx.applicationContext.contentResolver
        try {
            add(cr, Settings.Secure.ENABLED_NOTIFICATION_LISTENERS, LISTENER)
            if (rebind) {
                set(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) - A11Y)
                Handler(Looper.getMainLooper()).postDelayed({ addHelper(cr) }, 1000)
            } else {
                addHelper(cr)
            }
        } catch (e: Exception) {
            Log.w("TvHome", "self repair: $e")
        }
    }

    private fun addHelper(cr: android.content.ContentResolver) {
        add(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, A11Y)
        if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    private fun list(cr: android.content.ContentResolver, key: String) =
        Settings.Secure.getString(cr, key)?.split(":")?.filter { it.isNotBlank() } ?: emptyList()

    private fun set(cr: android.content.ContentResolver, key: String, items: List<String>) {
        Settings.Secure.putString(cr, key, items.joinToString(":"))
    }

    // Only writes when ours is missing, so the other entries (the TV's own HiRMService) are kept as they are
    private fun add(cr: android.content.ContentResolver, key: String, item: String) {
        val now = list(cr, key)
        if (item !in now) set(cr, key, now + item)
    }
}

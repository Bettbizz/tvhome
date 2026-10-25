package app.tvhome.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * After a boot the firmware may open the TV player on the last input instead of Home (see TvSystem.clearBootToTv),
 * which shows a blank screen when that input has no signal. Bring the launcher up and start the ARC check.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        TvSystem.clearBootToTv(context)
        TvSystem.startArcKeeper(context)
        try {
            // Allowed from the background because this app is the default Home
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        } catch (_: Exception) {
        }
    }
}

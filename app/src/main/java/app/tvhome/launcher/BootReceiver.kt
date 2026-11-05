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
        // alarms don't outlive an update or a reboot: the morning wake-up is set again
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED || intent?.action == Intent.ACTION_BOOT_COMPLETED) Morning.schedule(context)
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Updater.afterUpdate(context)
            return
        }
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        TvSystem.openHomeAfterBoot(context)
        TvSystem.startArcKeeper(context)
        // Watch + Listen never outlives a reboot, so its video app is never left muted
        if (WatchListen.isActive(context)) WatchListen.stop(context)
    }
}

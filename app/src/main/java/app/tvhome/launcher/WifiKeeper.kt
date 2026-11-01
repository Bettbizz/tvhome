package app.tvhome.launcher

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * The Wi-Fi back by itself after sleep: the USB Wi-Fi chip stops answering about 18 s into a sleep ("vendorreq err -110")
 * and Android doesn't recover it, but turning Wi-Fi off and on does (TvSystem.reconnectWifi, the menu's Reconnect Wi-Fi).
 * While the screen is on and Wi-Fi is meant to be on, 30 s with no address gets that restart, then less often if it doesn't help.
 */
internal object WifiKeeper {
    private const val TAG = "TvWifi"
    private const val CHECK_MS = 15_000L

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        Thread {
            SystemClock.sleep(60_000)
            var down = 0
            var wait = 60_000L
            while (true) {
                SystemClock.sleep(CHECK_MS)
                try {
                    if (!power.isInteractive) { down = 0; continue }
                    val w = TvSystem.rootShell(app, "su 0 sh -c 'echo on=\$(settings get global wifi_on) ip=\$(ip -4 addr show wlan0 2>/dev/null | grep -c inet)'") ?: continue
                    if ("on=1" !in w || "ip=0" !in w) { down = 0; wait = 60_000L; continue }
                    if (++down < 2) continue
                    Log.i(TAG, "no Wi-Fi for ${down * CHECK_MS / 1000} s: restarting it")
                    TvSystem.reconnectWifi(app)
                    SystemClock.sleep(wait)
                    wait = (wait * 2).coerceAtMost(300_000L)
                    down = 0
                } catch (_: Throwable) {
                }
            }
        }.apply { isDaemon = true }.start()
    }
}

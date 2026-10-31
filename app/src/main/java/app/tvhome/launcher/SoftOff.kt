package app.tvhome.launcher

import android.content.Context
import android.os.SystemClock

/**
 * "Off" without sleeping: the TV's real standby (str) stops everything, Wi-Fi and Tailscale included, so the phone remote
 * can't reach it. Here the backlight goes off and the music stops while Android keeps running. The remote's power key
 * reaches this as BUTTON_14 (keymap override in /system/product/usr/keylayout); held, it's the real standby.
 */
internal object SoftOff {
    const val HOLD_FOR_STANDBY_MS = 2_000L
    @Volatile var on = false
        private set

    fun toggle(ctx: Context) = if (on) wake(ctx) else off(ctx)

    fun off(ctx: Context) {
        val app = ctx.applicationContext
        on = true
        if (DjSet.running) DjSet.stop(quiet = true)
        TvSystem.pressKeys(app, listOf("KEYCODE_MEDIA_PAUSE"))
        TvSystem.tvCtl(app, "backlight", "0")
    }

    fun wake(ctx: Context) {
        on = false
        TvSystem.tvCtl(ctx.applicationContext, "backlight", "1")
    }

    /** Real standby (Tailscale and the phone remote stop until the TV is turned on). */
    fun standby(ctx: Context) {
        on = false
        TvSystem.shellAsync(ctx.applicationContext, "input keyevent KEYCODE_POWER")
    }
}

/**
 * Tailscale up at all times with no screen: it's killed for memory on this TV and Android doesn't always bring it back.
 * Every minute: no tunnel, its VPN service is started in the background (a plain start: a foreground start times out and
 * is killed while Tailscale is still loading), and it's kept among the last things to be killed.
 */
internal object TailscaleKeeper {
    private const val PKG = "com.tailscale.ipn"

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        Thread {
            SystemClock.sleep(30_000)
            while (true) {
                try {
                    TvSystem.rootShell(app, "su 0 sh -c 'ip link show tun0 >/dev/null 2>&1 || { " +
                        "cmd deviceidle tempwhitelist -d 120000 $PKG >/dev/null; " +
                        "am start-service -n $PKG/.IPNService -a android.net.VpnService >/dev/null 2>&1; }; " +
                        "for p in \$(pidof $PKG); do echo -800 > /proc/\$p/oom_score_adj; done'")
                } catch (_: Throwable) {
                }
                SystemClock.sleep(60_000)
            }
        }.apply { isDaemon = true }.start()
    }
}

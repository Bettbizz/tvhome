package app.tvhome.launcher

import android.content.Context
import android.os.SystemClock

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

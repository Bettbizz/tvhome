package app.tvhome.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Sleep timer run by the launcher (the TV's own one only opens its native picker). When it fires, the TV is put
 * to sleep the same way as the Power button. It lives in the launcher's process, which the accessibility helper
 * keeps running, and is cleared by a reboot.
 */
internal object SleepTimer {
    private val handler = Handler(Looper.getMainLooper())
    private var endsAt = 0L
    private var appCtx: Context? = null
    private val fire = Runnable {
        endsAt = 0L
        appCtx?.let { TvSystem.goToSleep(it) }
    }

    fun set(ctx: Context, minutes: Int) {
        appCtx = ctx.applicationContext
        handler.removeCallbacks(fire)
        endsAt = 0L
        if (minutes > 0) {
            endsAt = SystemClock.elapsedRealtime() + minutes * 60_000L
            handler.postDelayed(fire, minutes * 60_000L)
        }
    }

    fun minutesLeft(): Int? {
        if (endsAt == 0L) return null
        val ms = endsAt - SystemClock.elapsedRealtime()
        return if (ms <= 0) null else ((ms + 59_999) / 60_000).toInt()
    }

    fun describe(): String = minutesLeft()?.let { "Sleeping in $it min" } ?: "Off"
}

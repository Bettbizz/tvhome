package app.tvhome.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Morning wake-up: at the time you set (every day or weekdays), the TV wakes, says a short morning brief (the day,
 * the weather where you are and a few Kenyan headlines, written by the Space: brain/morning.py) in the free voice,
 * then starts the AI DJ in the genre you chose (or from its last song). Set on the phone (AI DJ > Morning wake-up),
 * with "Try it now" to hear it at once. The alarm is set again after every wake, boot and update.
 */
internal object Morning {
    private const val TAG = "TvDj"
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("morning", Context.MODE_PRIVATE)

    fun settings(ctx: Context): JSONObject = prefs(ctx).let { p ->
        JSONObject().put("on", p.getBoolean("on", false)).put("time", p.getString("time", "06:30"))
            .put("days", p.getString("days", "weekdays")).put("city", p.getString("city", "Nairobi"))
            .put("genre", p.getLong("genre", 0L)).put("name", p.getString("name", ""))
    }

    fun set(ctx: Context, q: Map<String, String>) {
        val e = prefs(ctx).edit()
        q["on"]?.let { e.putBoolean("on", it == "1") }
        q["time"]?.takeIf { Regex("""([01]?\d|2[0-3]):[0-5]\d""").matches(it) }?.let { e.putString("time", it) }
        q["days"]?.takeIf { it == "daily" || it == "weekdays" }?.let { e.putString("days", it) }
        q["city"]?.trim()?.takeIf { it.isNotEmpty() }?.let { e.putString("city", it.take(40)) }
        q["genre"]?.toLongOrNull()?.let { e.putLong("genre", it) }
        q["name"]?.let { e.putString("name", it.trim().take(24)) }
        e.apply()
        schedule(ctx)
    }

    /** The next wake-up time (epoch ms), or 0 when off. */
    fun next(ctx: Context): Long {
        val s = settings(ctx)
        if (!s.getBoolean("on")) return 0
        val (h, m) = s.getString("time").split(":").map { it.toInt() }
        val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        if (c.timeInMillis <= System.currentTimeMillis() + 30_000) c.add(Calendar.DAY_OF_MONTH, 1)
        if (s.getString("days") == "weekdays") while (c.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY || c.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }

    private fun pending(ctx: Context) = PendingIntent.getBroadcast(ctx, 7301, Intent(ctx, MorningReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pending(ctx))
        val at = next(ctx)
        if (at == 0L) { Log.i(TAG, "morning: off"); return }
        try { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx)) }
        catch (_: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx)) }
        Log.i(TAG, "morning: wake-up set for ${java.util.Date(at)}")
    }

    /** The alarm: wake the TV, then the brief and the music. */
    fun fire(ctx: Context) {
        val app = ctx.applicationContext
        schedule(app)                                          // tomorrow's
        Thread {
            Log.i(TAG, "morning: waking the TV")
            TvSystem.rootShell(app, "input keyevent KEYCODE_WAKEUP")
            // the Wi-Fi comes back a little after the screen (WifiKeeper restarts it if it doesn't)
            val until = System.currentTimeMillis() + 90_000
            while (Party.url() == null && System.currentTimeMillis() < until) Thread.sleep(2000)
            main.post { InputSwitchService.goHome() }
            Thread.sleep(3000)
            play(app)
        }.start()
    }

    /** The brief, then the music (also "Try it now" on the phone). Worker thread. */
    fun play(app: Context) {
        if (DjSet.running) { Log.i(TAG, "morning: the AI DJ is already playing"); return }
        val s = settings(app)
        val o = DjBrain.morning(app, s.getString("city"), s.getString("name"))
        val script = o?.optString("script").orEmpty()
        Log.i(TAG, "morning brief: $script")
        val mp3 = script.takeIf { it.isNotBlank() }?.let { DjBrain.speak(app, it, "am_michael") }
        val start = {
            val g = s.getLong("genre")
            if (!DjSet.running) {
                if (g != 0L) DjSet.startGenre(app, g) else DjSet.restart(app)
            }
        }
        if (mp3 == null) { main.post(start); return }
        val f = File(app.cacheDir, "morning.mp3").apply { writeBytes(mp3) }
        main.post { DjVoice.play(listOf(f)) { main.postDelayed(start, 800) } }
    }
}

class MorningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) = Morning.fire(context)
}

package app.tvhome.launcher

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

/**
 * Match reminders: a notification at (or just before) kick-off, with the match title. The kick-off time is parsed
 * from the text PlayFy shows (e.g. "22:30" or "25/10 16H00"); if no time can be read, no reminder is set.
 */
internal object Reminders {
    private const val CHANNEL = "matches"
    const val LEAD_MIN = 2  // notify this many minutes before kick-off

    /** Parse a kick-off time from the match detail/title into an epoch (ms), or null. Assumes the next occurrence. */
    fun parseKickoff(text: String): Long? {
        // dd/mm and a time "16H00" / "16:00"
        val dm = Regex("""\b(\d{1,2})/(\d{1,2})\b""").find(text)
        val tm = Regex("""\b([01]?\d|2[0-3])[:hH.]([0-5]\d)\b""").find(text) ?: return null
        val cal = Calendar.getInstance()
        val hour = tm.groupValues[1].toInt(); val min = tm.groupValues[2].toInt()
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        cal.set(Calendar.HOUR_OF_DAY, hour); cal.set(Calendar.MINUTE, min)
        if (dm != null) {
            cal.set(Calendar.DAY_OF_MONTH, dm.groupValues[1].toInt())
            cal.set(Calendar.MONTH, dm.groupValues[2].toInt() - 1)
        }
        // If the resulting time is in the past, assume it's next day (or next year for a date)
        if (cal.timeInMillis < System.currentTimeMillis()) {
            if (dm != null) cal.add(Calendar.YEAR, 1) else cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    /** Schedule a reminder. Returns the time it will fire, or null if no time could be parsed. */
    fun set(ctx: Context, pkg: String, title: String, text: String): Long? {
        val kickoff = parseKickoff(text) ?: return null
        val fireAt = kickoff - LEAD_MIN * 60_000L
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, ReminderReceiver::class.java)
            .putExtra("pkg", pkg).putExtra("title", title)
        val pi = PendingIntent.getBroadcast(ctx, title.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt.coerceAtLeast(System.currentTimeMillis() + 3000), pi)
        } catch (_: Exception) {
            am.set(AlarmManager.RTC_WAKEUP, fireAt, pi)
        }
        return kickoff
    }

    fun notifyNow(ctx: Context, pkg: String, title: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Match reminders", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(ctx, title.hashCode(),
            ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Kick-off: $title")
            .setContentText("Starting now on ${WatchListen.appLabel(ctx, pkg)} — open it")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(title.hashCode(), n)
    }
}

/** Fires at kick-off; shows the match notification. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        val title = intent.getStringExtra("title") ?: return
        Reminders.notifyNow(ctx, pkg, title)
    }
}

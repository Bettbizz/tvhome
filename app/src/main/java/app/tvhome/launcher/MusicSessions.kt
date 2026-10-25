package app.tvhome.launcher

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * Only here so Android lets the launcher see other apps' media sessions (getActiveSessions needs an enabled
 * notification listener; enabled with adb "cmd notification allow_listener"). It ignores notifications.
 */
class MusicListener : NotificationListenerService()

/** Direct commands to the music app's media session: play a Spotify link (playlist, song) or play from a search. */
internal object MusicSessions {
    private const val TAG = "TvMusic"

    fun controller(ctx: Context, pkg: String? = null): MediaController? = try {
        val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val sessions = msm.getActiveSessions(ComponentName(ctx, MusicListener::class.java))
        sessions.firstOrNull { pkg == null || it.packageName == pkg }
    } catch (e: Exception) {
        Log.w(TAG, "no session access: $e")
        null
    }

    /** false when the session is not reachable (music app closed, or listener access missing). */
    fun playUri(ctx: Context, uri: String, pkg: String = "com.spotify.tv.android"): Boolean {
        val c = controller(ctx, pkg) ?: return false
        c.transportControls.playFromUri(Uri.parse(uri), Bundle())
        return true
    }

    fun playSearch(ctx: Context, query: String, pkg: String = "com.spotify.tv.android"): Boolean {
        val c = controller(ctx, pkg) ?: return false
        c.transportControls.playFromSearch(query, Bundle())
        return true
    }
}

/** adb test hook: am broadcast -a app.tvhome.launcher.MUSIC_CMD --es uri ... | --es search ... (shell only). */
class MusicCmdReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val c = MusicSessions.controller(ctx)
        Log.i("TvMusic", "session=${c?.packageName} actions=${c?.playbackState?.actions} queue=${c?.queue?.size}")
        intent.getStringExtra("uri")?.let { Log.i("TvMusic", "playUri $it -> ${MusicSessions.playUri(ctx, it)}") }
        intent.getStringExtra("search")?.let { Log.i("TvMusic", "playSearch $it -> ${MusicSessions.playSearch(ctx, it)}") }
    }
}

package app.tvhome.launcher

import android.content.Context
import android.util.Log

/**
 * The AI DJ's second deck: a copy of Spotify TV in a hidden Android user ("DjDeck", user 10) logged in to the second
 * account. Background users can't show screens, so its Spotify runs headless: its playback service is started
 * (after a temporary allow-list, since background apps may not start services) and it then shows up as its own
 * Spotify Connect device, which SpotifyApi drives. It runs only during a DJ set and is stopped after, because the
 * TV has 1 GB of memory. Undo everything with: pm remove-user 10.
 */
internal object DjDeck {
    private const val USER = 10
    private const val SPOTIFY = "com.spotify.tv.android"
    private const val SERVICE = "$SPOTIFY/com.spotify.androidtv.medialibraryservice.AndroidTvMediaLibraryService"

    /** Start the hidden user and its Spotify. Worker thread only; true when its Spotify process is up. */
    fun wake(ctx: Context): Boolean {
        val out = TvSystem.rootShell(
            ctx,
            // starting the user and Spotify's service takes 15-20 s on this TV; asked again every 10 s, because a user
            // still shutting down (e.g. just put to sleep) ignores the first request
            "pm list users | grep -q '{$USER:' || exit 3; " +
                "for i in \$(seq 1 60); do " +
                "if [ \$((i % 10)) -eq 1 ]; then am start-user $USER >/dev/null 2>&1; " +
                "cmd deviceidle tempwhitelist -u $USER -d 60000 $SPOTIFY >/dev/null 2>&1; " +
                "am start-service --user $USER -n $SERVICE >/dev/null 2>&1; fi; " +
                "ps -A -o USER,NAME | grep -qE '^u${USER}_[a-z0-9]+ +$SPOTIFY' && echo up && exit 0; sleep 1; done; echo down"
        )
        Log.i("TvDj", "hidden deck: ${out?.trim()}")
        return out?.contains("up") == true
    }

    /** The normal Spotify (deck A) running in the background too: idle Spotify gets closed after an hour. */
    private var browser: android.media.browse.MediaBrowser? = null

    /**
     * Keep the main deck's Spotify from being closed mid-set: Android counts it an idle app ("empty") and kills it after
     * about half an hour, so a changeover finds no device. Connected to its media service (as a remote app would be),
     * it's an app in use. Main thread; while a set runs.
     */
    fun holdMain(ctx: Context) {
        if (browser?.isConnected == true) return
        try { browser?.disconnect() } catch (_: Throwable) {}
        val b = android.media.browse.MediaBrowser(ctx.applicationContext,
            android.content.ComponentName(SPOTIFY, "com.spotify.androidtv.medialibraryservice.AndroidTvMediaLibraryService"),
            object : android.media.browse.MediaBrowser.ConnectionCallback() {
                override fun onConnected() { android.util.Log.i("TvDj", "spotify: held (connected to its media service)") }
                override fun onConnectionFailed() { android.util.Log.w("TvDj", "spotify: its media service refused the connection"); browser = null }
                override fun onConnectionSuspended() { android.util.Log.w("TvDj", "spotify: connection lost"); browser = null }
            }, null)
        browser = b
        try { b.connect() } catch (e: Throwable) { android.util.Log.w("TvDj", "spotify hold: $e"); browser = null }
    }

    fun releaseMain() {
        try { browser?.disconnect() } catch (_: Throwable) {}
        browser = null
    }

    fun wakeMain(ctx: Context) {
        TvSystem.rootShell(
            ctx,
            "ps -A -o USER,NAME | grep -qE '^u0_[a-z0-9]+ +$SPOTIFY' && exit 0; " +
                "cmd deviceidle tempwhitelist -d 60000 $SPOTIFY >/dev/null; am start-service -n $SERVICE >/dev/null 2>&1; " +
                "for i in \$(seq 1 30); do ps -A -o USER,NAME | grep -qE '^u0_[a-z0-9]+ +$SPOTIFY' && exit 0; sleep 1; done"
        )
    }

    /** Everything the AI DJ runs, gone: the engine, the hidden deck and its user, and the main Spotify. */
    fun kill(ctx: Context) {
        TvSystem.rootShell(ctx, "pkill -f 'app.tvhome.launcher.DjEngin[e]'; am stop-user -f $USER; am force-stop $SPOTIFY")
    }

    fun sleep(ctx: Context) {
        TvSystem.shellAsync(ctx, "am stop-user $USER")
    }

    /** Spotify's app uid in the hidden user (for DjEngine's capture), or null when it isn't installed there. */
    fun spotifyUid(ctx: Context): Int? = try {
        val base = ctx.packageManager.getApplicationInfo(SPOTIFY, 0).uid % 100000
        USER * 100000 + base
    } catch (_: Exception) {
        null
    }
}

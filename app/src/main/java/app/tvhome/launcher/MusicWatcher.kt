package app.tvhome.launcher

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.CopyOnWriteArraySet

/** Music apps: a known list plus any app Android lists in its audio category. */
internal object MusicApps {
    private val known = setOf(
        "com.spotify.tv.android",
        "com.spotify.music",
        "com.google.android.youtube.tvmusic",
        "tunein.player",
        "com.soundcloud.android",
        "deezer.android.tv",
        "com.audiomack"
    )
    private val cache = HashMap<String, Boolean>()

    fun isMusic(ctx: Context, pkg: String): Boolean = cache.getOrPut(pkg) {
        pkg in known || try {
            ctx.packageManager.getApplicationInfo(pkg, 0).category == ApplicationInfo.CATEGORY_AUDIO
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * What the music app is playing, checked every 5 s while the screen is on (dumpsys media_session through
 * TvSystem). Listeners (the Continue Listening tile, the floating now-playing tile) get updates on the main thread.
 * latest is null when no music app has a media session.
 */
internal object MusicWatcher {
    @Volatile
    var latest: TvSystem.NowPlaying? = null
        private set

    private val listeners = CopyOnWriteArraySet<(TvSystem.NowPlaying?) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private val tick = object : Runnable {
        override fun run() {
            poll()
            main.postDelayed(this, 5000)
        }
    }

    fun start(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        main.postDelayed(tick, 3000)
    }

    fun addListener(l: (TvSystem.NowPlaying?) -> Unit) {
        listeners.add(l)
        l(latest)
    }

    fun removeListener(l: (TvSystem.NowPlaying?) -> Unit) {
        listeners.remove(l)
    }

    /** Check again soon (after a skip or pause, once the music app has reacted). */
    fun refreshSoon(delayMs: Long = 1200) {
        main.postDelayed({ poll() }, delayMs)
    }

    private fun poll() {
        val ctx = appCtx ?: return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return
        TvSystem.nowPlaying(ctx) { np ->
            val music = np?.takeIf { MusicApps.isMusic(ctx, it.pkg) }
            main.post {
                latest = music
                listeners.forEach { it(music) }
            }
        }
    }
}

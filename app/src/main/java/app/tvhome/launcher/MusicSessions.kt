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

    /** Resume playback on the music app in the background (no window). false if there's no reachable session. */
    fun resume(ctx: Context, pkg: String = "com.spotify.tv.android"): Boolean {
        val c = controller(ctx, pkg) ?: return false
        c.transportControls.play()
        return true
    }

    // SHUFFLE_MODE_NONE = 0, SHUFFLE_MODE_ALL = 1; REPEAT_MODE_NONE/ONE/ALL = 0/1/2. These TransportControls methods
    // are on the platform class only from API 29; called by reflection so the build doesn't depend on them.
    private fun tc(ctx: Context, pkg: String): Any? = controller(ctx, pkg)?.transportControls

    /** Shuffle on/off on the music session. Works in the background (no Spotify window). false if unreachable. */
    fun setShuffle(ctx: Context, on: Boolean, pkg: String = "com.spotify.tv.android"): Boolean {
        val t = tc(ctx, pkg) ?: return false
        return try {
            t.javaClass.getMethod("setShuffleMode", Int::class.javaPrimitiveType).invoke(t, if (on) 1 else 0)
            true
        } catch (e: Exception) {
            Log.w(TAG, "setShuffle: $e"); false
        }
    }

    fun isShuffling(ctx: Context, pkg: String = "com.spotify.tv.android"): Boolean {
        val c = controller(ctx, pkg) ?: return false
        return try {
            (c.javaClass.getMethod("getShuffleMode").invoke(c) as? Int) == 1
        } catch (_: Exception) {
            false
        }
    }

    /** Repeat: 0 none, 1 one track, 2 whole list. Background. */
    fun setRepeat(ctx: Context, mode: Int, pkg: String = "com.spotify.tv.android"): Boolean {
        val t = tc(ctx, pkg) ?: return false
        return try {
            t.javaClass.getMethod("setRepeatMode", Int::class.javaPrimitiveType).invoke(t, mode)
            true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Plays a spotify: link (song or playlist). Spotify's TV app only plays by opening itself, so the app that was in
 * front is brought back once the song has changed (task found with "am stack list", moved with moveTaskToFront).
 */
internal object SpotifyPlay {
    /**
     * Play a playlist with shuffle on. Spotify keeps shuffle across tracks, so once it is playing the whole list
     * shuffles and plays on its own; set it before and again after the playlist opens (Spotify resets it on load).
     */
    fun playShuffled(ctx: Context, uri: String, returnPkg: String?) {
        val app = ctx.applicationContext
        // Open the playlist in Spotify, then let the accessibility helper turn on Smart Shuffle and press Play.
        // (This TV's media session exposes no shuffle control, so Spotify's own button is the only way.)
        TvSystem.shellAsync(app, "am start -a android.intent.action.VIEW -d $uri")
        Tapper.enableSpotifyShuffle(app, returnPkg)
    }

    fun play(ctx: Context, uri: String, returnPkg: String?) {
        val app = ctx.applicationContext
        val before = MusicWatcher.latest?.title
        TvSystem.shellAsync(app, "am start -a android.intent.action.VIEW -d $uri")
        if (returnPkg == null || returnPkg == "com.spotify.tv.android") return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var tries = 0
        fun check() {
            TvSystem.nowPlaying(app) { np ->
                tries++
                when {
                    (np?.title != null && np.title != before && np.playing) || tries >= 16 -> bringBack(app, returnPkg)
                    else -> {
                        // Spotify that was idle sometimes only opens the page the first time: ask once more
                        if (tries == 7) TvSystem.shellAsync(app, "am start -a android.intent.action.VIEW -d $uri")
                        main.postDelayed({ check() }, 700)
                    }
                }
            }
        }
        main.postDelayed({ check() }, 900)
    }

    private const val SPOTIFY = "com.spotify.tv.android"

    /**
     * Green button: play / pause Spotify without opening it. A closed (even force-stopped) Spotify is woken with a
     * Play media key: Android hands it to Spotify's media-button receiver, which reloads the last queue in the
     * background, paused; a second Play on its session then starts it. If no session appears, Spotify is opened.
     */
    fun toggleInBackground(ctx: Context) {
        val app = ctx.applicationContext
        val c = MusicSessions.controller(app, SPOTIFY)
        if (c?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) {
            c.transportControls.pause()
            toast(app, "Spotify paused")
            return
        }
        if (c != null) {
            c.transportControls.play()
            announce(app, 1500)
            return
        }
        val am = app.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
            am.dispatchMediaKeyEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_MEDIA_PLAY))
        }
        toast(app, "Starting Spotify…")
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var tries = 0
        fun check() {
            tries++
            val s = MusicSessions.controller(app, SPOTIFY)
            when {
                s?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING -> announce(app, 0)
                s != null -> { s.transportControls.play(); announce(app, 1500) }
                tries >= 15 -> {
                    toast(app, "Opening Spotify")
                    TvSystem.resumeOrLaunch(app, SPOTIFY)
                }
                else -> main.postDelayed({ check() }, 700)
            }
        }
        main.postDelayed({ check() }, 1200)
    }

    fun openOnScreen(ctx: Context) = TvSystem.resumeOrLaunch(ctx.applicationContext, SPOTIFY)

    private fun announce(app: Context, delayMs: Long) {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val d = MusicSessions.controller(app, SPOTIFY)?.metadata?.description
            toast(app, if (d?.title != null) "Spotify: ${d.title}${d.subtitle?.let { " – $it" } ?: ""}" else "Spotify playing")
        }, delayMs)
    }

    private fun toast(app: Context, text: String) =
        android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_SHORT).show()

    private fun bringBack(ctx: Context, pkg: String) {
        TvSystem.shellAsync(ctx, "am stack list") { out ->
            val id = out?.lines()?.firstOrNull { it.contains("taskId=") && it.contains("$pkg/") }
                ?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toInt() } ?: return@shellAsync
            try {
                (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(id, 0)
            } catch (e: Exception) {
                Log.w("TvMusic", "moveTaskToFront $id: $e")
            }
        }
    }
}

/** adb test hook: am broadcast -a app.tvhome.launcher.MUSIC_CMD --es uri ... | --es search ... (shell only). */
class MusicCmdReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val c = MusicSessions.controller(ctx)
        Log.i("TvMusic", "session=${c?.packageName} actions=${c?.playbackState?.actions} queue=${c?.queue?.size}")
        intent.getStringExtra("uri")?.let { Log.i("TvMusic", "playUri $it -> ${MusicSessions.playUri(ctx, it)}") }
        intent.getStringExtra("search")?.let { Log.i("TvMusic", "playSearch $it -> ${MusicSessions.playSearch(ctx, it)}") }
        intent.getStringExtra("play")?.let { SpotifyPlay.play(ctx, it, intent.getStringExtra("back")) }
        // AI DJ decks: --es djAuth deck:clientId:refreshToken (from spotify-auth.ps1); --es djApi main|hidden checks a
        // deck (account type, devices, and with --es djPlay <spotify:track:..> [--ei djPos <ms>] plays it there)
        intent.getStringExtra("djAuth")?.let { SpotifyApi.save(ctx, it) }
        // AI DJ voice drops: --es voiceKey <ElevenLabs API key> (or "" to remove it)
        if (intent.hasExtra("voiceTest")) DjVoice.test(ctx)
        if (intent.hasExtra("djRestart")) DjSet.restart(ctx)
        if (intent.hasExtra("bpmTest")) Log.i("TvDj", DjSet.bpmTestSummary(ctx))
        intent.getStringExtra("bpmSource")?.let { DjBrain.setBpmSource(ctx, it) }      // deezer | measured
        intent.getStringExtra("voiceOver")?.toDoubleOrNull()?.let { DjSet.setVoiceOverDb(ctx, it.coerceIn(0.0, 15.0)) }        // adb: MusicCmdReceiver --es djRestart 1
        // AI DJ brain service: --es brainUrl https://<space>.hf.space --es brainKey <key>
        if (intent.hasExtra("brainUrl") || intent.hasExtra("brainKey")) {
            DjBrain.set(ctx, intent.getStringExtra("brainUrl"), intent.getStringExtra("brainKey"))
            Log.i("TvDj", "brain set: ${DjBrain.configured(ctx)}"); DjBrain.wake(ctx)
        }
        if (intent.hasExtra("voiceList")) DjVoice.list(ctx)
        intent.getStringExtra("voiceIds")?.let { DjVoice.setVoices(ctx, it); Log.i("TvDj", "voices set: $it") }
        if (intent.hasExtra("voiceKey")) { DjVoice.setKey(ctx, intent.getStringExtra("voiceKey")); Log.i("TvDj", "voice key saved: ${DjVoice.hasKey(ctx)}") }
        intent.getStringExtra("djApi")?.let { deck ->
            val app = ctx.applicationContext
            val uri = intent.getStringExtra("djPlay")
            val pos = intent.getIntExtra("djPos", 0).toLong()
            Thread {
                if (deck == "hidden") Log.i("TvDj", "wake hidden: ${DjDeck.wake(app)}")
                Log.i("TvDj", "$deck product=${SpotifyApi.product(app, deck)}")
                val devs = SpotifyApi.devices(app, deck)
                Log.i("TvDj", "$deck devices=${devs.map { "${it.name}/${it.type}/${it.id.take(8)}/active=${it.active}" }}")
                if (uri != null) {
                    val d = SpotifyApi.tvDevice(app, deck)
                    val t0 = android.os.SystemClock.uptimeMillis()
                    val ok = d != null && SpotifyApi.play(app, deck, d.id, uri, pos)
                    Log.i("TvDj", "$deck play $uri at $pos on ${d?.name} -> $ok in ${android.os.SystemClock.uptimeMillis() - t0} ms")
                }
            }.start()
        }
        // DJ transition test: --es djTest spotify:track:<id> [--ei djCue <ms>]
        intent.getStringExtra("djTest")?.let { DjTest.run(ctx, it, if (intent.hasExtra("djCue")) intent.getIntExtra("djCue", 0) else null) }
        // Self-update token (Updater): --es updateToken <token>, or "" to remove it
        if (intent.hasExtra("updateToken")) Updater.setToken(ctx, intent.getStringExtra("updateToken"))
        // Preload favourites: --es addPlaylist "<link or id>" (several separated by spaces), --es removePlaylist <id>
        intent.getStringExtra("addPlaylist")?.split(" ")?.mapNotNull { Playlists.idFrom(it) }?.forEach { id ->
            Playlists.add(ctx, id)
            Playlists.load(ctx, id) { pl -> Log.i("TvMusic", "added ${pl?.name}: ${pl?.songs?.size} songs") }
        }
        intent.getStringExtra("removePlaylist")?.let { Playlists.idFrom(it)?.let { id -> Playlists.remove(ctx, id) } }
        intent.getStringExtra("mbSearch")?.let { kw ->
            val app = ctx.applicationContext
            Thread {
                android.util.Log.i("TvMbox", "rawSuggest('$kw') = ${MovieBoxApi.rawSuggest(app, kw)?.take(1500)}")
                android.util.Log.i("TvMbox", "rawResult('$kw') = ${MovieBoxApi.rawResult(app, kw)?.take(1500)}")
                val hit = MovieBoxApi.resolve(app, kw)
                android.util.Log.i("TvMbox", "resolve('$kw') = $hit -> ${hit?.let { MovieBoxApi.deepLink(it.subjectId) }}")
            }.start()
        }
        if (intent.hasExtra("mbHome")) {
            val app = ctx.applicationContext
            Thread {
                android.util.Log.i("TvMbox", "trending = ${MovieBoxApi.trending(app).take(8).map { it.title }}")
                android.util.Log.i("TvMbox", "rawHome = ${MovieBoxApi.rawHome(app)?.take(1200)}")
            }.start()
        }
        if (intent.hasExtra("dumpScreen")) InputSwitchService.dumpScreen()
        if (intent.hasExtra("ssNow")) InputSwitchService.forceScreensaver()
        if (intent.hasExtra("home")) InputSwitchService.goHome()
        if (intent.hasExtra("crowd")) InputSwitchService.checkCrowd()
        if (intent.hasExtra("shuffleMethods")) {
            val c = MusicSessions.controller(ctx, "com.spotify.tv.android")
            Log.i("TvMusic", "controller=${c?.packageName}")
            c?.let { ctrl ->
                ctrl.javaClass.methods.filter { it.name.contains("huffle", true) || it.name.contains("epeat", true) }
                    .forEach { Log.i("TvMusic", "controller.${it.name}(${it.parameterTypes.joinToString { p -> p.simpleName }})") }
                ctrl.transportControls.javaClass.methods.filter { it.name.contains("huffle", true) || it.name.contains("epeat", true) }
                    .forEach { Log.i("TvMusic", "tc.${it.name}(${it.parameterTypes.joinToString { p -> p.simpleName }})") }
            }
        }
        if (intent.hasExtra("shuffleOn")) Log.i("TvMusic", "setShuffle(true) -> ${MusicSessions.setShuffle(ctx, true)} now=${MusicSessions.isShuffling(ctx)}")
        intent.getStringExtra("shufflePlay")?.let { SpotifyPlay.playShuffled(ctx, it, intent.getStringExtra("back")) }
        // Select an entry in PlayFy / YouCine as the home screen would: --es tap "<package>|<title>"
        intent.getStringExtra("tap")?.split("|", limit = 2)?.takeIf { it.size == 2 }?.let { Tapper.play(ctx, it[0], it[1]) }
        // Tests: --es searchIn "<pkg>|<query>" ; --es remind "<pkg>|<title>|<text with time>"
        intent.getStringExtra("searchIn")?.split("|", limit = 2)?.takeIf { it.size == 2 }?.let { Tapper.searchIn(ctx, it[0], it[1]) }
        intent.getStringExtra("remind")?.split("|")?.takeIf { it.size >= 3 }?.let {
            Log.i("TvMusic", "remind kickoff=${Reminders.set(ctx, it[0], it[1], it[2])}")
        }
        if (intent.hasExtra("remindNow")) Reminders.notifyNow(ctx, "com.playfy.tv", "Test Match vs Demo")
        intent.getStringExtra("playlist")?.let { id ->
            Playlists.load(ctx, id) { pl -> Log.i("TvMusic", "playlist ${pl?.name}: ${pl?.songs?.size} songs") }
        }
    }
}

package app.tvhome.player

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView

/** Native playback. One stream, hardware decoded, with resume and a readable error screen. */
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_LOGO = "logo"
        const val EXTRA_LIVE = "live"
        const val EXTRA_START_MS = "start_ms"
        private const val TAG = "BizzfyPlayer"
    }

    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var errorView: TextView? = null
    private var url: String = ""
    private var name: String = ""
    private var logo: String? = null
    private var live: Boolean = false
    private var startMs: Long = 0L
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        url = intent.getStringExtra(EXTRA_URL).orEmpty()
        name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        logo = intent.getStringExtra(EXTRA_LOGO)
        live = intent.getBooleanExtra(EXTRA_LIVE, false)
        startMs = intent.getLongExtra(EXTRA_START_MS, 0L)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (url.isBlank()) {
            finish()
            return
        }

        buildScreen()
        open()
    }

    private fun buildScreen() {
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())

        val view = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            controllerShowTimeoutMs = 5000
            controllerHideOnTouch = false
            setShowNextButton(false)
            setShowPreviousButton(false)
            setShowSubtitleButton(true)
        }
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        playerView = view

        val error = TextView(this).apply {
            setTextColor(0xFFFFE0E0.toInt())
            setBackgroundColor(0xCC160A0A.toInt())
            textSize = 16f
            setPadding(48, 36, 48, 36)
            gravity = Gravity.CENTER
            visibility = TextView.GONE
        }
        root.addView(
            error,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        errorView = error

        setContentView(root)
    }

    private fun open() {
        val dataSource = DefaultHttpDataSource.Factory()
            .setUserAgent("BizzfyPlayer/0.1")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(25_000)

        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(name.ifBlank { null })
                    .setArtworkUri(logo?.let { android.net.Uri.parse(it) })
                    .build()
            )
            .build()

        val source: MediaSource = when {
            url.contains(".mpd", ignoreCase = true) ->
                DashMediaSource.Factory(dataSource).createMediaSource(item)
            url.contains("m3u8", ignoreCase = true) || url.contains("m3u", ignoreCase = true) ->
                HlsMediaSource.Factory(dataSource).setAllowChunklessPreparation(true)
                    .createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(dataSource).createMediaSource(item)
        }

        val exo = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Log.e(TAG, "playback failed for $name", error)
                    showError(error)
                }
            })
            setMediaSource(source)
            prepare()
        }

        if (!live && startMs > 5_000L) exo.seekTo(startMs)
        playerView?.player = exo
        player = exo
    }

    private fun showError(error: PlaybackException) {
        val view = errorView ?: return
        val reason = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused it"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "No connection to that server"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "That server timed out"
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "Format not supported"
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> "This TV can't decode that video"
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> "This TV can't decode that video"
            PlaybackException.ERROR_CODE_UNSPECIFIED -> "Playback failed"
            else -> "Playback failed"
        }
        val detail = error.cause?.message ?: error.message ?: ""
        view.text = "$name\n\n$reason\n${detail.take(220)}\n\nBack to exit"
        view.visibility = TextView.VISIBLE
    }

    private fun savePosition() {
        val exo = player ?: return
        if (live) return
        val position = exo.currentPosition
        val duration = exo.duration
        if (position <= 0L) return
        val finished = duration > 0 && position >= duration - 30_000L
        if (finished) {
            prefs.forgetResume(url)
        } else {
            prefs.savePosition(url, position)
            prefs.rememberResume(
                Resume(
                    url = url,
                    name = name,
                    logo = logo,
                    positionMs = position,
                    durationMs = if (duration > 0) duration else 0L,
                    live = false,
                    at = System.currentTimeMillis(),
                )
            )
        }
    }

    override fun onPause() {
        savePosition()
        player?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        playerView?.player = null
        player?.release()
        player = null
        super.onDestroy()
    }
}

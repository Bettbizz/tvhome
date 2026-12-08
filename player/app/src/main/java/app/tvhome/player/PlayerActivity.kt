@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Native playback with a cinematic overlay.
 *
 * All keys are handled by the activity rather than by focusable buttons, which is how
 * TV players behave: the remote is always a transport control, the overlay is a HUD.
 *
 *   OK / play-pause   pause and resume
 *   left / right      -10 s / +10 s (seekable content only)
 *   up / down         show the overlay
 *   back              exit, position saved
 */
class PlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_LOGO = "logo"
        const val EXTRA_LIVE = "live"
        const val EXTRA_START_MS = "start_ms"
        private const val TAG = "BizzfyPlayer"
        private const val SEEK_STEP_MS = 10_000L
        private const val HIDE_AFTER_MS = 4_500L
    }

    private var player: ExoPlayer? = null
    private lateinit var prefs: Prefs
    private var url = ""
    private var name = ""
    private var logo: String? = null
    private var live = false
    private var startMs = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hideJob: Job? = null

    private val playing = mutableStateOf(false)
    private val buffering = mutableStateOf(true)
    private val controls = mutableStateOf(true)
    private val position = mutableStateOf(0L)
    private val duration = mutableStateOf(0L)
    private val buffered = mutableStateOf(0L)
    private val seekHint = mutableStateOf<Long?>(null)
    private val failure = mutableStateOf<String?>(null)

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

        setContent {
            PlayerScreen(
                title = name,
                logo = logo,
                live = live,
                playing = playing.value,
                buffering = buffering.value,
                controls = controls.value,
                position = position.value,
                duration = duration.value,
                buffered = buffered.value,
                seekHint = seekHint.value,
                failure = failure.value,
                playerFactory = { host -> buildPlayerView(host) },
                onPlayerView = { view ->
                    playerView = view
                    player?.let { exo -> view.player = exo }
                },
                onRetry = { restart() },
            )
        }

        open()
        scheduleHide()
    }

    private fun buildPlayerView(host: android.content.Context): PlayerView =
        PlayerView(host).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setKeepContentOnPlayerReset(true)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

    private fun open() {
        val dataSource = DefaultHttpDataSource.Factory()
            .setUserAgent("BizzfyPlayer/0.2")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(25_000)

        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(name.ifBlank { null })
                    .setArtworkUri(logo?.let { android.net.Uri.parse(it) })
                    .build()
            )
            .build()

        val source: MediaSource = when {
            url.contains(".mpd", ignoreCase = true) ->
                DashMediaSource.Factory(dataSource).createMediaSource(item)
            url.contains("m3u8", ignoreCase = true) || url.contains("m3u", ignoreCase = true) ->
                HlsMediaSource.Factory(dataSource)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(dataSource).createMediaSource(item)
        }

        val exo = ExoPlayer.Builder(this).build()
        exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
        exo.setHandleAudioBecomingNoisy(true)
        exo.playWhenReady = true
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering.value = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE
                if (state == Player.STATE_READY) {
                    duration.value = if (exo.isCurrentMediaItemLive) 0L else exo.duration
                    syncPosition()
                }
                if (state == Player.STATE_ENDED) finish()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing.value = isPlaying
                if (isPlaying) {
                    scheduleHide()
                } else {
                    controls.value = true
                    hideJob?.cancel()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "playback failed for $name", error)
                failure.value = reasonFor(error)
                controls.value = true
                hideJob?.cancel()
            }
        })
        exo.setMediaSource(source)
        exo.prepare()

        if (!live && startMs > 5_000L) exo.seekTo(startMs)
        playerView?.player = exo
        player = exo

        scope.launch {
            while (isActive) {
                syncPosition()
                delay(400)
            }
        }
    }

    private var playerView: PlayerView? = null

    private fun restart() {
        failure.value = null
        val exo = player ?: return
        exo.seekTo(if (!live && startMs > 5_000L) startMs else 0L)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun syncPosition() {
        val exo = player ?: return
        position.value = exo.currentPosition.coerceAtLeast(0L)
        val total = exo.duration
        duration.value = if (total > 0) total else 0L
        buffered.value = exo.bufferedPosition.coerceAtLeast(0L)
    }

    private fun toggle() {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_ENDED) {
            exo.seekTo(0)
            exo.play()
        } else if (exo.isPlaying) {
            exo.pause()
        } else {
            exo.play()
        }
        controls.value = true
        scheduleHide()
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        if (!exo.isCurrentMediaItemSeekable) {
            controls.value = true
            scheduleHide()
            return
        }
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, exo.duration.coerceAtLeast(0L))
        exo.seekTo(target)
        position.value = target
        seekHint.value = target
        controls.value = true
        scope.launch {
            delay(900)
            if (seekHint.value == target) seekHint.value = null
        }
        scheduleHide()
    }

    private fun scheduleHide() {
        hideJob?.cancel()
        if (!playing.value || failure.value != null) {
            controls.value = true
            return
        }
        hideJob = scope.launch {
            delay(HIDE_AFTER_MS)
            controls.value = false
        }
    }

    private fun reasonFor(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused this stream"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "No connection to that server"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "That server timed out"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "Format not supported"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> "This TV can't decode that video"
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> "This TV can't decode that video"
        else -> "Playback failed"
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_MULTIPLE) {
            return super.dispatchKeyEvent(event)
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                toggle()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.play()
                controls.value = true
                scheduleHide()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause()
                controls.value = true
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.repeatCount < 6) seekBy(-SEEK_STEP_MS)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.repeatCount < 6) seekBy(SEEK_STEP_MS)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                controls.value = true
                scheduleHide()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (failure.value == null && !controls.value) {
                    controls.value = true
                    scheduleHide()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun savePosition() {
        val exo = player ?: return
        if (live) return
        val at = exo.currentPosition
        val total = exo.duration
        if (at <= 0L) return
        val finished = total > 0 && at >= total - 30_000L
        if (finished) {
            prefs.forgetResume(url)
        } else {
            prefs.savePosition(url, at)
            prefs.rememberResume(
                Resume(
                    url = url,
                    name = name,
                    logo = logo,
                    positionMs = at,
                    durationMs = if (total > 0) total else 0L,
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

@Composable
private fun PlayerScreen(
    title: String,
    logo: String?,
    live: Boolean,
    playing: Boolean,
    buffering: Boolean,
    controls: Boolean,
    position: Long,
    duration: Long,
    buffered: Long,
    seekHint: Long?,
    failure: String?,
    playerFactory: (android.content.Context) -> PlayerView,
    onPlayerView: (PlayerView) -> Unit,
    onRetry: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                playerFactory(context).also { view -> onPlayerView(view) }
            },
            update = { }
        )

        if (failure != null) {
            FailurePanel(title, failure, onRetry)
        } else {
            if (buffering) BufferingMark(Modifier.align(Alignment.Center))
            if (!playing && !buffering && !controls) {
                PauseMark(Modifier.align(Alignment.Center).alpha(0.9f))
            }
            val overlayAlpha by animateFloatAsState(if (controls) 1f else 0f, tween(220))
            if (overlayAlpha > 0.01f) {
                Box(Modifier.fillMaxSize().alpha(overlayAlpha)) {
                    TopScrim(title = title, logo = logo, live = live)
                    BottomBar(
                        live = live,
                        playing = playing,
                        position = position,
                        duration = duration,
                        buffered = buffered,
                        seekHint = seekHint,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopScrim(title: String, logo: String?, live: Boolean) {
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(200.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xE6000000), Color(0xA6000000), Color.Transparent)
                    )
                )
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 44.dp)
                .padding(top = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!logo.isNullOrBlank()) {
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x22FFFFFF))
                        .padding(6.dp)
                ) {
                    coil.compose.AsyncImage(
                        model = logo,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit
                    )
                }
                Spacer(Modifier.width(14.dp))
            }
            Column {
                Text(
                    title.ifBlank { "Playing" },
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(720.dp),
                )
                if (live) {
                    Spacer(Modifier.height(5.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFFFF4D5E)))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "LIVE",
                            color = Color(0xFFFF8A94),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp,
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            ClockText(color = Color(0xCCFFFFFF))
        }
    }
}

@Composable
private fun BottomBar(
    live: Boolean,
    playing: Boolean,
    position: Long,
    duration: Long,
    buffered: Long,
    seekHint: Long?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color(0x99000000), Color(0xE6000000))
                )
            )
            .padding(start = 44.dp, end = 44.dp, bottom = 34.dp, top = 40.dp)
    ) {
        if (!live && duration > 0) {
            val played = (position.toFloat() / duration).coerceIn(0f, 1f)
            val bufferedFraction = (buffered.toFloat() / duration).coerceIn(0f, 1f)
            val playedAnimated by animateFloatAsState(played, tween(300))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0x33FFFFFF))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(bufferedFraction)
                        .fillMaxHeight()
                        .background(Color(0x55FFFFFF))
                )
                Box(
                    Modifier
                        .fillMaxWidth(playedAnimated)
                        .fillMaxHeight()
                        .background(Palette.Accent)
                )
            }
            Spacer(Modifier.height(12.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!live) {
                SeekPill("−10s")
                Spacer(Modifier.width(10.dp))
            }
            TransportMark(playing = playing)
            if (!live) {
                Spacer(Modifier.width(10.dp))
                SeekPill("+10s")
            }
            Spacer(Modifier.width(18.dp))
            if (live) {
                Text(
                    "Live channel",
                    color = Color(0xCCFFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                val label = seekHint?.let { formatClock(it) } ?: formatClock(position)
                Text(
                    "$label  /  ${formatClock(duration)}",
                    color = Color(0xE6FFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.width(18.dp))
                Text(
                    if (seekHint != null) "seeking…" else remainingLabel(position, duration),
                    color = Color(0x99FFFFFF),
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (live) "OK play/pause  ·  BACK exit" else "OK play/pause  ·  ◀ ▶ 10s  ·  BACK exit",
                color = Color(0x88FFFFFF),
                fontSize = 11.sp,
            )
        }
    }
}

private fun remainingLabel(position: Long, duration: Long): String {
    val left = (duration - position).coerceAtLeast(0L)
    return if (left > 3_600_000L) "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m left"
    else "${left / 60_000L}m left"
}

@Composable
private fun SeekPill(label: String) {
    Box(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(Color(0x26FFFFFF))
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Color(0xE6FFFFFF),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun TransportMark(playing: Boolean) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color(0x26FFFFFF)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            if (playing) {
                val barWidth = size.width * 0.26f
                drawRect(Color.White, Offset(0f, 0f), Size(barWidth, size.height))
                drawRect(
                    Color.White,
                    Offset(size.width - barWidth, 0f),
                    Size(barWidth, size.height)
                )
            } else {
                playTriangle(this, Color.White)
            }
        }
    }
}

@Composable
private fun PauseMark(modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(76.dp)
            .clip(CircleShape)
            .background(Color(0x4D000000)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(26.dp)) { playTriangle(this, Color.White) }
    }
}

@Composable
private fun BufferingMark(modifier: Modifier = Modifier) {
    val pulse = rememberInfiniteTransition(label = "buffer")
    val alpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "alpha",
    )
    Box(
        modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(Color(0x33000000)),
        contentAlignment = Alignment.Center
    ) {
        Text("⋯", color = Color.White.copy(alpha = alpha), fontSize = 26.sp)
    }
}

private fun playTriangle(scope: DrawScope, color: Color) {
    val path = Path().apply {
        moveTo(scope.size.width * 0.14f, 0f)
        lineTo(scope.size.width, scope.size.height / 2f)
        lineTo(scope.size.width * 0.14f, scope.size.height)
        close()
    }
    scope.drawPath(path, color)
}

@Composable
private fun FailurePanel(title: String, reason: String, onRetry: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    listOf(Color(0xFF101722), Palette.Background)
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title.ifBlank { "This stream" },
                color = Palette.Text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(reason, color = Palette.Danger, fontSize = 15.sp)
            Spacer(Modifier.height(6.dp))
            PillButton("Try again", onClick = onRetry)
            Text(
                "BACK returns to the channel list",
                color = Palette.Muted,
                fontSize = 12.sp,
            )
        }
    }
}

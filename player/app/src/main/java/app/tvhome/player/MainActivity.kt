@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen(val label: String) {
    HOME("Home"),
    LIVE("Live TV"),
    GUIDE("Guide"),
    BROWSER("Browser"),
    SETTINGS("Settings"),
}

/** Everything the UI reads. Settings live on the TV; nothing is compiled into the APK. */
class AppState(val ctx: Context) {

    val prefs = Prefs(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var screen by mutableStateOf(Screen.HOME)
    var channels by mutableStateOf<List<Channel>>(emptyList())
    var programmes by mutableStateOf<Map<String, List<Programme>>>(emptyMap())
    var resumes by mutableStateOf<List<Resume>>(emptyList())
    var playlistUrl by mutableStateOf(prefs.playlistUrl)
    var epgUrl by mutableStateOf(prefs.epgUrl)
    var busy by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    var errorNote by mutableStateOf<String?>(null)
    var stamp by mutableStateOf(0)
    var group by mutableStateOf("All")
    var editing by mutableStateOf<EditTarget?>(null)
    var editValue by mutableStateOf("")

    fun go(target: Screen) {
        screen = target
    }

    fun load() {
        resumes = prefs.resumeList()
        if (Library.loadCache(ctx)) channels = Library.channels
        if (channels.isEmpty() && playlistUrl.isNotBlank()) {
            refreshPlaylist()
        } else if (channels.isNotEmpty()) {
            status = "${channels.size} channels from cache"
            if (programmes.isEmpty()) refreshEpg()
        }
    }

    fun refreshPlaylist() {
        if (busy) return
        if (playlistUrl.isBlank()) {
            errorNote = "Set a playlist URL first"
            return
        }
        busy = true
        errorNote = null
        status = "Loading playlist…"
        scope.launch {
            val failure = Library.refreshPlaylist(ctx, playlistUrl)
            channels = Library.channels
            busy = false
            if (failure == null) {
                status = "${channels.size} channels loaded"
                refreshEpg()
            } else {
                errorNote = "Playlist failed: $failure"
                status = null
            }
        }
    }

    fun refreshEpg() {
        if (epgUrl.isBlank()) return
        scope.launch {
            status = "Loading guide…"
            val wanted = channels.map { it.id }.toSet()
            val failure = Library.refreshEpg(ctx, epgUrl, wanted)
            programmes = Library.programmes
            status = when {
                failure != null -> "${channels.size} channels · guide failed"
                programmes.isEmpty() -> "${channels.size} channels · guide has no matching ids"
                else -> "${channels.size} channels · guide ready"
            }
            errorNote = failure?.let { "Guide failed: $it" } ?: errorNote
        }
    }

    fun onReturn() {
        resumes = prefs.resumeList()
        stamp++
    }

    fun now(channel: Channel): Programme? {
        val t = System.currentTimeMillis()
        return programmes[channel.id]?.firstOrNull { t in it.start until it.stop }
    }

    fun next(channel: Channel): Programme? {
        val t = System.currentTimeMillis()
        return programmes[channel.id]?.firstOrNull { it.start > t }
    }

    fun toggleFavourite(channel: Channel) {
        prefs.toggleFavourite(channel.url)
        stamp++
    }

    fun isFavourite(channel: Channel): Boolean = prefs.isFavourite(channel.url)

    fun play(channel: Channel) {
        val live = !channel.isVod
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_URL, channel.url)
            putExtra(PlayerActivity.EXTRA_NAME, channel.name)
            putExtra(PlayerActivity.EXTRA_LOGO, channel.logo)
            putExtra(PlayerActivity.EXTRA_LIVE, live)
            putExtra(PlayerActivity.EXTRA_START_MS, prefs.position(channel.url))
        }
        ctx.startActivity(intent)
    }

    fun resumePlay(entry: Resume) {
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_URL, entry.url)
            putExtra(PlayerActivity.EXTRA_NAME, entry.name)
            putExtra(PlayerActivity.EXTRA_LOGO, entry.logo)
            putExtra(PlayerActivity.EXTRA_LIVE, entry.live)
            putExtra(PlayerActivity.EXTRA_START_MS, entry.positionMs)
        }
        ctx.startActivity(intent)
    }

    fun openBrowser(rawUrl: String) {
        val url = when {
            rawUrl.isBlank() -> return
            rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
            else -> "https://$rawUrl"
        }
        prefs.browserUrl = url
        prefs.addBookmark(url)
        stamp++
        ctx.startActivity(Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, url))
    }

    fun beginEdit(target: EditTarget) {
        editValue = when (target) {
            EditTarget.PLAYLIST -> playlistUrl
            EditTarget.EPG -> epgUrl
            EditTarget.BROWSER -> prefs.browserUrl
        }
        editing = target
    }

    fun commitEdit() {
        val target = editing ?: return
        val value = editValue.trim()
        when (target) {
            EditTarget.PLAYLIST -> {
                playlistUrl = value
                prefs.playlistUrl = value
            }
            EditTarget.EPG -> {
                epgUrl = value
                prefs.epgUrl = value
            }
            EditTarget.BROWSER -> prefs.browserUrl = value
        }
        editing = null
        editValue = ""
        if (target == EditTarget.PLAYLIST) refreshPlaylist()
        if (target == EditTarget.EPG) refreshEpg()
    }

    /** True when the back key was consumed by the app (an overlay or a non-home screen). */
    fun handleBack(): Boolean {
        if (editing != null) {
            editing = null
            return true
        }
        if (screen != Screen.HOME) {
            screen = Screen.HOME
            return true
        }
        return false
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var app: AppState

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppState(this)
        setContent { PlayerApp(app) }
        applyIntent(intent)
        app.load()
    }

    /**
     * Lets the app be configured and driven over adb, which is the fastest way to test
     * on the TV without typing a playlist URL with the remote:
     *
     *   adb shell am start -n app.tvhome.player/.MainActivity \
     *     --es playlist "http://host/playlist.m3u" --es epg "http://host/guide.xml.gz"
     */
    private fun applyIntent(intent: Intent?) {
        intent ?: return
        val playlist = intent.getStringExtra("playlist")
        val epg = intent.getStringExtra("epg")
        var touched = false
        if (!playlist.isNullOrBlank()) {
            app.playlistUrl = playlist.trim()
            app.prefs.playlistUrl = playlist.trim()
            touched = true
        }
        if (!epg.isNullOrBlank()) {
            app.epgUrl = epg.trim()
            app.prefs.epgUrl = epg.trim()
            touched = true
        }
        if (touched) app.refreshPlaylist()

        val play = intent.getStringExtra("play") ?: intent.dataString
        if (!play.isNullOrBlank()) {
            val name = intent.getStringExtra("name") ?: play.substringAfterLast('/')
            val live = intent.getBooleanExtra("live", !play.contains(".mp4"))
            startActivity(
                Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_URL, play)
                    putExtra(PlayerActivity.EXTRA_NAME, name)
                    putExtra(PlayerActivity.EXTRA_LIVE, live)
                }
            )
        }

        val open = intent.getStringExtra("open")
        if (!open.isNullOrBlank()) app.openBrowser(open)
    }

    override fun onResume() {
        super.onResume()
        if (::app.isInitialized) app.onReturn()
    }

    @Deprecated("TV remotes only send back; the app decides where it goes")
    override fun onBackPressed() {
        if (::app.isInitialized && app.handleBack()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
}

@Composable
fun PlayerApp(app: AppState) {
    AppBackground {
        val editing = app.editing
        if (editing != null) {
            EditOverlay(app, editing)
        } else {
            Row(Modifier.fillMaxSize()) {
                SideRail(current = app.screen, onSelect = { app.go(it) })
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    when (app.screen) {
                        Screen.HOME -> HomeScreen(app)
                        Screen.LIVE -> LiveScreen(app)
                        Screen.GUIDE -> GuideScreen(app)
                        Screen.BROWSER -> BrowserScreen(app)
                        Screen.SETTINGS -> SettingsScreen(app)
                    }
                }
            }
        }
    }
}

@Composable
private fun EditOverlay(app: AppState, target: EditTarget) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(target) {
        runCatching { focus.requestFocus() }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF207090D)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(880.dp)
                .focusRequester(focus)
                .focusable(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = target.title,
                color = Palette.Accent,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp),
            )
            TvKeyboard(
                value = app.editValue,
                onValue = { app.editValue = it },
                onDone = { app.commitEdit() },
                onCancel = { app.editing = null },
            )
            Text(
                "Back closes the keyboard without saving.",
                color = Palette.Muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** Shared page frame: focus lands on the page so the remote can move into the rows. */
@Composable
private fun ScreenScaffold(content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 24.dp, end = 28.dp, bottom = 22.dp)
            .focusRequester(focus)
            .focusable(),
        contentPadding = PaddingValues(bottom = 20.dp),
        content = content,
    )
}

@Composable
private fun HomeScreen(app: AppState) {
    val resumes = app.resumes
    val favourites = app.channels.filter { app.isFavourite(it) }
    val recent = app.channels.take(14)
    val hero = resumes.firstOrNull()

    val body: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item {
            Row(verticalAlignment = Alignment.Bottom) {
                Header(
                    title = "Bizzfy Player",
                    subtitle = if (app.channels.isEmpty()) "No playlist yet" else "${app.channels.size} channels · ${Xmltv.clock(System.currentTimeMillis())}"
                )
            }
        }

        if (app.channels.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Palette.Surface)
                        .padding(22.dp)
                        .width(720.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Point it at your playlist",
                        color = Palette.Text,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Add your IPTV playlist URL (M3U) and guide URL (XMLTV) in Settings. " +
                            "You can also push them over adb:\n\n" +
                            "adb shell am start -n app.tvhome.player/.MainActivity \\\n" +
                            "  --es playlist \"http://host/playlist.m3u\" \\\n" +
                            "  --es epg \"http://host/guide.xml.gz\"",
                        color = Palette.Muted,
                        fontSize = 14.sp,
                    )
                    ActionButton("Open Settings") { app.go(Screen.SETTINGS) }
                }
            }
        }

        if (hero != null) {
            item {
                Box(
                    modifier = Modifier
                        .padding(top = 14.dp, start = 8.dp)
                        .fillMaxWidth()
                        .height(190.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(Palette.SurfaceHigh, Palette.Surface, Palette.Background)
                            )
                        )
                        .padding(26.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("KEEP WATCHING", color = Palette.Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        Text(
                            hero.name,
                            color = Palette.Text,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "Stopped at ${formatClock(hero.positionMs)}",
                            color = Palette.Muted,
                            fontSize = 14.sp,
                        )
                        ActionButton("Resume from ${formatClock(hero.positionMs)}") { app.resumePlay(hero) }
                    }
                }
            }
        }

        if (resumes.isNotEmpty()) {
            item {
                RowTitle("Continue watching")
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    items(resumes, key = { it.url }) { entry ->
                        ResumeCard(
                            resume = entry,
                            onClick = { app.resumePlay(entry) },
                            onLongClick = {
                                app.prefs.forgetResume(entry.url)
                                app.onReturn()
                            },
                        )
                    }
                }
            }
        }

        if (favourites.isNotEmpty()) {
            item {
                RowTitle("Favourites")
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    items(favourites, key = { it.url }) { channel ->
                        ChannelCard(
                            channel = channel,
                            programme = app.now(channel),
                            favourite = true,
                            onNow = app.now(channel)?.title,
                            onClick = { app.play(channel) },
                            onLongClick = { app.toggleFavourite(channel) },
                        )
                    }
                }
            }
        }

        if (recent.isNotEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RowTitle("Live TV")
                    Spacer(Modifier.weight(1f))
                    ActionButton("All ${app.channels.size} channels", primary = false) {
                        app.go(Screen.LIVE)
                    }
                }
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    items(recent, key = { it.url }) { channel ->
                        ChannelCard(
                            channel = channel,
                            programme = app.now(channel),
                            favourite = app.isFavourite(channel),
                            onNow = app.now(channel)?.title,
                            onClick = { app.play(channel) },
                            onLongClick = { app.toggleFavourite(channel) },
                        )
                    }
                }
            }
        }

        if (app.channels.isNotEmpty()) {
            item {
                RowTitle("How it works")
                Column(modifier = Modifier.padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Tip("OK plays · long OK adds to Favourites")
                    Tip("Guide shows now/next when your XMLTV ids match the playlist tvg-id")
                    Tip("Browser opens any site you type, with D-pad focus")
                    Tip("Settings shows what this TV can decode in hardware")
                }
            }
        }
    }

    ScreenScaffold(body)
}

@Composable
private fun Tip(text: String) {
    Text("·  $text", color = Palette.Muted, fontSize = 13.sp)
}

@Composable
private fun LiveScreen(app: AppState) {
    val groups = remember(app.channels) {
        listOf("All") + app.channels.map { it.group }.distinct().sorted()
    }
    val visible = if (app.group == "All") app.channels else app.channels.filter { it.group == app.group }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Column(Modifier.fillMaxSize().padding(top = 24.dp, end = 26.dp)) {
        Header("Live TV", "${app.channels.size} channels · long OK favourites")
        LazyRow(
            modifier = Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            items(groups) { name ->
                GroupChip(name, app.group == name) { app.group = name }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(210.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 14.dp)
                .focusRequester(focus)
                .focusable(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        ) {
            gridItems(visible, key = { it.url }) { channel ->
                ChannelCard(
                    channel = channel,
                    programme = app.now(channel),
                    favourite = app.isFavourite(channel),
                    onNow = app.now(channel)?.title,
                    onClick = { app.play(channel) },
                    onLongClick = { app.toggleFavourite(channel) },
                )
            }
        }
    }
}

@Composable
private fun GroupChip(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(
                when {
                    selected -> Palette.Accent
                    focused -> Palette.SurfaceHigh
                    else -> Palette.Surface
                }
            )
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(18.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Color(0xFF04150F) else Palette.Text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun GuideScreen(app: AppState) {
    val withGuide = app.channels.filter { !app.programmes[it.id].isNullOrEmpty() }
    val list = if (withGuide.isEmpty()) app.channels.take(60) else withGuide.take(80)

    val body: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item {
            Header(
                "Guide",
                if (app.programmes.isEmpty()) {
                    "No guide loaded. Add an XMLTV URL in Settings."
                } else {
                    "${app.programmes.size} channels with listings · ${Xmltv.clock(System.currentTimeMillis())}"
                }
            )
        }
        items(list, key = { it.url }) { channel ->
            GuideRow(app, channel)
        }
    }
    ScreenScaffold(body)
}

@Composable
private fun GuideRow(app: AppState, channel: Channel) {
    var focused by remember { mutableStateOf(false) }
    val now = app.now(channel)
    val next = app.next(channel)
    val clock = System.currentTimeMillis()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp, horizontal = 8.dp)
            .height(72.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) Palette.SurfaceHigh else Palette.Surface)
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = { app.play(channel) }, onLongClick = { app.play(channel) })
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(190.dp)) {
            Text(
                channel.name,
                color = Palette.Text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(channel.group, color = Palette.Muted, fontSize = 11.sp, maxLines = 1)
        }
        Column(Modifier.weight(1f)) {
            Text(
                now?.title ?: "No listing",
                color = if (now != null) Palette.Text else Palette.Muted,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (now != null) {
                Spacer(Modifier.height(6.dp))
                val span = (now.stop - now.start).coerceAtLeast(1)
                val fraction = ((clock - now.start).toFloat() / span).coerceIn(0f, 1f)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0x22FFFFFF))
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(fraction)
                            .fillMaxHeight()
                            .background(Palette.Accent)
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "${Xmltv.clock(now.start)}–${Xmltv.clock(now.stop)}" +
                        (next?.let { "   ·   next ${Xmltv.clock(it.start)} ${it.title}" } ?: ""),
                    color = Palette.Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BrowserScreen(app: AppState) {
    val bookmarks = app.prefs.bookmarks()
    val body: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item {
            Header("Browser", "A plain WebView you point at any site. D-pad moves focus, MENU opens the address bar.")
        }
        item {
            Row(
                modifier = Modifier.padding(start = 8.dp, top = 12.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(Modifier.width(560.dp)) {
                    SettingField(
                        label = "Address",
                        value = app.prefs.browserUrl,
                        empty = "https://…",
                        onClick = { app.beginEdit(EditTarget.BROWSER) },
                    )
                }
                ActionButton("Open") { app.openBrowser(app.prefs.browserUrl) }
            }
        }
        if (bookmarks.isNotEmpty()) {
            item { RowTitle("Recent sites") }
            items(bookmarks, key = { it }) { url ->
                var focused by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                        .height(48.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(if (focused) Palette.SurfaceHigh else Palette.Surface)
                        .border(
                            width = if (focused) 2.dp else 0.dp,
                            color = if (focused) Palette.Accent else Color.Transparent,
                            shape = RoundedCornerShape(11.dp)
                        )
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .combinedClickable(
                            onClick = { app.openBrowser(url) },
                            onLongClick = {
                                app.prefs.removeBookmark(url)
                                app.stamp++
                            }
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        url,
                        color = Palette.Text,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text("OK opens · hold OK removes", color = Palette.Muted, fontSize = 11.sp)
                }
            }
        }
        item {
            Column(Modifier.padding(start = 8.dp, top = 18.dp)) {
                RowTitle("Why a browser tab and not a scraper")
                Text(
                    "The app plays sources you give it: playlists, files, media servers. " +
                        "The browser tab is for sites you want to open yourself — it does not " +
                        "extract or hand off any stream URLs.",
                    color = Palette.Muted,
                    fontSize = 13.sp,
                    modifier = Modifier.width(760.dp),
                )
            }
        }
    }
    ScreenScaffold(body)
}

@Composable
private fun SettingsScreen(app: AppState) {
    var device by remember { mutableStateOf<List<DeviceInfo.Line>>(emptyList()) }
    LaunchedEffect(Unit) {
        device = withContext(Dispatchers.Default) { DeviceInfo.overview(app.ctx) + DeviceInfo.codecs() }
    }

    val body: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item { Header("Settings", "Everything is stored on this TV only.") }
        item {
            Column(Modifier.padding(start = 8.dp, top = 14.dp).width(760.dp)) {
                SettingField(
                    label = "Playlist URL (M3U / M3U8)",
                    value = app.playlistUrl,
                    empty = "http://your-provider/playlist.m3u",
                    onClick = { app.beginEdit(EditTarget.PLAYLIST) },
                )
                SettingField(
                    label = "Guide URL (XMLTV .xml or .xml.gz)",
                    value = app.epgUrl,
                    empty = "http://your-provider/guide.xml.gz",
                    onClick = { app.beginEdit(EditTarget.EPG) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionButton(if (app.busy) "Working…" else "Reload playlist") { app.refreshPlaylist() }
                    ActionButton("Reload guide", primary = false) { app.refreshEpg() }
                    ActionButton("Open browser", primary = false) { app.go(Screen.BROWSER) }
                }
                Spacer(Modifier.height(10.dp))
                Text(app.status ?: "", color = Palette.Muted, fontSize = 12.sp)
                app.errorNote?.let {
                    Text(it, color = Palette.Danger, fontSize = 12.sp)
                }
            }
        }
        item { RowTitle("This TV") }
        items(device) { line ->
            KeyValue(line.label, line.value, line.warn)
        }
        item {
            Column(Modifier.padding(start = 8.dp, top = 16.dp, bottom = 8.dp)) {
                Text(
                    "Codec lines marked HW decode on this box. A channel that stutters is usually " +
                        "software-decoded video or a source that needs more than your Wi-Fi gives it.",
                    color = Palette.Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.width(760.dp),
                )
            }
        }
    }
    ScreenScaffold(body)
}

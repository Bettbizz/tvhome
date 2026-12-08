@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
            status = "${channels.size} channels · ready"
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
                status = "${channels.size} channels · ready"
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
                failure != null -> "${channels.size} channels · guide unavailable"
                programmes.isEmpty() -> "${channels.size} channels · no guide match"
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
        ctx.startActivity(
            Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_URL, channel.url)
                putExtra(PlayerActivity.EXTRA_NAME, channel.name)
                putExtra(PlayerActivity.EXTRA_LOGO, channel.logo)
                putExtra(PlayerActivity.EXTRA_LIVE, live)
                putExtra(PlayerActivity.EXTRA_START_MS, prefs.position(channel.url))
            }
        )
    }

    fun resumePlay(entry: Resume) {
        ctx.startActivity(
            Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_URL, entry.url)
                putExtra(PlayerActivity.EXTRA_NAME, entry.name)
                putExtra(PlayerActivity.EXTRA_LOGO, entry.logo)
                putExtra(PlayerActivity.EXTRA_LIVE, entry.live)
                putExtra(PlayerActivity.EXTRA_START_MS, entry.positionMs)
            }
        )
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

    /** True when the back key was consumed by the app. */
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
     * Configure and drive the app over adb:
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
        var splash by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) {
            delay(1200)
            splash = false
        }
        val splashAlpha by animateFloatAsState(if (splash) 1f else 0f, tween(700))
        val editing = app.editing

        Box(Modifier.fillMaxSize()) {
            if (editing != null) {
                EditOverlay(app, editing)
            } else {
                Box(Modifier.fillMaxSize()) {
                    when (app.screen) {
                        Screen.HOME -> HomeScreen(app)
                        Screen.LIVE -> LiveScreen(app)
                        Screen.GUIDE -> GuideScreen(app)
                        Screen.BROWSER -> BrowserScreen(app)
                        Screen.SETTINGS -> SettingsScreen(app)
                    }
                    TopBar(
                        current = app.screen,
                        onSelect = { app.go(it) },
                        subtitle = app.status,
                    )
                }
            }

            if (splashAlpha > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = splashAlpha }
                        .background(Palette.Background),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        BrandMark()
                        Spacer(Modifier.height(14.dp))
                        Text(
                            "P L A Y E R",
                            color = Palette.Muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 3.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditOverlay(app: AppState, target: EditTarget) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(target) { runCatching { focus.requestFocus() } }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF205070A)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(820.dp)
                .focusRequester(focus)
                .focusable(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = target.title.uppercase(),
                color = Palette.Accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
                modifier = Modifier.padding(start = 2.dp),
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
            )
        }
    }
}

@Composable
private fun PageScroll(
    topInset: Int = 96,
    focusAtStart: Boolean = true,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    val focus = remember { FocusRequester() }
    if (focusAtStart) {
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable(),
        contentPadding = PaddingValues(top = topInset.dp, bottom = 30.dp),
        content = content,
    )
}

@Composable
private fun HomeScreen(app: AppState) {
    val resumes = app.resumes
    val favourites = app.channels.filter { app.isFavourite(it) }
    val recent = app.channels.take(16)
    val hero = favourites.firstOrNull() ?: app.channels.firstOrNull()
    val heroNow = hero?.let { app.now(it) }
    val heroNext = hero?.let { app.next(it) }
    val loading = app.busy && app.channels.isEmpty()
    val groups = app.channels
        .groupBy { it.group }
        .map { entry -> entry.key to entry.value.size }
        .sortedByDescending { it.second }
        .take(8)

    // Launches with something focused: the primary action, not an empty page.
    val heroFocus = remember { FocusRequester() }
    LaunchedEffect(hero?.url) {
        delay(120)
        runCatching { heroFocus.requestFocus() }
    }

    val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        if (hero != null) {
            item {
                HeroPanel(
                    kicker = if (favourites.isNotEmpty()) {
                        "Favourite · ${hero.group}"
                    } else {
                        "Live now · ${hero.group}"
                    },
                    title = hero.name,
                    meta = when {
                        heroNow != null ->
                            "${Xmltv.clock(heroNow.start)}–${Xmltv.clock(heroNow.stop)}   ·   ${heroNow.title}" +
                                (heroNext?.let { "   ·   next ${it.title}" } ?: "")
                        else -> "Press play to tune in · long OK adds it to Favourites"
                    },
                    artwork = hero.logo,
                    onPrimary = { app.play(hero) },
                    primaryLabel = "Play",
                    secondaryLabel = "Full guide",
                    onSecondary = { app.go(Screen.GUIDE) },
                    primaryFocus = heroFocus,
                )
            }
        } else {
            item {
                HeroPanel(
                    kicker = if (loading) "Getting ready" else "Welcome",
                    title = if (loading) "Loading your channels…" else "Your TV, your sources",
                    meta = "Playlist, guide, resume, favourites and a browser — in one native player.",
                    artwork = null,
                    onPrimary = { app.go(Screen.SETTINGS) },
                    primaryLabel = "Set up playlist",
                    secondaryLabel = "Open browser",
                    onSecondary = { app.go(Screen.BROWSER) },
                    primaryFocus = heroFocus,
                )
            }
        }

        if (loading) {
            item { SectionHeader("Channels") }
            item { SkeletonRow() }
            item { SkeletonRow() }
        }

        if (resumes.isNotEmpty()) {
            item { SectionHeader("Continue watching") }
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(horizontal = 48.dp),
                ) {
                    items(resumes, key = { it.url }) { entry ->
                        MediaCard(
                            title = entry.name,
                            subtitle = "Resume · ${formatClock(entry.positionMs)}" +
                                if (entry.durationMs > 0) " of ${formatClock(entry.durationMs)}" else "",
                            artwork = entry.logo,
                            progress = if (entry.durationMs > 0) {
                                (entry.positionMs.toFloat() / entry.durationMs).coerceIn(0.02f, 1f)
                            } else {
                                null
                            },
                            badge = "RESUME",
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
            item { SectionHeader("Favourites") }
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(horizontal = 48.dp),
                ) {
                    items(favourites, key = { it.url }) { channel ->
                        MediaCard(
                            title = channel.name,
                            subtitle = app.now(channel)?.title ?: channel.group,
                            artwork = channel.logo,
                            onClick = { app.play(channel) },
                            onLongClick = { app.toggleFavourite(channel) },
                        )
                    }
                }
            }
        }

        if (groups.size > 1) {
            item { SectionHeader("Browse by group") }
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(horizontal = 48.dp),
                ) {
                    items(groups) { entry ->
                        GroupTile(
                            name = entry.first,
                            count = entry.second,
                            onClick = {
                                app.group = entry.first
                                app.go(Screen.LIVE)
                            },
                        )
                    }
                }
            }
        }

        if (recent.isNotEmpty()) {
            item {
                SectionHeader(
                    title = "Live TV",
                    trailing = "All ${app.channels.size}",
                    onTrailing = { app.go(Screen.LIVE) }
                )
            }
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(horizontal = 48.dp),
                ) {
                    items(recent, key = { it.url }) { channel ->
                        MediaCard(
                            title = channel.name,
                            subtitle = app.now(channel)?.title ?: channel.group,
                            artwork = channel.logo,
                            onClick = { app.play(channel) },
                            onLongClick = { app.toggleFavourite(channel) },
                        )
                    }
                }
            }
        }

        item { SectionHeader("Good to know") }
        item {
            Row(
                modifier = Modifier.padding(horizontal = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                TipCard("Remote", "OK plays · hold OK favourites a channel or clears a resume")
                TipCard("Guide", "Now/next appears when your XMLTV ids match the playlist tvg-id")
                TipCard("Decoding", "Settings lists what this TV decodes in hardware")
            }
        }
    }

    PageScroll(topInset = 0, focusAtStart = false, content = content)
}

@Composable
private fun TipCard(title: String, body: String) {
    Column(
        modifier = Modifier
            .width(300.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.Surface)
            .border(1.dp, Palette.Faint, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(body, color = Palette.Muted, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LiveScreen(app: AppState) {
    val groups = remember(app.channels) {
        listOf("All") + app.channels.map { it.group }.distinct().sorted()
    }
    val visible = if (app.group == "All") app.channels else app.channels.filter { it.group == app.group }
    val focus = remember { FocusRequester() }
    LaunchedEffect(app.group) { runCatching { focus.requestFocus() } }

    Column(Modifier.fillMaxSize().padding(top = 96.dp)) {
        PageHeader(
            "Live TV",
            if (app.channels.isEmpty()) "No playlist yet — add one in Settings" else "${app.channels.size} channels"
        )
        LazyRow(
            modifier = Modifier.padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 48.dp),
        ) {
            items(groups) { name ->
                Chip(name, app.group == name) { app.group = name }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(210.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 16.dp)
                .focusRequester(focus)
                .focusable(),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            contentPadding = PaddingValues(start = 48.dp, end = 48.dp, bottom = 40.dp),
        ) {
            gridItems(visible, key = { it.url }) { channel ->
                MediaCard(
                    title = channel.name,
                    subtitle = app.now(channel)?.title ?: channel.group,
                    artwork = channel.logo,
                    onClick = { app.play(channel) },
                    onLongClick = { app.toggleFavourite(channel) },
                    width = 210.dp,
                )
            }
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.04f else 1f, tween(120))
    Box(
        modifier = Modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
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
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Color(0xFF05070A) else Palette.Text,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun GuideScreen(app: AppState) {
    val withGuide = app.channels.filter { !app.programmes[it.id].isNullOrEmpty() }
    val list = if (withGuide.isEmpty()) app.channels.take(60) else withGuide.take(90)

    val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item {
            PageHeader(
                "Guide",
                if (app.programmes.isEmpty()) {
                    "No listings yet — add an XMLTV URL in Settings"
                } else {
                    "${app.programmes.size} channels with listings"
                }
            )
        }
        items(list, key = { it.url }) { channel ->
            GuideRow(app, channel)
        }
    }
    PageScroll(topInset = 96, content = content)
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
            .padding(horizontal = 48.dp, vertical = 4.dp)
            .height(74.dp)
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
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(210.dp)) {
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
                Spacer(Modifier.height(5.dp))
                Text(
                    "${Xmltv.clock(now.start)}–${Xmltv.clock(now.stop)}" +
                        (next?.let { "   ·   next ${Xmltv.clock(it.start)}  ${it.title}" } ?: ""),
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
    val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item {
            PageHeader(
                "Browser",
                "A plain WebView you point at any site. MENU opens the address bar; the D-pad moves between links."
            )
        }
        item {
            Row(
                modifier = Modifier.padding(start = 48.dp, end = 48.dp, top = 18.dp),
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
                PillButton("Open") { app.openBrowser(app.prefs.browserUrl) }
            }
        }
        if (bookmarks.isNotEmpty()) {
            item { SectionHeader("Recent sites") }
            items(bookmarks, key = { it }) { url ->
                var focused by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 48.dp, vertical = 3.dp)
                        .height(50.dp)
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
                        .padding(horizontal = 18.dp),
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
                    Text("hold OK removes", color = Palette.Muted, fontSize = 11.sp)
                }
            }
        }
        item {
            Panel(
                modifier = Modifier.padding(start = 48.dp, top = 26.dp).width(680.dp)
            ) {
                Text(
                    "The app plays sources you give it: playlists, files, media servers. The browser " +
                        "is for sites you open yourself — it does not extract or hand off stream URLs.",
                    color = Palette.Muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
    PageScroll(topInset = 96, content = content)
}

@Composable
private fun SettingsScreen(app: AppState) {
    var device by remember { mutableStateOf<List<DeviceInfo.Line>>(emptyList()) }
    LaunchedEffect(Unit) {
        device = withContext(Dispatchers.Default) { DeviceInfo.overview(app.ctx) + DeviceInfo.codecs() }
    }

    val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        item { PageHeader("Settings", "Stored on this TV only. Nothing is uploaded.") }
        item {
            Column(
                modifier = Modifier
                    .padding(start = 48.dp, top = 16.dp)
                    .width(760.dp)
            ) {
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
                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PillButton(if (app.busy) "Working…" else "Reload playlist") { app.refreshPlaylist() }
                    PillButton("Reload guide", filled = false) { app.refreshEpg() }
                    PillButton("Browser", filled = false) { app.go(Screen.BROWSER) }
                }
                Spacer(Modifier.height(12.dp))
                app.status?.let { Text(it, color = Palette.Muted, fontSize = 12.sp) }
                app.errorNote?.let { Text(it, color = Palette.Danger, fontSize = 12.sp) }
            }
        }
        item { SectionHeader("This TV") }
        items(device) { line ->
            KeyValue(line.label, line.value, line.warn)
        }
        item {
            Text(
                "Codec lines marked HW decode on this box. A channel that stutters is usually " +
                    "software-decoded video, or a source that needs more than the Wi-Fi here gives it.",
                color = Palette.Muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 48.dp, top = 16.dp, end = 48.dp).width(680.dp),
            )
        }
    }
    PageScroll(topInset = 96, content = content)
}

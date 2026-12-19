package app.tvhome.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.util.Linkify
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

internal data class AppItem(
    val label: String,
    val component: ComponentName,
    val icon: Drawable
) {
    val key: String get() = component.flattenToString()
}

internal data class TmdbItem(
    val title: String,
    val overview: String,
    val backdropUrl: String,
    val tileUrl: String,
    val mediaType: String,
    val subjectId: String? = null,
    val tmdbId: Int? = null
)

internal fun Context.dpPx(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

/**
 * Small image loader for a low-RAM TV: 2 download threads max, 16 MB bitmap cache,
 * images decoded at reduced size in RGB_565 (half the memory of the default).
 * keepOld = keep the previous picture until the new one is ready, then fade it in.
 */
internal object ImageLoader {
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun show(view: ImageView, bmp: Bitmap, fade: Boolean) {
        view.setImageBitmap(bmp)
        if (fade) {
            view.alpha = 0.5f
            view.animate().alpha(1f).setDuration(400).start()
        }
    }

    fun load(view: ImageView, url: String, targetW: Int, keepOld: Boolean) {
        view.tag = url
        val cached = cache.get(url)
        if (cached != null) {
            show(view, cached, keepOld)
            return
        }
        if (!keepOld) view.setImageDrawable(null)
        pool.execute {
            try {
                val conn = URL(url).openConnection()
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val bytes = conn.getInputStream().use { it.readBytes() }
                val bounds = BitmapFactory.Options()
                bounds.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetW) sample *= 2
                val opts = BitmapFactory.Options()
                opts.inSampleSize = sample
                opts.inPreferredConfig = Bitmap.Config.RGB_565
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (bmp != null) {
                    cache.put(url, bmp)
                    view.post {
                        if (view.tag == url) show(view, bmp, keepOld)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.i("TvHome", "img fail ${url.take(70)}: ${e.javaClass.simpleName}")
            }
        }
    }
}

internal fun ImageView.loadUrl(url: String, targetW: Int = 300, keepOld: Boolean = false) {
    if (url.isEmpty()) return
    ImageLoader.load(this, url, targetW, keepOld)
}

/**
 * Bizzfy TV home: the Orbit dial only. All Bizflix integration goes through [BizflixContent]
 * (RouterActivity intents + read-only library provider + the PiP play-info broadcast).
 */
class MainActivity : Activity() {

    private var apps: List<AppItem> = emptyList()
    private var trendingMovies: List<TmdbItem> = emptyList()
    private var bizflixContinueCache: List<BizflixContent.Title> = emptyList()

    // Apps the Continue Watching / Listening heuristics count as media
    private val defaultMediaPackages = setOf(
        BizflixContent.PKG,
        "com.community.mbox.tv",
        "com.world.youcinetv",
        "io.gh.reisxd.tizentube.cobalt",
        "com.playfy.tv",
        "com.spotify.tv.android"
    )

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadApps(false)
        }
    }
    private var receiverRegistered = false

    // ---------- Orbit home ----------
    private var orbit: OrbitHomeView? = null
    private var orbitContinueAction: (() -> Unit)? = null
    private var orbitContinueTitle: String = ""
    private var orbitContinueRefreshedAt = 0L
    private var centerLongFired = false
    private var pipAppPkg: String? = null
    private var relayShownUrl: String? = null
    private var returningToBizflix = false
    /** URL of a PiP the viewer closed with Back: don't pop the same stream back up until it changes. */
    private var pipDismissedUrl: String? = null
    private var orbitAppsCache: List<OrbitApp> = emptyList()
    private var orbitMusicCache: List<OrbitApp> = emptyList()
    private val orbitPipRetry = Runnable { if (orbit != null) refreshOrbitPip() }
    private val orbitPipTick = object : Runnable {
        override fun run() {
            val o = orbit ?: return
            if (!o.isPipShown() && pipGateFresh()) refreshOrbitPip()
            orbitHandler.postDelayed(this, 4_000L)
        }
    }

    /** True when a video was playing as Home was pressed (or is still playing now) and we know its stream. */
    private fun pipGateFresh(): Boolean {
        val relay = StreamRelay.latest ?: return false
        if (relay.url.isEmpty()) return false
        if (StreamRelay.playingRecently() != null) return true
        val leftAt = prefs().getLong("left_time", 0L)
        if (leftAt <= 0L) return false
        if (System.currentTimeMillis() - leftAt > 30_000L) return false
        if (prefs().getBoolean("left_playing", false)) return true
        return relay.at >= leftAt - 1_500L
    }

    private val orbitHandler = Handler(Looper.getMainLooper())
    private val centerLongPress = Runnable {
        centerLongFired = true
        val o = orbit ?: return@Runnable
        android.util.Log.i("TvHome", "longPress pip=${o.isPipFocused()} expanded=${o.isPipExpanded()} trend=${o.isTrendFocused()} cont=${o.isContinueFocused()}")
        if (o.isAppsOpen()) o.appsLongPress()
        else if (o.isPipFocused() || o.isPipExpanded()) o.pipReturnToApp()
        else if (!o.isTrendFocused() && !o.isContinueFocused()) o.longPressCurrent()
    }

    private fun prefs() = getSharedPreferences("tvhome", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildOrbitHome()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, filter)
        receiverRegistered = true
        loadApps(false)
    }

    override fun onResume() {
        super.onResume()
        TvSystem.clearBootToTv(this)
        Housekeeping.daily(this)
        refreshOrbitPip()
        orbitHandler.removeCallbacks(orbitPipRetry)
        orbitHandler.postDelayed(orbitPipRetry, 1500L)
        orbitHandler.removeCallbacks(orbitPipTick)
        orbitHandler.postDelayed(orbitPipTick, 10_000L)
        refreshOrbitContinue()
        MusicWatcher.addListener(musicListener)
        MusicWatcher.refreshSoon(300)
        TvSystem.warmUpTvCtl(this)
        if (trendingMovies.isEmpty()) fetchTrending()
    }

    override fun onStop() {
        super.onStop()
        MusicWatcher.removeListener(musicListener)
        orbitHandler.removeCallbacks(orbitPipTick)
        orbit?.let {
            it.hidePip()
            StreamRelay.showOnHome = false
            relayShownUrl = null
            returningToBizflix = false
            pipDismissedUrl = null
        }
        if (receiverRegistered) {
            try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        orbitHandler.removeCallbacksAndMessages(null)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        refreshOrbitContinue()
        refreshOrbitPip()
        orbitHandler.removeCallbacks(orbitPipRetry)
        orbitHandler.postDelayed(orbitPipRetry, 1500L)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {}

    // ---------- Orbit home ----------

    private fun buildOrbitHome() {
        val root = android.widget.FrameLayout(this).apply { setBackgroundColor(OrbitHomeView.BG) }
        val view = OrbitHomeView(this)
        view.setItems(
            listOf(
                OrbitItem("Live 24/7", Color.parseColor("#ffb547")),
                OrbitItem("Movies", Color.parseColor("#7ca6ff")),
                OrbitItem("Series", Color.parseColor("#ff7a6b")),
                OrbitItem("Apps", Color.parseColor("#7cf2c1")),
                OrbitItem("Music", Color.parseColor("#c79bff"))
            )
        )
        view.setItemMeta(0, "Bizflix – live TV and 24/7")
        view.setItemMeta(1, "Bizflix – trending now")
        view.setItemMeta(2, "Series in Bizflix")
        view.setItemMeta(3, "All installed apps")
        view.setItemMeta(4, "Spotify – AI DJ")
        view.setContinue(null, "Start a movie, a channel or a song", 0)
        view.onOpen = { i -> openOrbitItem(i) }
        view.onLongPress = { i -> longPressOrbitItem(i) }
        view.onTrendingClick = { i -> trendingMovies.getOrNull(i)?.let { openMovie(it.subjectId, it.title) } }
        view.onAppOpen = { i -> openOrbitApp(i) }
        view.onAppLongPress = { i -> toggleOrbitAppFavorite(i) }
        view.onSettingChange = { row, value -> onOrbitSetting(row, value) }
        view.onPipReturn = { returnToPip() }
        view.onContinueOpen = {
            val action = orbitContinueAction
            if (action != null) action() else view.showStatus("Nothing to resume yet")
        }
        val trendOn = prefs().getString("orbit_trending", "on") != "off"
        view.setTrendingVisible(trendOn)
        view.setSettingsValues(trendOn)
        root.addView(view, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        orbit = view
        setContentView(root)
        panel = OverlayPanel(this, root)

        loadApps(true)
        fetchTrending()
        refreshOrbitContinue()
        refreshOrbitPip()
        TvSystem.startArcKeeper(this)
    }

    /** Okay on the dial. */
    private fun openOrbitItem(index: Int) {
        val o = orbit ?: return
        when (index) {
            0 -> { o.showStatus("Opening ${o.currentLabel()}"); openOrbitLive() }
            1 -> { o.showStatus("Opening Movies"); openTarget("movies", "Movies") }
            2 -> { o.showStatus("Opening Series"); openTarget("movies", "Series") }
            3 -> o.openApps()
            4 -> o.openMusicApps()
        }
    }

    /** Holding Okay: all live channels, Bizflix search, Favorites, or the AI DJ / Watch + Listen card. */
    private fun longPressOrbitItem(index: Int) {
        val o = orbit ?: return
        o.showStatus("Opening ${o.currentLabel()}")
        when (index) {
            0 -> if (BizflixContent.installed(this)) BizflixContent.openLiveChannels(this) else openTarget("live", "Live")
            1, 2 -> if (BizflixContent.installed(this)) BizflixContent.openSearch(this) else openTarget("movies", if (index == 2) "Series" else "Movies")
            3 -> showOrbitFavorites()
            4 -> showOrbitRadio()
        }
    }

    /** Live 24/7 opens Bizflix's 24/7 grid. */
    private fun openOrbitLive() {
        if (BizflixContent.installed(this)) {
            BizflixContent.openChannels247(this)
        } else {
            Toast.makeText(this, "Bizflix isn't installed", Toast.LENGTH_SHORT).show()
        }
    }

    // ----- Orbit Apps / Music grid -----

    private fun isOrbitMusicApp(pkg: String): Boolean =
        isMusicApp(pkg) || pkg == "io.gh.reisxd.tizentube.cobalt" || pkg == "com.google.android.youtube.tvmusic"

    private fun orbitMusicAppItems(): List<AppItem> = apps.filter { isOrbitMusicApp(it.component.packageName) }

    private fun openOrbitApp(index: Int) {
        val o = orbit ?: return
        val list = if (o.isMusicOpen()) orbitMusicCache else orbitAppsCache
        val item = list.getOrNull(index) ?: return
        val app = apps.firstOrNull { it.component.packageName == item.pkg } ?: return
        o.showStatus("Opening ${app.label}")
        launch(app)
    }

    private fun toggleOrbitAppFavorite(index: Int) {
        val o = orbit ?: return
        val list = if (o.isMusicOpen()) orbitMusicCache else orbitAppsCache
        val item = list.getOrNull(index) ?: return
        val app = apps.firstOrNull { it.component.packageName == item.pkg } ?: return
        toggleFavorite(app)
    }

    private val orbitPalette = listOf(
        "#ffb547", "#7ca6ff", "#ff7a6b", "#7cf2c1", "#c79bff", "#6bd6ff",
        "#8fa3ff", "#5fe0d0", "#ff9ec7", "#ffd36b", "#a4e35c", "#ff8f5a"
    )

    private fun orbitRecentMap(): Map<String, Long> {
        val recent = try { RecentApps.entries(this) } catch (_: Exception) { emptyList() }
        val map = HashMap<String, Long>()
        for ((pkg, ts) in recent) if (!map.containsKey(pkg)) map[pkg] = ts
        return map
    }

    private fun orbitCategoryLabel(pkg: String, label: String): String {
        val l = label.lowercase()
        val watchPkgs = setOf(
            BizflixContent.PKG,
            "com.community.mbox.tv", "com.world.youcinetv", "com.playfy.tv",
            "io.gh.reisxd.tizentube.cobalt", "com.streamflixreborn.streamflix",
            "com.google.android.youtube.tv", "com.google.android.youtube.tvkids", "com.netflix.ninja",
            "com.disney.disneyplus", "com.amazon.amazonvideo.livingroom"
        )
        return when {
            isMusicApp(pkg) -> "Listen"
            pkg in watchPkgs || listOf("tv", "flix", "movie", "cinema", "tube", "stream", "video").any { l.contains(it) } -> "Watch"
            pkg.contains("game") || l.contains("game") -> "Play"
            else -> "Tools"
        }
    }

    /** Apps grid data: favorites first, then every other app; a star marks the favorites. */
    private fun buildOrbitApps(): List<OrbitApp> {
        val favs = favList().toSet()
        val recent = orbitRecentMap()
        val list = apps.mapIndexed { i, app ->
            val pkg = app.component.packageName
            OrbitApp(
                app.label,
                orbitCategoryLabel(pkg, app.label),
                lastOpenedLabel(recent[pkg]),
                Color.parseColor(orbitPalette[i % orbitPalette.size]),
                pkg,
                favorite = app.key in favs
            )
        }
        return list.sortedWith(compareByDescending<OrbitApp> { it.favorite }.thenBy { it.label.lowercase() })
    }

    private fun buildOrbitMusicApps(): List<OrbitApp> {
        val favs = favList().toSet()
        val recent = orbitRecentMap()
        val list = orbitMusicAppItems().mapIndexed { i, app ->
            val pkg = app.component.packageName
            OrbitApp(app.label, "Listen", lastOpenedLabel(recent[pkg]), Color.parseColor(orbitPalette[i % orbitPalette.size]),
                pkg, favorite = app.key in favs)
        }
        return list.sortedWith(compareByDescending<OrbitApp> { it.favorite }.thenBy { it.label.lowercase() })
    }

    private fun lastOpenedLabel(ts: Long?): String {
        if (ts == null || ts <= 0L) return "Not opened yet"
        val diff = System.currentTimeMillis() - ts
        return when {
            diff < 0L -> "Last opened recently"
            diff < 60_000L -> "Last opened just now"
            diff < 3_600_000L -> "Last opened ${(diff / 60_000L).coerceAtLeast(1)} min ago"
            diff < 86_400_000L -> "Last opened ${diff / 3_600_000L} h ago"
            diff < 2 * 86_400_000L -> "Last opened yesterday"
            diff < 7 * 86_400_000L -> "Last opened ${diff / 86_400_000L} days ago"
            diff < 14 * 86_400_000L -> "Last opened last week"
            else -> "Last opened ${(diff / (30 * 86_400_000L)).coerceAtLeast(1)} months ago"
        }
    }

    // ----- Orbit Music (long press: AI DJ card) -----

    private fun showOrbitRadio() {
        val items = ArrayList<OverlayPanel.Item>()
        MusicWatcher.latest?.let { np ->
            items.add(
                OverlayPanel.Item(
                    "♪", listOfNotNull(np.title, np.artist).joinToString(" – ").ifEmpty { "Music" },
                    (if (np.playing) "Playing on " else "Paused – ") + WatchListen.appLabel(this, np.pkg)
                ) { playMusicAppFromHome(np.pkg) }
            )
        }
        items.add(
            OverlayPanel.Item("DJ", "AI DJ", if (DjSet.running) DjSet.status.ifEmpty { "Playing a set" } else "Mixes songs like a DJ") {
                TvMenus.showDj(this, panel, null, { f -> runOnUiThread(f) })
            }
        )
        if (isInstalled("com.spotify.tv.android")) {
            items.add(OverlayPanel.Item("S", "Open Spotify", "Music on the TV") { playMusicAppFromHome("com.spotify.tv.android") })
        }
        items.add(OverlayPanel.Item("MA", "Music apps", if (DjSet.running) "AI DJ is playing" else "Everything that plays music") {
            showOrbitMusicApps()
        })
        items.add(OverlayPanel.Item("WL", "Watch + Listen", "Music from one app, video from another") { showWatchListen() })
        panel.show("orbit-radio", "Music", items)
    }

    private fun showOrbitMusicApps(radioBack: Boolean = false) {
        val music = orbitMusicAppItems()
        val back: (() -> Unit)? = if (radioBack) ({ showOrbitRadio() }) else null
        if (music.isEmpty()) {
            Toast.makeText(this, "No music app found. Install Spotify or another music app.", Toast.LENGTH_SHORT).show()
            return
        }
        val items = music.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label, "OK play") { playMusicAppFromHome(app.component.packageName) }
        }
        panel.show("orbit-music", "Music apps", items, back = back)
    }

    private fun showOrbitFavorites() {
        val favApps = favList().mapNotNull { k -> apps.firstOrNull { it.key == k } }
        if (favApps.isEmpty()) {
            Toast.makeText(this, "No Favorites yet – hold OK on an app tile to add one", Toast.LENGTH_SHORT).show()
            orbit?.openApps()
            return
        }
        fun detail(fav: Boolean) = if (fav) "★ In Favorites – OK open – ◄/► remove" else "OK open – ◄/► add"
        val items = favApps.map { app ->
            OverlayPanel.Item(
                app.label.take(2).uppercase(), app.label, "★ In Favorites – OK open – ◄/► remove",
                onAdjust = { _ ->
                    val list = ArrayList<String>(favList())
                    val added = if (list.remove(app.key)) false else list.add(app.key)
                    prefs().edit().putString("favs", list.joinToString("|")).apply()
                    Toast.makeText(this, if (added) "${app.label} added to Favorites" else "${app.label} removed from Favorites", Toast.LENGTH_SHORT).show()
                    detail(added)
                },
                onClick = { launch(app) }
            )
        }
        panel.show("orbit-favs", "Favorite apps", items, back = { showMoreApps() })
    }

    /**
     * "More apps": every installed launchable app (including recently installed and hidden system helpers).
     * OK opens the app. Left/Right adds or removes it from Favorites (remote-friendly alternative to long-press).
     */
    private fun showMoreApps() {
        val sorted = apps.sortedBy { it.label.lowercase() }
        if (sorted.isEmpty()) {
            Toast.makeText(this, "No apps found yet", Toast.LENGTH_SHORT).show()
            return
        }
        fun detail(fav: Boolean) = if (fav) "★ In Favorites  ·  OK open  ·  ◄/► remove" else "OK open  ·  ◄/► add to Favorites"
        panel.show("moreapps", "More apps", sorted.map { app ->
            val favNow = { app.key in favList().toSet() }
            OverlayPanel.Item(
                app.label.take(2).uppercase(),
                (if (favNow()) "★ " else "") + app.label,
                detail(favNow()),
                onAdjust = { _ ->
                    val list = ArrayList<String>(favList())
                    val added = if (list.remove(app.key)) false else list.add(app.key)
                    prefs().edit().putString("favs", list.joinToString("|")).apply()
                    Toast.makeText(this, if (added) "${app.label} added to Favorites" else "${app.label} removed from Favorites", Toast.LENGTH_SHORT).show()
                    updateOrbitAppMeta()
                    detail(added)
                },
                onClick = { launch(app) }
            )
        }, compact = true)
    }

    // ----- Orbit Settings view (gear at the centre of the dial) -----

    /** Rows: 0 Trending strip, 1 Launcher updates, 2 More (the launcher card). */
    private fun onOrbitSetting(row: Int, value: String) {
        val o = orbit ?: return
        when (row) {
            0 -> {
                val on = value == "on"
                prefs().edit().putString("orbit_trending", value).apply()
                o.setTrendingVisible(on)
                o.setSettingsValues(on)
            }
            1 -> {
                o.showStatus("Checking for updates.")
                updateLauncher()
            }
            2 -> showOrbitMenu()
        }
    }

    /** The Menu key in Orbit: everything the home keeps, one card away. */
    private fun showOrbitMenu() {
        val items = ArrayList<OverlayPanel.Item>()
        orbitContinueAction?.let { action ->
            items.add(OverlayPanel.Item("▶", "Continue – $orbitContinueTitle", "Pick up where you left off") { action() })
        }
        items.add(OverlayPanel.Item("SE", "Search", "Apps and trending titles") { showSearch() })
        if (BizflixContent.installed(this)) {
            items.add(OverlayPanel.Item("B", "Search in Bizflix", "Bizflix's own catalogue") { BizflixContent.openSearch(this) })
            items.add(OverlayPanel.Item("SP", "Live sports", "Today's matches in Bizflix") { BizflixContent.openSports(this) })
            items.add(OverlayPanel.Item("24", "Live 24/7", "Bizflix's channel grid") { BizflixContent.openChannels247(this) })
        }
        items.add(OverlayPanel.Item("AP", "Apps", "Every installed app – hold OK on a tile for Favorites") { showMoreApps() })
        items.add(OverlayPanel.Item("FV", "Favorite apps", "${favList().size} saved") { showOrbitFavorites() })
        items.add(OverlayPanel.Item("WL", "Watch + Listen", "Music from one app, video from another") { showWatchListen() })
        items.add(OverlayPanel.Item("IN", "TV inputs", "HDMI 1 and 2, AV, antenna, cable") { showSourcePanel() })
        items.add(OverlayPanel.Item("TV", "TV menu", "Picture, sound, AI DJ, sleep, recents") { showMenuPanel() })
        items.add(OverlayPanel.Item("LS", "Launcher settings", "Update, remote buttons, backup, screensaver") { showProfileMenu() })
        panel.show("orbitmenu", "Bizzfy TV", items)
    }

    // ----- Orbit Continue row -----

    private fun normTs(ts: Long): Long = if (ts in 1L..9_999_999_999L) ts * 1000L else ts

    /** The Continue row: newest of live, Bizflix and music, with a real progress bar and time left when known. */
    private fun refreshOrbitContinue() {
        val o = orbit ?: return
        updateOrbitAppMeta()
        updateOrbitTrendingMeta()
        updateOrbitRadioMeta()

        val now = SystemClock.elapsedRealtime()
        if (now - orbitContinueRefreshedAt < 15_000L) return
        orbitContinueRefreshedAt = now
        updateOrbitLiveMetaAsync()

        Thread {
            val bizflixLast = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.continueWatching(this) }.getOrDefault(emptyList()).firstOrNull()
            } else null
            val bfProgress = if (bizflixLast != null) BizflixContent.progressFor(this, bizflixLast.name) else null
            val np = MusicWatcher.latest
            runOnUiThread {
                val p = prefs()
                val liveName = p.getString("last_live_name", null)
                val liveTime = if (liveName != null) p.getLong("last_live_time", 0L) else 0L
                val bfTime = bizflixLast?.let { normTs(it.ts) } ?: 0L
                bizflixContinueCache = if (bizflixLast != null) listOf(bizflixLast) else emptyList()
                when {
                    liveTime > 0L && liveTime >= bfTime -> {
                        orbitContinueAction = { openLastLiveChannel() }
                        orbitContinueTitle = liveName ?: ""
                        o.setContinue(liveName, "Live 24/7 – tune back in", 0)
                    }
                    bizflixLast != null -> {
                        orbitContinueAction = {
                            recordMedia(BizflixContent.PKG)
                            BizflixContent.openPlayer(this, bizflixLast)
                        }
                        orbitContinueTitle = bizflixLast.name
                        val rTitle = p.getString("relay_title", null)
                        val rDur = p.getLong("relay_dur", 0L)
                        val rPos = p.getLong("relay_pos", 0L)
                        val relayMatches = rDur > 0L && rTitle != null &&
                            (bizflixLast.name.contains(rTitle, ignoreCase = true) || rTitle.contains(bizflixLast.name, ignoreCase = true))
                        if (bfProgress != null && bfProgress.durMs > 0L) {
                            val pos = (bfProgress.frac * bfProgress.durMs).toLong().coerceIn(0L, bfProgress.durMs)
                            val left = ((bfProgress.durMs - pos) / 60000L).coerceAtLeast(0L)
                            val pct = (bfProgress.frac * 100f + 0.5f).toInt().coerceIn(1, 99)
                            o.setContinue(bizflixLast.name, "${clockLabel(pos)} of ${clockLabel(bfProgress.durMs)} – $left min left", pct)
                        } else if (relayMatches) {
                            val pos = rPos.coerceIn(0L, rDur)
                            val left = ((rDur - pos) / 60000L).coerceAtLeast(0L)
                            val pct = (pos * 100f / rDur).toInt().coerceIn(1, 99)
                            o.setContinue(bizflixLast.name, "${clockLabel(pos)} of ${clockLabel(rDur)} – $left min left", pct)
                        } else {
                            o.setContinue(bizflixLast.name, "${bizflixLast.episodeLabel} – Resume in Bizflix", 0)
                        }
                    }
                    np != null -> {
                        val song = listOfNotNull(np.title, np.artist).joinToString(" – ").ifEmpty { "Music" }
                        orbitContinueAction = { playMusicAppFromHome(np.pkg) }
                        orbitContinueTitle = song
                        o.setContinue(song, (if (np.playing) "Playing on " else "Paused – ") + WatchListen.appLabel(this, np.pkg), 0)
                    }
                    else -> {
                        orbitContinueAction = null
                        orbitContinueTitle = ""
                        o.setContinue(null, "Start a movie, a channel or a song", 0)
                    }
                }
                o.setContinueActionable(orbitContinueAction != null)
            }
        }.start()
    }

    private fun clockLabel(ms: Long): String {
        val total = (ms / 1000L).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ----- Orbit meta lines -----

    private fun updateOrbitAppMeta() {
        orbit?.setItemMeta(3, if (apps.isEmpty()) "Loading apps…" else "${apps.size} installed")
        orbitAppsCache = buildOrbitApps()
        orbitMusicCache = buildOrbitMusicApps()
        orbit?.setApps(orbitAppsCache)
        orbit?.setMusicApps(orbitMusicCache)
    }

    private fun updateOrbitTrendingMeta() {
        val o = orbit ?: return
        val movies = trendingMovies.count { it.mediaType != "tv" }
        val series = trendingMovies.count { it.mediaType == "tv" }
        o.setItemMeta(1, if (movies + series > 0) "$movies movies – $series series trending" else "Open Bizflix")
        o.setItemMeta(2, if (series > 0) "$series series trending" else "Series in Bizflix")
        o.setTrending(trendingMovies.map { OrbitTrend(it.title, it.backdropUrl.ifEmpty { it.tileUrl }) })
    }

    private fun updateOrbitRadioMeta() {
        val o = orbit ?: return
        val np = MusicWatcher.latest
        val dj = DjSet.current?.title
        o.setItemMeta(
            4,
            when {
                DjSet.running && !dj.isNullOrEmpty() -> "AI DJ – $dj"
                np != null -> listOfNotNull(np.title, np.artist).joinToString(" – ").ifEmpty { "Now playing" }
                else -> "Spotify – AI DJ"
            }
        )
    }

    /** Live meta in Orbit: Bizflix's remembered channels. */
    private fun updateOrbitLiveMetaAsync() {
        val o = orbit ?: return
        Thread {
            val bizflix = if (BizflixContent.installed(this)) {
                runCatching { BizflixContent.recentChannels(this, 6, BizflixContent.favouriteChannels(this)) }.getOrDefault(emptyList())
            } else emptyList()
            val last = bizflix.firstOrNull()
            runOnUiThread {
                val lastWatched = prefs().getString("last_live_name", null)
                o.setItemMeta(
                    0,
                    when {
                        last != null && lastWatched != null -> "${bizflix.size} recent – last: $lastWatched"
                        last != null -> "${bizflix.size} recent – ${last.group ?: "Live TV"}"
                        bizflix.isNotEmpty() -> "${bizflix.size} channels ready"
                        else -> "Bizflix – live TV and 24/7"
                    }
                )
            }
        }.start()
    }

    private fun isInstalled(pkg: String): Boolean =
        pkg.isNotEmpty() && (packageManager.getLeanbackLaunchIntentForPackage(pkg) != null ||
            packageManager.getLaunchIntentForPackage(pkg) != null)

    /** Keys while Orbit is showing: the dial, or the Apps / Music grid when one is open. */
    private var lastOrbitNavAt = 0L
    private fun handleOrbitKey(event: KeyEvent): Boolean {
        val o = orbit ?: return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val nav = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val now = SystemClock.uptimeMillis()
        val firstDown = down && event.repeatCount == 0 && (!nav || now - lastOrbitNavAt > 90L)
        if (nav && firstDown) lastOrbitNavAt = now
        if (o.isSettingsOpen()) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (firstDown) o.settingsMove(-1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (firstDown) o.settingsMove(1); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (firstDown) o.settingsAdjust(-1); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (firstDown) o.settingsAdjust(1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    // Act on key-up: a panel opened from a settings row handles the same event's UP
                    // itself, so acting on DOWN would immediately trigger that panel's first item.
                    if (!down) o.settingsActivate()
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.closeSettings(); true }
                KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
                else -> false
            }
        }
        if (o.isAppsOpen()) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (firstDown) o.appsMove(-1, 0); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (firstDown) o.appsMove(1, 0); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (firstDown) o.appsMove(0, -1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (firstDown) o.appsMove(0, 1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (down) {
                        if (firstDown) {
                            centerLongFired = false
                            orbitHandler.removeCallbacks(centerLongPress)
                            orbitHandler.postDelayed(centerLongPress, 650L)
                        }
                    } else {
                        orbitHandler.removeCallbacks(centerLongPress)
                        if (!centerLongFired) o.appsOpenCurrent()
                        centerLongFired = false
                    }
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.closeApps(); true }
                KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
                else -> false
            }
        }
        if (o.isPipExpanded()) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (down) {
                        if (firstDown) {
                            centerLongFired = false
                            orbitHandler.removeCallbacks(centerLongPress)
                            orbitHandler.postDelayed(centerLongPress, 650L)
                        }
                    } else {
                        orbitHandler.removeCallbacks(centerLongPress)
                        if (!centerLongFired) o.collapsePip()
                        centerLongFired = false
                    }
                    true
                }
                KeyEvent.KEYCODE_BACK -> { if (firstDown) o.collapsePip(); true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (firstDown) {
                    val onLeft = o.navUp()
                    val fromDial = !onLeft && !o.isPipFocused() && o.currentIndex() == 0 &&
                        !o.isGearSelected() && o.focusAboveDial()
                    if (!onLeft && !fromDial && !o.isPipFocused() && !o.isContinueFocused() && !o.isTrendFocused()) {
                        o.step(-1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (firstDown) {
                    when {
                        o.isTrendFocused() -> o.trendStep(-1)
                        o.isContinueFocused() || o.isPipFocused() -> {}
                        else -> o.step(-1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (firstDown) {
                    when {
                        o.isTrendFocused() -> o.trendStep(1)
                        o.isContinueFocused() || o.isPipFocused() -> {}
                        else -> o.step(1)
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (firstDown) { if (!o.navDown() && !o.blurPip()) o.step(1) }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down) {
                    if (firstDown) {
                        centerLongFired = false
                        orbitHandler.removeCallbacks(centerLongPress)
                        orbitHandler.postDelayed(centerLongPress, 650L)
                    }
                } else {
                    orbitHandler.removeCallbacks(centerLongPress)
                    if (!centerLongFired) {
                        when {
                            o.isTrendFocused() -> o.trendActivate()
                            o.isContinueFocused() -> o.continueActivate()
                            o.isPipFocused() -> o.pipActivate()
                            else -> o.openCurrent()
                        }
                    }
                    centerLongFired = false
                }
                true
            }
            KeyEvent.KEYCODE_SEARCH -> { if (firstDown) showSearch(); true }
            KeyEvent.KEYCODE_BACK -> {
                if (firstDown && o.isPipFocused()) dismissPip()
                true
            }
            else -> false
        }
    }

    // ----- Orbit PiP card (Bizflix only) -----

    private fun streamingPackages(): Set<String> = BizflixContent.StreamingApps.packages

    private fun lastStreamingApp(): String? {
        val p = prefs()
        if (!p.getBoolean("left_playing", false)) return null
        val pkg = p.getString("left_pkg", null) ?: return null
        val ts = p.getLong("left_time", 0L)
        if (ts > 0L && System.currentTimeMillis() - ts > 4L * 3600_000L) return null
        if (pkg !in streamingPackages()) return null
        return pkg
    }

    private fun refreshOrbitPip() {
        val o = orbit ?: return
        val relay = StreamRelay.latest
        if (relay != null && relay.url.isNotEmpty() && relay.url == pipDismissedUrl) {
            if (o.isPipShown()) o.hidePip()
            return
        }
        if (relay == null || relay.url.isEmpty() || (!o.isPipShown() && !pipGateFresh())) {
            relayShownUrl = null
            pipAppPkg = null
            StreamRelay.showOnHome = false
            o.hidePip()
            return
        }
        StreamRelay.showOnHome = true
        if (relayShownUrl == relay.url && o.isPipShown()) return
        relayShownUrl = relay.url
        pipAppPkg = BizflixContent.PKG
        val dur = relay.durationMs
        val pos = relay.positionMs.coerceAtLeast(0L)
        val timed = dur > 0L && !relay.isLive
        val pct = if (timed) (pos * 100f / dur).toInt().coerceIn(1, 99) else 0
        val time = if (timed) clockLabel(pos) + " – ${((dur - pos) / 60000L).coerceAtLeast(0L)} min left" else ""
        o.showPipVideo(
            OrbitPip("Bizflix", relay.title.ifEmpty { "Now playing" }, time, pct, null, null),
            relay.url,
            relay.headers(),
            pos,
            relay.mime,
            if (relay.isLive) 0L else dur
        )
    }

    /** Back on the focused PiP card: close it (release the mirrored player) instead of leaving it up. */
    private fun dismissPip() {
        pipDismissedUrl = StreamRelay.latest?.url
        StreamRelay.showOnHome = false
        relayShownUrl = null
        orbit?.hidePip()
        orbit?.showStatus("PiP closed")
    }

    private fun returnToPip() {
        val o = orbit ?: return
        val relay = StreamRelay.latest
        android.util.Log.i("TvHome", "returnToPip showOnHome=${StreamRelay.showOnHome} relay=${relay != null} live=${relay?.isLive} title=${relay?.title}")
        if (StreamRelay.showOnHome && relay != null) {
            val pos = o.pipPositionMs()
            if (pos > 0L) {
                try {
                    sendBroadcast(
                        Intent("app.bizflix.tv.SET_POSITION").setPackage(BizflixContent.PKG).putExtra("positionMs", pos)
                    )
                } catch (_: Exception) {
                }
            }
            StreamRelay.showOnHome = false
            relayShownUrl = null
            returningToBizflix = true
            o.hidePip()
            recordMedia(BizflixContent.PKG)
            val live = relay.isLive
            orbitHandler.postDelayed({
                if (live) BizflixContent.openChannels247(this) else TvSystem.resumeOrLaunch(this, BizflixContent.PKG)
            }, 180L)
            return
        }
        val pkg = pipAppPkg ?: lastStreamingApp() ?: return
        o.hidePip()
        recordMedia(pkg)
        TvSystem.resumeOrLaunch(this, pkg)
    }

    // ---------- Search and profile ----------

    private fun showSearch() {
        val input = EditText(this).apply {
            hint = "Search apps and trending titles"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dpPx(24), dpPx(16), dpPx(24), dpPx(16))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Search")
            .setView(input)
            .setPositiveButton("Search") { _, _ -> runSearch(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                dialog.dismiss()
                runSearch(input.text.toString())
                true
            } else {
                false
            }
        }
        dialog.show()
    }

    private fun runSearch(raw: String) {
        val query = raw.trim()
        if (query.isEmpty()) return
        val q = query.lowercase()
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        for (a in apps.filter { it.label.lowercase().contains(q) }) {
            labels.add("App: ${a.label}")
            actions.add { launch(a) }
        }
        for (m in trendingMovies.filter { it.title.lowercase().contains(q) }) {
            labels.add("Trending: ${m.title}")
            actions.add { openMovie(m.subjectId, m.title) }
        }
        if (BizflixContent.installed(this)) {
            labels.add("Search Bizflix for \"$query\"")
            actions.add { BizflixContent.openSearch(this, query) }
        }
        if (labels.isEmpty()) {
            Toast.makeText(this, "Nothing found for \"$query\"", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Results for \"$query\"")
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    /** Launcher settings card. */
    private fun showProfileMenu() {
        val ui: (() -> Unit) -> Unit = { f -> runOnUiThread(f) }
        val self = { showProfileMenu() }
        val arcOn = TvSystem.arcAutoEnabled(this)
        val items = listOf(
            OverlayPanel.Item("TV", "TV menu", "Picture, sound, AI DJ, sleep, recents") { showMenuPanel() },
            OverlayPanel.Item("SE", "Search", "Apps and trending titles") { showSearch() },
            OverlayPanel.Item("RB", "Remote buttons", "Netflix, YouTube, Yellow, Blue") { showRemoteButtons(self) },
            OverlayPanel.Item("UP", "Update launcher", "Build ${Updater.installedBuild(this)} – get the newest") { updateLauncher() },
            OverlayPanel.Item("AR", "Home theatre (ARC)", if (arcOn) "Auto – OK to turn off" else "Off – OK to turn on") {
                val on = !arcOn; TvSystem.setArcAuto(this, on)
                ui { Toast.makeText(this, if (on) "Home theatre sound will switch on automatically" else "Automatic home theatre sound off", Toast.LENGTH_SHORT).show() }
                ui { self() }
            },
            OverlayPanel.Item("SD", "Screensaver delay", screensaverDelayLabel()) { showScreensaverDelay(self) },
            OverlayPanel.Item("SS", "Screensaver style", screensaverStyleLabel()) { showScreensaverStyle(self) },
            OverlayPanel.Item("WF", "Reconnect Wi-Fi", "If the connection drops") {
                TvSystem.reconnectWifi(this); ui { Toast.makeText(this, "Reconnecting Wi-Fi.", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("BK", "Back up settings", "To Download/bizzfy-settings.json") {
                Backup.backup(this) { ok -> ui { Toast.makeText(this, if (ok) "Settings backed up" else "Backup failed", Toast.LENGTH_LONG).show() } }
            },
            OverlayPanel.Item("RS", "Restore settings", "From the backup file") {
                Backup.restore(this) { ok -> ui {
                    if (ok) { Toast.makeText(this, "Settings restored", Toast.LENGTH_SHORT).show(); loadApps(false); refreshOrbitContinue() }
                    else Toast.makeText(this, "No backup found", Toast.LENGTH_LONG).show()
                } }
            },
            OverlayPanel.Item("CC", "Clear Continue Watching", "Remove the resume cards") {
                prefs().edit().remove("last_media_pkg").remove("last_media_time").remove("last_music_pkg").remove("last_music_time")
                    .putLong("resume_cleared_at", System.currentTimeMillis()).apply()
                refreshOrbitContinue(); ui { Toast.makeText(this, "Continue Watching cleared", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("CF", "Clear Favorites", "Empty the Favorite Apps row") {
                prefs().edit().remove("favs").apply(); updateOrbitAppMeta(); ui { Toast.makeText(this, "Favorites cleared", Toast.LENGTH_SHORT).show() }
            },
            OverlayPanel.Item("AC", "Accounts & sign-in", "The TV's accounts") {
                try { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) } catch (_: Exception) { ui { Toast.makeText(this, "Can't open Accounts on this TV", Toast.LENGTH_SHORT).show() } }
            },
            OverlayPanel.Item("TS", "TV settings", "The TV's own settings") { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }
        )
        panel.show("profile", "Bizzfy TV", items)
    }

    private fun showRemoteButtons(back: () -> Unit) {
        val self = { showRemoteButtons(back) }
        val items = RemoteButtons.slots.map { slot ->
            val pkg = RemoteButtons.appFor(this, slot)
            val action = RemoteButtons.actionLabel(pkg)
            val current = action ?: pkg?.let { p -> apps.firstOrNull { it.component.packageName == p }?.label ?: p } ?: "Nothing"
            OverlayPanel.Item(slot.label.take(2).uppercase(), slot.label, if (action != null) current else "Opens: $current") { pickButtonApp(slot, self) }
        }
        panel.show("buttons", "Remote buttons", items, back = back)
    }

    private fun updateLauncher() {
        if (Updater.hasToken(this)) {
            Updater.update(this) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            return
        }
        val field = EditText(this).apply { hint = "GitHub token (read access to tvhome)"; setSingleLine() }
        AlertDialog.Builder(this)
            .setTitle("GitHub token for updates")
            .setMessage("The builds are in a private GitHub repo, so updates need a token that can read it. It is kept on this TV only.")
            .setView(field)
            .setPositiveButton("Save and update") { _, _ ->
                Updater.setToken(this, field.text.toString())
                if (Updater.hasToken(this)) updateLauncher()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickButtonApp(slot: RemoteButtons.Slot, back: () -> Unit) {
        val list = apps
        if (list.isEmpty()) {
            Toast.makeText(this, "Apps are still loading, try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        val actions = RemoteButtons.actions
        val names = (listOf("Nothing") + actions.map { "  ${it.second}" } + list.map { it.label }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${slot.label} does")
            .setItems(names) { _, which ->
                val (value, label) = when {
                    which == 0 -> null to "nothing"
                    which <= actions.size -> actions[which - 1]
                    else -> list[which - 1 - actions.size].let { it.component.packageName to it.label.toString() }
                }
                RemoteButtons.set(this, slot, value)
                Toast.makeText(this, "${slot.label}: $label", Toast.LENGTH_SHORT).show()
                back()
            }
            .show()
    }

    private fun screensaverDelayLabel(): String = when (prefs().getLong("ss_delay_ms", 600000L)) {
        0L -> "Off"; 120000L -> "After 2 min"; 300000L -> "After 5 min"; 600000L -> "After 10 min"; 1800000L -> "After 30 min"; else -> "Custom"
    }

    private fun screensaverStyleLabel(): String = when (prefs().getString("ss_style", "analog")) {
        "digital" -> "Digital clock"; "nowplaying" -> "Now playing"; "dj" -> "DJ decks"; "orbit" -> "Orbit"; else -> "Analog clock"
    }

    private fun showScreensaverStyle(back: () -> Unit) {
        val opts = listOf(
            "AN" to ("analog" to "Analog clock"), "DG" to ("digital" to "Digital clock"), "NP" to ("nowplaying" to "Now playing"),
            "DJ" to ("dj" to "DJ decks"), "OR" to ("orbit" to "Orbit")
        )
        val items = opts.map { (icon, pair) ->
            val (value, label) = pair
            OverlayPanel.Item(icon, label) {
                prefs().edit().putString("ss_style", value).apply()
                runOnUiThread { Toast.makeText(this, "Screensaver: $label", Toast.LENGTH_SHORT).show() }
            }
        }
        panel.show("ssstyle", "Screensaver style", items, back = back)
    }

    private fun showScreensaverDelay(back: () -> Unit) {
        val labels = listOf("2 minutes", "5 minutes", "10 minutes", "30 minutes", "Never")
        val values = listOf(120000L, 300000L, 600000L, 1800000L, 0L)
        val items = labels.mapIndexed { i, label ->
            OverlayPanel.Item(if (values[i] == 0L) "OF" else "ON", label) {
                prefs().edit().putLong("ss_delay_ms", values[i]).apply()
                runOnUiThread { Toast.makeText(this, if (values[i] == 0L) "Screensaver off" else "Screensaver after ${label.lowercase()}", Toast.LENGTH_SHORT).show() }
            }
        }
        panel.show("ssdelay", "Screensaver after", items, back = back)
    }

    // ---------- Source and Menu buttons -> the launcher's floating panels ----------

    private var userInteracted = false
    private val keySourceButton = 2001
    private lateinit var panel: OverlayPanel

    private fun showSourceList() = TvMenus.showTvHotkey(this, keySourceButton)

    private fun showSourcePanel() {
        val items = tvInputs.map { input ->
            OverlayPanel.Item(input.icon, input.label, input.detail) { openInput(input) }
        }
        panel.show("source", "Source", items)
        TvSystem.currentSource(this) { id ->
            runOnUiThread {
                if (!panel.isShowingKind("source")) return@runOnUiThread
                val i = tvInputs.indexOfFirst { it.sourceId == id }
                if (i >= 0) {
                    panel.setDetail(i, "● Now playing")
                    panel.select(i)
                }
            }
        }
    }

    private fun showMenuPanel() = TvMenus.showMenu(this, panel, null) { f -> runOnUiThread(f) }

    // ---------- Watch + Listen ----------

    private fun watchListenCandidates(preferred: String?, exclude: String?): List<AppItem> {
        val order = LinkedHashSet<String>()
        if (preferred != null) order.add(preferred)
        order.addAll(favList().mapNotNull { k -> apps.firstOrNull { it.key == k }?.component?.packageName })
        order.addAll(mediaPackages())
        apps.forEach { order.add(it.component.packageName) }
        return order.filter { it != exclude }.mapNotNull { p -> apps.firstOrNull { it.component.packageName == p } }.take(7)
    }

    private fun showWatchListen() {
        if (WatchListen.isActive(this)) {
            val music = WatchListen.musicPkg(this)
            val video = WatchListen.videoPkg(this)
            panel.show("wl", "Watch + Listen", listOf(
                OverlayPanel.Item("GO", "Watch ${WatchListen.appLabel(this, video)}", "Video muted, your music keeps playing") { WatchListen.watchNow(this) },
                OverlayPanel.Item("MU", "Open ${WatchListen.appLabel(this, music)}", "Change the music") { music?.let { TvSystem.launchApp(this, it) } },
                OverlayPanel.Item("ST", "Stop Watch + Listen", "${WatchListen.appLabel(this, video)} gets its sound back") {
                    WatchListen.stop(this)
                    Toast.makeText(this, "Watch + Listen stopped", Toast.LENGTH_SHORT).show()
                }
            ))
            return
        }
        if (apps.isEmpty()) {
            Toast.makeText(this, "Apps are still loading, try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        val musicChoices = watchListenCandidates("com.spotify.tv.android", null)
        panel.show("wl", "1/2  Music from", musicChoices.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label) { pickWatchApp(app.component.packageName) }
        })
    }

    private fun pickWatchApp(music: String) {
        val preferred = if (BizflixContent.installed(this)) BizflixContent.PKG else null
        val videoChoices = watchListenCandidates(preferred, music)
        panel.show("wl", "2/2  Watch (muted)", videoChoices.map { app ->
            OverlayPanel.Item(app.label.take(2).uppercase(), app.label, "Muted until you stop Watch + Listen") {
                WatchListen.start(this, music, app.component.packageName)
            }
        }, back = { showWatchListen() })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = dispatchKeyInner(event)
        val a = if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"
        android.util.Log.i("TvKeys", "$a ${KeyEvent.keyCodeToString(event.keyCode)} rep=${event.repeatCount} handled=$handled ${orbitDebugState()}")
        return handled
    }

    private fun orbitDebugState(): String {
        val o = orbit
        val mode = when {
            o == null -> "none"
            o.isSettingsOpen() -> "settings"
            o.isAppsOpen() -> "apps"
            else -> "home"
        }
        val flags = if (o == null) "" else buildString {
            append("idx=${o.currentIndex()}")
            if (o.isPipFocused()) append(" pip")
            if (o.isContinueFocused()) append(" continue")
            if (o.isTrendFocused()) append(" trending")
            if (o.isGearSelected()) append(" gear")
        }
        val panels = listOf("source", "menu", "orbitmenu").filter { ::panel.isInitialized && panel.isShowingKind(it) }
        return "orbit mode=$mode $flags panels=$panels"
    }

    private fun dispatchKeyInner(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) userInteracted = true
        val code = event.keyCode
        val firstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0

        if (code == keySourceButton || code == KeyEvent.KEYCODE_TV_INPUT) {
            if (firstDown) { if (panel.isShowingKind("source")) panel.hide() else showSourcePanel() }
            return true
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (firstDown) {
                val o = orbit
                if (o != null) {
                    when {
                        panel.isShowingKind("orbitmenu") -> panel.hide()
                        o.isSettingsOpen() -> o.closeSettings()
                        o.isAppsOpen() -> { o.closeApps() }
                        else -> o.openSettings()
                    }
                } else if (panel.isShowingKind("menu")) {
                    panel.hide()
                } else {
                    showMenuPanel()
                }
            }
            return true
        }
        if (panel.handleKey(event)) return true
        if (orbit != null && handleOrbitKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    // ---------- Apps and inputs ----------

    private fun queryApps(): List<AppItem> {
        val pm = packageManager
        val seen = HashSet<String>()
        val out = ArrayList<AppItem>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val query = Intent(Intent.ACTION_MAIN).addCategory(category)
            for (ri in pm.queryIntentActivities(query, 0)) {
                val info = ri.activityInfo ?: continue
                if (info.packageName == packageName) continue
                if (!seen.add(info.packageName)) continue
                out.add(
                    AppItem(
                        ri.loadLabel(pm).toString(),
                        ComponentName(info.packageName, info.name),
                        ri.loadIcon(pm)
                    )
                )
            }
        }
        return out
    }

    private fun loadApps(focus: Boolean) {
        Thread {
            val found = queryApps()
            val sorted = found.sortedBy { it.label.lowercase() }
            runOnUiThread {
                apps = sorted
                updateOrbitAppMeta()
                if (focus) orbit?.requestFocus()
            }
        }.start()
    }

    private class TvInput(val entry: String, val sourceId: Int, val label: String, val icon: String, val detail: String?)

    private val tvInputs = listOf(
        TvInput("HDMI1", 9, "HDMI 1", "H1", null),
        TvInput("HDMI2", 10, "HDMI 2", "H2", null),
        TvInput("AV", 3, "AV", "AV", null),
        TvInput("DVB-T", 18, "Antenna TV", "T", "DVB-T"),
        TvInput("DVB-C", 1, "Cable TV", "C", "DVB-C"),
        TvInput("ATV", 0, "Analog TV", "A", "ATV")
    )

    private fun openInput(input: TvInput) {
        TvSystem.switchInput(this, input.sourceId) { ok ->
            if (!ok) runOnUiThread {
                Toast.makeText(this, "Pick ${input.label} in the list", Toast.LENGTH_SHORT).show()
                showSourceList()
            }
        }
    }

    private fun launch(item: AppItem) {
        prefs().edit().putString("last", item.key).apply()
        recordMedia(item.component.packageName)
        TvSystem.resumeOrLaunch(this, item.component.packageName)
    }

    private fun favList(): List<String> =
        (prefs().getString("favs", "") ?: "").split("|").filter { it.isNotEmpty() }

    private fun toggleFavorite(item: AppItem) {
        val list = ArrayList<String>(favList())
        val added = if (list.remove(item.key)) false else list.add(item.key)
        prefs().edit().putString("favs", list.joinToString("|")).apply()
        Toast.makeText(
            this,
            if (added) "${item.label} added to Favorites" else "${item.label} removed from Favorites",
            Toast.LENGTH_SHORT
        ).show()
        updateOrbitAppMeta()
    }

    // ---------- Watch + Listen helpers ----------

    private fun isMusicApp(pkg: String): Boolean = MusicApps.isMusic(this, pkg)

    private val musicListener: (TvSystem.NowPlaying?) -> Unit = { _ -> updateOrbitRadioMeta() }

    private fun mediaPackages(): Set<String> = defaultMediaPackages

    /** Remember the last video app and the last music app opened from this launcher. */
    private fun recordMedia(pkg: String) {
        val key = if (isMusicApp(pkg)) "last_music" else if (pkg in mediaPackages()) "last_media" else return
        prefs().edit()
            .putString("${key}_pkg", pkg)
            .putLong("${key}_time", System.currentTimeMillis())
            .apply()
    }

    // ---------- Open apps/titles ----------

    /** Movies / Live shortcuts: Bizflix when installed. */
    private fun openTarget(slot: String, name: String) {
        if (BizflixContent.installed(this)) {
            when (slot) {
                "movies" -> BizflixContent.openApp(this)
                "live" -> BizflixContent.openChannels247(this)
            }
            return
        }
        Toast.makeText(this, "Bizflix isn't installed, so $name can't open.", Toast.LENGTH_SHORT).show()
    }

    /**
     * Open a trending movie in Bizflix: the exact title's detail page (TMDB id from the feed).
     * Falls back to Bizflix search when an id is missing.
     */
    private fun openMovie(subjectId: String?, title: String) {
        val item = trendingMovies.firstOrNull { it.subjectId == subjectId && subjectId != null } ?: trendingMovies.firstOrNull { it.title == title }
        if (!BizflixContent.installed(this)) {
            Toast.makeText(this, "Bizflix isn't installed", Toast.LENGTH_SHORT).show()
            return
        }
        val id = item?.tmdbId ?: subjectId?.toIntOrNull() ?: item?.subjectId?.toIntOrNull()
        if (id != null) {
            prefs().edit().putLong("last_movie_time", System.currentTimeMillis()).apply()
            recordMedia(BizflixContent.PKG)
            BizflixContent.openDetails(
                this, id, title, item?.mediaType == "tv",
                year = 0,
                posterPath = tmdbPath(item?.tileUrl),
                backdropPath = tmdbPath(item?.backdropUrl),
                overview = item?.overview
            )
            return
        }
        Toast.makeText(this, "Searching Bizflix for $title", Toast.LENGTH_SHORT).show()
        BizflixContent.openSearch(this, title)
    }

    /** "https://image.tmdb.org/t/p/w780/abc.jpg" -> "/abc.jpg" (Bizflix's intent extras take TMDB paths). */
    private fun tmdbPath(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        val i = url.indexOf("/t/p/")
        if (i < 0) return null
        val rest = url.substring(i + 5)
        val slash = rest.indexOf('/')
        return if (slash >= 0) rest.substring(slash) else null
    }

    private fun playMusicAppFromHome(pkg: String) {
        recordMedia(pkg)
        if (MusicSessions.resume(this, pkg)) {
            Toast.makeText(this, "Playing on ${WatchListen.appLabel(this, pkg)}", Toast.LENGTH_SHORT).show()
        } else {
            TvSystem.resumeOrLaunch(this, pkg)
        }
    }

    // ---------- Justified PlayFy / MovieBox leftovers removed ----------

    private fun openLastLiveChannel() {
        val p = prefs()
        val id = p.getString("last_live_id", null) ?: return
        if (id.contains(":") && BizflixContent.installed(this)) {
            val provider = id.substringBefore(":")
            val index = id.substringAfter(":").toIntOrNull()
            if (index != null) {
                BizflixContent.openChannel(this, provider, index, p.getString("last_live_name", null))
                return
            }
        }
        Toast.makeText(this, "Open Bizflix from the Live row", Toast.LENGTH_SHORT).show()
    }

    // ---------- TMDB (Bizflix catalogue) ----------

    private var trendingRefreshScheduled = false
    private val hourlyTrending = object : Runnable {
        override fun run() { trendingRefreshScheduled = false; fetchTrending() }
    }

    private fun fetchTrending() {
        fetchTmdbTrending()
        if (!trendingRefreshScheduled) {
            trendingRefreshScheduled = true
            val host: View = orbit ?: return
            host.postDelayed(hourlyTrending, 3_600_000L)
        }
    }

    private fun fetchTmdbTrending() {
        Thread {
            try {
                val url = URL("https://api.themoviedb.org/3/trending/all/week")
                val conn = url.openConnection() as HttpsURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                TmdbAuth.apply(conn)

                val code = conn.responseCode
                if (code == 200) {
                    val responseString = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(responseString)
                    val results = json.getJSONArray("results")
                    val list = ArrayList<TmdbItem>()

                    for (i in 0 until results.length()) {
                        val item = results.getJSONObject(i)
                        val title = item.optString("title").ifEmpty { item.optString("name", "Unknown Title") }
                        val overview = item.optString("overview", "")
                        val backdropPath = item.optString("backdrop_path", "")
                        val posterPath = item.optString("poster_path", "")
                        val mediaType = item.optString("media_type", "movie")

                        val backdropUrl = if (backdropPath.isNotEmpty()) "https://image.tmdb.org/t/p/w1280$backdropPath" else ""
                        val tileUrl = if (backdropPath.isNotEmpty()) {
                            "https://image.tmdb.org/t/p/w780$backdropPath"
                        } else if (posterPath.isNotEmpty()) {
                            "https://image.tmdb.org/t/p/w300$posterPath"
                        } else {
                            ""
                        }

                        val id = item.optInt("id", 0)
                        list.add(TmdbItem(title, overview, backdropUrl, tileUrl, mediaType, tmdbId = id.takeIf { it > 0 }))
                    }

                    runOnUiThread {
                        if (list.isNotEmpty()) trendingMovies = list
                        trendingRetries = 0
                        updateHeroAndShelves()
                    }
                } else {
                    runOnUiThread {
                        if (trendingMovies.isEmpty()) {
                            trendingMessage("Couldn't load trending titles (error $code).")
                        }
                    }
                }
                conn.disconnect()
            } catch (e: Exception) {
                runOnUiThread {
                    if (trendingRetries < trendingRetryDelays.size) {
                        trendingMessage("Loading trending titles…")
                        val delay = trendingRetryDelays[trendingRetries++]
                        val host: View = orbit ?: return@runOnUiThread
                        host.postDelayed({ if (trendingMovies.isEmpty()) fetchTmdbTrending() }, delay)
                    } else {
                        trendingMessage("Couldn't load trending titles. Check the TV's internet connection.")
                    }
                }
            }
        }.start()
    }

    private var trendingRetries = 0
    private val trendingRetryDelays = longArrayOf(3000, 6000, 10000, 20000, 30000)

    private fun trendingMessage(text: String) {
        orbit?.setItemMeta(1, text)
    }

    private fun updateHeroAndShelves() {
        updateOrbitTrendingMeta()
    }
}

package app.tvhome.launcher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Opens an app and selects an entry in it for you (a PlayFy match, a YouCine channel), through the accessibility
 * helper: find the entry's text on screen and click it; if it is not there, try the app's own tabs (navSteps),
 * then scroll the list. Gives up after 25 s with a message.
 * Also "refresh": open the app just long enough for its list to be read, then come back home.
 */
internal object Tapper {
    private class Job(val pkg: String, val title: String?, val navSteps: List<String>, val until: Long) {
        var stepsTried = 0
        var scrolls = 0
        var keys = 0
        var rowDone = false
        var firstSeen = 0L
        var resumed = false
        var sawHeading = false
        var oks = 0
        var confirmed = false
        var lastAction = 0L
    }

    private var job: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private var service: AccessibilityService? = null

    fun attach(s: AccessibilityService?) { service = s }

    // ---------- Spotify Smart Shuffle (shuffle + algorithmic recommendations), driven on the playlist screen ----------
    // The TV's media framework has no shuffle control, so the only way is Spotify's own button. When the launcher
    // opens a playlist Spotify auto-plays it in order; this turns on Smart Shuffle and presses Play, then returns.
    private const val SPOTIFY = "com.spotify.tv.android"

    fun enableSpotifyShuffle(ctx: Context, returnPkg: String?) {
        val s = service ?: return
        val until = SystemClock.uptimeMillis() + 12_000
        var shuffled = false
        fun step() {
            if (SystemClock.uptimeMillis() > until) { if (returnPkg != null) backTo(ctx, returnPkg); return }
            val root = try { s.rootInActiveWindow } catch (_: Exception) { null }
            if (root == null || root.packageName?.toString() != SPOTIFY) { main.postDelayed({ step() }, 400); return }
            if (!shuffled) {
                // "Enable smart shuffle" (or plain "Enable shuffle"); skip if already enabled ("Disable…")
                val btn = root.findAccessibilityNodeInfosByText("shuffle").firstOrNull {
                    val t = (it.text ?: it.contentDescription)?.toString()?.lowercase() ?: ""
                    t.contains("enable") && t.contains("shuffle")
                }
                if (btn != null) { clickNode(btn); shuffled = true; main.postDelayed({ step() }, 900); return }
                // Already on, or button not found yet: give it a moment, then just press Play
                shuffled = true
                main.postDelayed({ step() }, 600)
                return
            }
            // Press Play to start (Smart Shuffle plays a shuffled, recommendation-mixed order)
            clickText(root, "Play")
            if (returnPkg != null) main.postDelayed({ backTo(ctx, returnPkg) }, 1500)
        }
        main.postDelayed({ step() }, 1200)
    }

    /**
     * Open an app and run a search in it: find its "Search" control, click it, type the query and press Enter.
     * Best-effort and generic (apps differ), reusing the accessibility helper.
     */
    fun searchIn(ctx: Context, pkg: String, query: String) {
        val s = service
        TvSystem.launchApp(ctx, pkg)
        if (s == null) return
        val until = SystemClock.uptimeMillis() + 15_000
        var clickedSearch = false
        var typed = false
        fun step() {
            if (SystemClock.uptimeMillis() > until) return
            val root = try { s.rootInActiveWindow } catch (_: Exception) { null }
            if (root == null || root.packageName?.toString() != pkg) { main.postDelayed({ step() }, 500); return }
            if (!clickedSearch) {
                val btn = root.findAccessibilityNodeInfosByText("Search").firstOrNull()
                    ?: root.findAccessibilityNodeInfosByText("search").firstOrNull()
                if (btn != null && clickNode(btn)) { clickedSearch = true; main.postDelayed({ step() }, 1500); return }
                main.postDelayed({ step() }, 600); return
            }
            if (!typed) {
                typed = true
                typeByClicking(s, pkg, query.trim().lowercase(), 0)
            }
        }
        main.postDelayed({ step() }, 1200)
    }

    private fun letterKey(root: AccessibilityNodeInfo, key: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByText(key).firstOrNull {
            (it.text ?: it.contentDescription)?.toString()?.trim()?.lowercase() == key
        }

    /**
     * Type a query by clicking the on-screen keyboard's letter keys one by one (MovieBox and most TV apps use a
     * custom keyboard that ignores injected text). If there's no on-screen keyboard, fall back to injected text.
     */
    private fun typeByClicking(s: AccessibilityService, pkg: String, q: String, i: Int) {
        if (i >= q.length) {
            main.postDelayed({ TvSystem.shellAsync(s, "input keyevent KEYCODE_ENTER") }, 500)
            return
        }
        val root = try { s.rootInActiveWindow } catch (_: Exception) { null }
        if (root == null || root.packageName?.toString() != pkg) return
        // First letter missing a grid key → this app uses a real text field; inject the whole query instead
        if (i == 0 && letterKey(root, q[0].toString()) == null) {
            TvSystem.shellAsync(s, "input text ${q.replace(" ", "%s")}")
            main.postDelayed({ TvSystem.shellAsync(s, "input keyevent KEYCODE_ENTER") }, 700)
            return
        }
        val ch = q[i]
        (if (ch == ' ') letterKey(root, "space") else letterKey(root, ch.toString()))?.let { clickNode(it) }
        main.postDelayed({ typeByClicking(s, pkg, q, i + 1) }, 320)
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable && !n.isFocusable) n = n.parent
        val t = n ?: return false
        t.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun backTo(ctx: Context, pkg: String) {
        TvSystem.shellAsync(ctx, "am stack list") { out ->
            val id = out?.lines()?.firstOrNull { it.contains("taskId=") && it.contains("$pkg/") }
                ?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: return@shellAsync
            try {
                (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(id, 0)
            } catch (_: Exception) {
            }
        }
    }

    // How to reach the list when the entry is not on the first screen. "@row:X" = the first card of the row titled X.
    // PlayFy's home already lists every match (just scroll); YouCine's channels open from its home "Livestream" row.
    private val navFor = mapOf(
        AppCatalog.PLAYFY to emptyList(),
        AppCatalog.YOUCINE to listOf("@row:Livestream")
    )

    fun play(ctx: Context, pkg: String, title: String) {
        if (service == null) {
            Toast.makeText(ctx, "Opening ${WatchListen.appLabel(ctx, pkg)}… pick it there", Toast.LENGTH_SHORT).show()
            TvSystem.launchApp(ctx, pkg)
            return
        }
        job = Job(pkg, title, navFor[pkg] ?: emptyList(), SystemClock.uptimeMillis() + 35_000)
        android.util.Log.i("TvTap", "play $pkg $title")
        // Already open (a channel picked from the Live card over YouCine): don't restart it
        // (YouCine is reopened from its home screen unless its channel list is showing: Down presses start from the top)
        val root = try { service?.rootInActiveWindow } catch (_: Exception) { null }
        val front = root?.packageName?.toString()
        val onYouCineList = front == AppCatalog.YOUCINE &&
            root.findAccessibilityNodeInfosByText("LiveStream").any { it.text?.toString() == "LiveStream" }
        when {
            pkg == AppCatalog.YOUCINE && !onYouCineList -> resumeYouCine(ctx, job!!)
            front != pkg -> TvSystem.launchApp(ctx, pkg)
        }
        tick()
    }

    /**
     * YouCine left on a live channel (or its channel list) is still on that screen in the background: bring that
     * task back as it is instead of reopening the app, which always starts again at the splash and home screens.
     * Falls back to opening the app when YouCine was closed or left elsewhere.
     */
    // YouCine's task and whether it was left on a live screen, noted while YouCine is in front (asking the TV with
    // "am stack list" at pick time costs about a second)
    @Volatile private var youCineTask: Int? = null
    @Volatile private var youCineOnLive = false
    private var youCineTaskCheckedAt = 0L

    /** Called by the helper's regular screen read while YouCine is in front. */
    fun noteYouCine(ctx: Context, root: AccessibilityNodeInfo) {
        TvSystem.warmUpTvCtl(ctx)
        youCineOnLive = AppCatalog.isYouCinePlayer(root) ||
            root.findAccessibilityNodeInfosByText("LiveStream").any { it.text?.toString() == "LiveStream" }
        val now = SystemClock.uptimeMillis()
        if (youCineTask != null && now - youCineTaskCheckedAt < 10_000) return
        youCineTaskCheckedAt = now
        TvSystem.shellAsync(ctx, "am stack list") { out ->
            // YouCine leaves old tasks behind each time it is opened from its icon: the one on screen is the one to resume
            val line = out?.lines()?.firstOrNull {
                it.contains("taskId=") && it.contains("${AppCatalog.YOUCINE}/") && it.contains("visible=true")
            } ?: return@shellAsync
            youCineTask = line?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        }
    }

    private fun resumeYouCine(ctx: Context, j: Job) {
        val app = ctx.applicationContext
        val id = youCineTask
        if (youCineOnLive && id != null) {
            j.resumed = true
            try {
                (app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(id, 0)
            } catch (_: Exception) {
                youCineTask = null
            }
            // Not back within 2 s (the task was gone): open YouCine the long way
            main.postDelayed({
                val front = try { service?.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
                if (job === j && front != AppCatalog.YOUCINE) {
                    j.resumed = false
                    youCineTask = null
                    TvSystem.launchApp(app, AppCatalog.YOUCINE)
                }
            }, 2000)
            return
        }
        TvSystem.shellAsync(app, "am stack list") { out ->
            val line = out?.lines()?.firstOrNull { it.contains("taskId=") && it.contains("${AppCatalog.YOUCINE}/") }
            val onLive = line?.substringAfter("topActivity=", "")?.contains("com.live.ui") == true
            val id = line?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            main.post {
                if (onLive && id != null) {
                    j.resumed = true
                    try {
                        (app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(id, 0)
                        return@post
                    } catch (_: Exception) {
                        j.resumed = false
                    }
                }
                TvSystem.launchApp(app, AppCatalog.YOUCINE)
            }
        }
    }

    private fun key(ctx: Context, j: Job, code: String) {
        j.keys++
        j.lastAction = SystemClock.uptimeMillis()
        android.util.Log.i("TvTap", "key $code")
        TvSystem.pressKeys(ctx, listOf(code))
    }

    private fun texts(n: AccessibilityNodeInfo, d: Int = 0): List<String> {
        if (d > 5) return emptyList()
        val own = listOfNotNull((n.text ?: n.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() })
        return own + (0 until n.childCount).flatMap { i -> n.getChild(i)?.let { texts(it, d + 1) } ?: emptyList() }
    }

    private fun channelName(t: String) = t.replace(Regex("""^\d+\s+"""), "").trim()
    private fun channelNum(t: String) = Regex("""^(\d+)\s""").find(t.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Several presses of one key in one go (moving through a long channel list). */
    private fun keys(ctx: Context, j: Job, code: String, count: Int) {
        j.keys += count
        // The list takes a moment to catch up with several presses: read it again only after that
        j.lastAction = SystemClock.uptimeMillis() + 300
        android.util.Log.i("TvTap", "keys $code x$count")
        TvSystem.pressKeys(ctx, List(count) { code })
    }

    /**
     * YouCine only reacts to the remote, so it is driven with key presses, as you would:
     * - playing a channel: OK shows the numbered channel list; Up/Down straight to the channel's number, OK.
     * - home screen: Down to the Livestream row (once the page has loaded it), OK on its card to start playing,
     *   then the channel list as above (or OK directly when the card is the channel).
     */
    private fun youCineStep(s: AccessibilityService, j: Job, root: AccessibilityNodeInfo) {
        if (j.keys >= 120) return
        val title = j.title ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        // YouCine's card label sits beside the focused card (same parent), not inside it
        val ft = focused?.let { f ->
            texts(f) + (f.parent?.takeIf { it.childCount <= 3 }?.let { texts(it) } ?: emptyList())
        } ?: emptyList()
        if (ft.any { channelName(it).equals(title, true) }) {
            // Seen on two reads in a row before OK (the screen can lag behind the presses)
            if (!j.confirmed) {
                j.confirmed = true
                j.lastAction = SystemClock.uptimeMillis() - 200
                return
            }
            key(s, j, "KEYCODE_DPAD_CENTER")
            job = null
            return
        }
        j.confirmed = false
        val catalog = AppCatalog.entries(s, j.pkg)
        if (AppCatalog.isYouCinePlayer(root)) {
            val list = AppCatalog.numberedChannels(root)
            if (list.isEmpty()) {
                // OK opens the channel list over the picture
                if (j.oks < 3) { j.oks++; key(s, j, "KEYCODE_DPAD_CENTER") }
                return
            }
            val at = ft.firstNotNullOfOrNull { channelNum(it) }
            val target = list.firstOrNull { it.second.equals(title, true) }?.first
                ?: catalog.firstOrNull { it.title.equals(title, true) }?.num
            if (at != null && target != null && target != at) {
                val n = minOf(Math.abs(target - at), 20)
                keys(s, j, if (target < at) "KEYCODE_DPAD_UP" else "KEYCODE_DPAD_DOWN", n)
            } else {
                key(s, j, "KEYCODE_DPAD_DOWN")
            }
            return
        }
        val known = catalog.map { it.title.lowercase() }
        val onList = root.findAccessibilityNodeInfosByText("LiveStream").any { it.text?.toString() == "LiveStream" }
        if (onList) {
            // YouCine's own channel list screen: Up or Down toward the channel (saved order)
            val at = ft.firstNotNullOfOrNull { t -> known.indexOf(t.lowercase()).takeIf { it >= 0 } }
            val target = known.indexOf(title.lowercase())
            key(s, j, if (at != null && target in 0 until at) "KEYCODE_DPAD_UP" else "KEYCODE_DPAD_DOWN")
            return
        }
        // Home screen: on a Livestream card, OK starts that channel; the player's list then leads to ours
        if (ft.any { it.lowercase() in known.toSet() }) {
            key(s, j, "KEYCODE_DPAD_CENTER")
            return
        }
        // Move toward the "Livestream" heading only once the page has loaded it (keys pressed while the page is
        // still loading run past the row); Up if the focus already went below it
        val heading = root.findAccessibilityNodeInfosByText("Livestream").firstOrNull { it.text?.toString()?.trim() == "Livestream" }
        if (heading == null) {
            when {
                j.sawHeading -> key(s, j, "KEYCODE_DPAD_UP")
                SystemClock.uptimeMillis() - j.firstSeen > 9000 -> key(s, j, "KEYCODE_DPAD_DOWN")
            }
            return
        }
        j.sawHeading = true
        val hb = android.graphics.Rect().also { heading.getBoundsInScreen(it) }
        val fb = android.graphics.Rect().also { focused?.getBoundsInScreen(it) }
        key(s, j, if (focused != null && fb.top > hb.bottom + 40) "KEYCODE_DPAD_UP" else "KEYCODE_DPAD_DOWN")
    }

    /** Open the app so its list gets read, then return home once it was (or after 12 s). */
    fun refresh(ctx: Context, pkg: String) {
        val app = ctx.applicationContext
        job = Job(pkg, null, navFor[pkg] ?: emptyList(), SystemClock.uptimeMillis() + 12_000)
        var done = false
        val l: (String) -> Unit = { p -> if (p == pkg && !done) { done = true; main.postDelayed({ finishRefresh(app) }, 1500) } }
        AppCatalog.addListener(l)
        main.postDelayed({ AppCatalog.removeListener(l); if (!done) { done = true; finishRefresh(app) } }, 12_000)
        TvSystem.launchApp(app, pkg)
        tick()
    }

    private fun finishRefresh(ctx: Context) {
        job = null
        TvSystem.shellAsync(ctx, "am start -a android.intent.action.MAIN -c android.intent.category.HOME")
    }

    private val tickRunnable = Runnable { tick() }

    /** Runs every 600 ms while a job is open, and on the app's screen changes. */
    fun tick() {
        main.removeCallbacks(tickRunnable)
        val j = job ?: return
        val s = service ?: return
        val now = SystemClock.uptimeMillis()
        if (now > j.until) {
            job = null
            if (j.title != null) Toast.makeText(s, "Couldn't find \"${j.title}\" in ${WatchListen.appLabel(s, j.pkg)}", Toast.LENGTH_LONG).show()
            return
        }
        main.postDelayed(tickRunnable, if (j.pkg == AppCatalog.YOUCINE) 250 else 600)
        val root = s.rootInActiveWindow ?: return
        if (root.packageName?.toString() != j.pkg) return
        // Let the screen settle after each step (YouCine's key presses need less)
        if (now - j.lastAction < (if (j.pkg == AppCatalog.YOUCINE) 450 else 1200)) return
        if (j.title == null) {
            // Refresh: just get to the list screen
            if (j.stepsTried < j.navSteps.size && !j.navSteps[j.stepsTried].startsWith("@row:") &&
                step(root, j.navSteps[j.stepsTried])) j.lastAction = now
            j.stepsTried++
            return
        }
        if (j.pkg == AppCatalog.YOUCINE) {
            // Wait for the home page to finish loading (its rows appear a few seconds after the splash)
            if (j.firstSeen == 0L) j.firstSeen = now
            if (now - j.firstSeen < (if (j.resumed) 300 else 2500)) return
            youCineStep(s, j, root)
            return
        }
        if (clickText(root, j.title)) {
            job = null
            return
        }
        j.lastAction = now
        // Not on this screen. A row to open first ("@row:X", once): select its first card when it is on screen,
        // otherwise press Down like the remote would (YouCine builds its home rows only as they come into view).
        val row = j.navSteps.firstOrNull { it.startsWith("@row:") }
        if (row != null && !j.rowDone) {
            if (step(root, row)) { j.rowDone = true; return }
            if (j.keys < 10) {
                j.keys++
                TvSystem.shellAsync(s, "input keyevent KEYCODE_DPAD_DOWN")
                return
            }
            j.rowDone = true
        }
        // Then the app's tabs, then scroll the list
        while (j.stepsTried < j.navSteps.size) {
            val step = j.navSteps[j.stepsTried++]
            if (step.startsWith("@row:")) continue
            if (step(root, step)) return
        }
        if (j.scrolls < 15 && scrollForward(root)) j.scrolls++
    }

    private fun step(root: AccessibilityNodeInfo, s: String): Boolean =
        if (s.startsWith("@row:")) clickFirstInRow(root, s.removePrefix("@row:")) else clickText(root, s)

    /** The first card of the list that follows the heading with this text. */
    private fun clickFirstInRow(root: AccessibilityNodeInfo, heading: String): Boolean {
        val h = root.findAccessibilityNodeInfosByText(heading)
            .firstOrNull { it.text?.toString()?.trim().equals(heading, true) } ?: return false
        var container: AccessibilityNodeInfo? = h
        // The row is the heading's next sibling (or its parent's / grandparent's next sibling)
        repeat(3) {
            val p = container?.parent ?: return@repeat
            var after = false
            for (i in 0 until p.childCount) {
                val c = p.getChild(i) ?: continue
                if (after) {
                    firstClickable(c)?.let { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS); return it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }
                if (c == container || c == h) after = true
            }
            container = p
        }
        return false
    }

    private fun firstClickable(n: AccessibilityNodeInfo, d: Int = 0): AccessibilityNodeInfo? {
        if (d > 6) return null
        if (n.isClickable && n.childCount > 0 || n.isClickable && d > 0) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> firstClickable(c, d + 1)?.let { return it } }
        return null
    }

    /**
     * Click the item whose text is exactly t (or starts with it), through its clickable parent.
     * "A vs B" (a match): the card that shows both team names.
     */
    private fun clickText(root: AccessibilityNodeInfo, t: String): Boolean {
        val teams = t.split(" vs ", limit = 2)
        if (teams.size == 2) return clickCardWith(root, teams[0], teams[1])
        val nodes = root.findAccessibilityNodeInfosByText(t)
        val match = nodes.firstOrNull { (it.text ?: it.contentDescription)?.toString()?.trim() == t }
            ?: nodes.firstOrNull { (it.text ?: it.contentDescription)?.toString()?.trim()?.startsWith(t) == true }
            ?: return false
        var n: AccessibilityNodeInfo? = match
        while (n != null && !n.isClickable && !n.isFocusable) n = n.parent
        val target = n ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun clickCardWith(root: AccessibilityNodeInfo, a: String, b: String): Boolean {
        for (node in root.findAccessibilityNodeInfosByText(a)) {
            if (node.text?.toString()?.trim() != a) continue
            var n: AccessibilityNodeInfo? = node
            while (n != null && !n.isClickable && !n.isFocusable) n = n.parent
            val card = n ?: continue
            if (card.findAccessibilityNodeInfosByText(b).any { it.text?.toString()?.trim() == b }) {
                card.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                return card.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        return false
    }

    private fun scrollForward(root: AccessibilityNodeInfo): Boolean {
        var best: AccessibilityNodeInfo? = null
        var bestSize = 0
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25) return
            if (n.isScrollable) {
                val r = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                val size = r.width() * r.height()
                if (size > bestSize) { best = n; bestSize = size }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return best?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
    }
}

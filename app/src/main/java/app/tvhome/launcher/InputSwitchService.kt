package app.tvhome.launcher

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout

/**
 * Accessibility helper, enabled with adb (TvSystem keeps it enabled):
 * - Menu card over other apps: the Menu key in any player app opens our Menu card in an overlay window, and the
 *   remote drives the card while it is open (the window never takes focus, the keys are filtered here).
 *   The home screen and the TV's own sources (HDMI, TV) keep their own Menu handling.
 * - Input tiles fallback: when switching through adb is not possible, the launcher opens the firmware's source list
 *   (HotkeyService in com.hikeen.tvsettings) and this service clicks the requested entry as soon as it appears.
 */
class InputSwitchService : AccessibilityService() {

    companion object {
        private var instance: InputSwitchService? = null
        private var pendingEntry: String? = null
        private var pendingUntil = 0L

        fun isRunning(): Boolean = instance != null
        fun dumpScreen() { instance?.dumpScreen() }
        fun forceScreensaver() { instance?.showScreensaver() }
        /** A full-screen layer over everything (karaoke lyrics); false when the helper isn't running. Main thread. */
        fun showOverlay(v: android.view.View): Boolean {
            val s = instance ?: return false
            s.hideScreensaver()
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE
            )
            return try { (s.getSystemService(WINDOW_SERVICE) as WindowManager).addView(v, lp); true } catch (_: Exception) { false }
        }
        fun removeOverlay(v: android.view.View) {
            val s = instance ?: return
            try { (s.getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) {}
        }
        fun goHome() { instance?.goHome() }

        /**
         * A key from the phone remote, handled as if pressed on the TV remote: first by this helper (Menu card,
         * screensaver, colour buttons, Home), otherwise sent to the TV. Keys injected straight into Android skip the
         * helper, so the Menu key from the phone would never open the launcher's Menu without this.
         */
        fun remoteKey(ctx: android.content.Context, code: Int) {
            val s = instance
            if (s == null) { TvSystem.pressKeys(ctx, listOf(KeyEvent.keyCodeToString(code))); return }
            s.mainHandler.post {
                val now = SystemClock.uptimeMillis()
                if (s.onKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))) s.onKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
                else TvSystem.pressKeys(s, listOf(KeyEvent.keyCodeToString(code)))
            }
        }
        fun checkCrowd() { instance?.checkCrowd(true) }
        /** The activity in front, as last reported to the helper (e.g. YouCine's LivePlayActivity). */
        val currentScreen: String? get() = instance?.screen
        /** Package of the app in front (for the phone remote). */
        val topApp: String? get() = instance?.topPackage()

        /** Remember which entry to click; the request expires after 5 s so a later Source press is left alone. */
        fun request(entry: String) {
            pendingEntry = entry
            pendingUntil = SystemClock.uptimeMillis() + 5000
        }

        // Apps whose own Menu key we leave alone: this launcher, the TV player (sources) and the TV's settings
        private val keepOwnMenu = setOf(
            "app.tvhome.launcher",
            "com.hisilicon.tvui",
            "com.hikeen.tvsettings",
            "com.hikeen.tv.factorymenu"
        )
    }

    private var overlay: FrameLayout? = null
    private var panel: OverlayPanel? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var greenDownAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MusicWatcher.start(this)
        MusicWatcher.addListener(musicListener)
        Tapper.attach(this)
        SoundPresets.restore(this)
        RemoteButtons.startWatcher(this)
        PhoneRemote.start(this)
        try {
            val f = android.content.IntentFilter("app.bizflix.tv.PLAY_INFO")
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(playInfoReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(playInfoReceiver, f)
        } catch (_: Exception) {
        }
        lastInteraction = SystemClock.uptimeMillis()
        mainHandler.postDelayed(screensaverCheck, 30_000)
    }

    /** Bizflix's player tells us the stream it is playing, so Orbit's PiP card can mirror it. */
    private val playInfoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "app.bizflix.tv.PLAY_INFO") return
            val url = intent.getStringExtra("url") ?: return
            android.util.Log.i("TvHome", "PLAY_INFO state=${intent.getStringExtra("state")} title=${intent.getStringExtra("title")} url=${url.take(60)}")
            val title = intent.getStringExtra("title") ?: ""
            val durationMs = intent.getLongExtra("durationMs", 0L)
            val positionMs = intent.getLongExtra("positionMs", 0L)
            if (durationMs > 0L && title.isNotEmpty()) {
                try {
                    getSharedPreferences("tvhome", MODE_PRIVATE).edit()
                        .putString("relay_title", title).putLong("relay_pos", positionMs).putLong("relay_dur", durationMs)
                        .apply()
                } catch (_: Exception) {
                }
            }
            StreamRelay.onInfo(
                StreamRelay.Info(
                    url = url,
                    mime = intent.getStringExtra("mime") ?: "",
                    ua = intent.getStringExtra("ua") ?: "",
                    referer = intent.getStringExtra("referer") ?: "",
                    origin = intent.getStringExtra("origin") ?: "",
                    cookie = intent.getStringExtra("cookie") ?: "",
                    title = intent.getStringExtra("title") ?: "",
                    isLive = intent.getBooleanExtra("isLive", false),
                    state = intent.getStringExtra("state") ?: "playing",
                    positionMs = intent.getLongExtra("positionMs", 0L),
                    durationMs = intent.getLongExtra("durationMs", 0L),
                    at = intent.getLongExtra("ts", System.currentTimeMillis())
                )
            )
        }
    }

    override fun onDestroy() {
        MusicWatcher.removeListener(musicListener)
        Tapper.attach(null)
        RemoteButtons.stopWatcher()
        mainHandler.removeCallbacks(screensaverCheck)
        mainHandler.removeCallbacks(bfPlayerScan)
        mainHandler.removeCallbacks(pipHomeRunnable)
        runCatching { unregisterReceiver(playInfoReceiver) }
        hideScreensaver()
        hideChip()
        removeOverlay()
        instance = null
        super.onDestroy()
    }

    // ---------- Now-playing tile over other apps ----------
    // Bottom right, small and see-through, never focused or touched: the song playing in the music app, with
    // moving bars. Shown while music plays and another app (not the music app, not the home screen) is in front.
    private var chip: android.widget.LinearLayout? = null
    private var chipTitle: android.widget.TextView? = null
    private var chipArtist: android.widget.TextView? = null
    private var chipBars: List<android.view.View> = emptyList()
    private val musicListener: (TvSystem.NowPlaying?) -> Unit = { updateChip() }
    private val barAnimation = object : Runnable {
        override fun run() {
            chipBars.forEach { it.animate().scaleY((0.25 + Math.random() * 0.75).toFloat()).setDuration(220).start() }
            mainHandler.postDelayed(this, 240)
        }
    }

    private val chipCheck = Runnable { updateChip() }

    private fun updateChip() {
        val np = MusicWatcher.latest
        val top = topPackage()
        val show = np != null && np.playing && top != null && top != np.pkg &&
            top != packageName && top != "com.android.systemui"
        if (!show || np == null) {
            hideChip()
            return
        }
        showChip(np)
    }

    private fun showChip(np: TvSystem.NowPlaying) {
        if (chip == null) {
            val ctx = this
            fun dp(v: Int) = ctx.dpPx(v)
            val bars = (0 until 3).map {
                android.view.View(ctx).apply {
                    setBackgroundColor(android.graphics.Color.parseColor("#22C55E"))
                    pivotY = dp(14).toFloat()
                }
            }
            val barBox = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.BOTTOM
                bars.forEachIndexed { i, b ->
                    addView(b, android.widget.LinearLayout.LayoutParams(dp(3), dp(14)).apply { if (i > 0) leftMargin = dp(2) })
                }
            }
            val title = android.widget.TextView(ctx).apply {
                setTextColor(android.graphics.Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(260)
            }
            val artist = android.widget.TextView(ctx).apply {
                setTextColor(android.graphics.Color.parseColor("#B3FFFFFF"))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(260)
            }
            val texts = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(title)
                addView(artist)
            }
            val box = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(14), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(android.graphics.Color.parseColor("#A6101420"))
                }
                addView(barBox)
                addView(texts, android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(10) })
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
                x = dp(32)
                y = dp(32)
            }
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, lp)
            } catch (_: Exception) {
                return
            }
            chip = box
            chipTitle = title
            chipArtist = artist
            chipBars = bars
            mainHandler.post(barAnimation)
        }
        val app = WatchListen.appLabel(this, np.pkg)
        chipTitle?.text = np.title ?: app
        chipArtist?.text = listOfNotNull(np.artist, app.takeIf { np.title != null }).joinToString(" · ")
    }

    private fun hideChip() {
        val c = chip ?: return
        mainHandler.removeCallbacks(barAnimation)
        chip = null
        chipBars = emptyList()
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(c)
        } catch (_: Exception) {
        }
    }

    private var lastProfileApp: String? = null

    override fun onInterrupt() {}

    // ---------- Now-playing screensaver (shown by us; this TV's firmware never starts Android dreams) ----------
    // After the chosen idle delay with no remote input, and only on the home screen or a music app (never over a
    // video), a full-screen now-playing view appears. Any key dismisses it.
    private var lastInteraction = 0L
    private var screensaverShownAt = 0L
    private var screensaver: android.view.View? = null
    private var screensaverTitle: android.widget.TextView? = null
    private var screensaverArtist: android.widget.TextView? = null
    private var screensaverKicker: android.widget.TextView? = null
    private var screensaverClock: AnalogClockView? = null
    // Which screensaver face: "analog" (default), "digital", "nowplaying" (the original now-playing card), or "dj"
    // (the AI DJ's two decks, DjScreenView).
    private var screensaverStyle: String = "analog"
    private val screensaverListener: (TvSystem.NowPlaying?) -> Unit = { if (screensaver != null) renderScreensaver(it) }

    /** A big, dim analog clock drawn with Canvas (dim greys on black, easy on the panel in a dark room). */
    private inner class AnalogClockView(ctx: android.content.Context) : android.view.View(ctx) {
        private fun p(color: String) = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = android.graphics.Color.parseColor(color); strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private val dial = p("#30363F").apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = dpPx(3).toFloat() }
        private val tick = p("#3A4150")
        private val hourHand = p("#5B6472").apply { strokeWidth = dpPx(10).toFloat() }
        private val minHand = p("#5B6472").apply { strokeWidth = dpPx(6).toFloat() }
        private val secHand = p("#3E8E7E").apply { strokeWidth = dpPx(2).toFloat() }   // thin dim accent, sweeps smoothly
        private val dot = p("#6B7280")
        // Redraw ~30x/s so the seconds hand sweeps continuously (not ticking) while the screensaver is up.
        private val sweep = object : Runnable {
            override fun run() { if (isAttachedToWindow) { invalidate(); postOnAnimationDelayed(this, 33) } }
        }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); post(sweep) }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(sweep) }
        override fun onDraw(cv: android.graphics.Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val r = minOf(width, height) / 2f - dpPx(8)
            cv.drawCircle(cx, cy, r, dial)
            for (i in 0 until 12) {
                val a = Math.toRadians(i * 30.0)
                val hour = i % 3 == 0
                val inner = if (hour) r * 0.84f else r * 0.90f
                tick.strokeWidth = dpPx(if (hour) 4 else 2).toFloat()
                cv.drawLine(
                    cx + Math.sin(a).toFloat() * inner, cy - Math.cos(a).toFloat() * inner,
                    cx + Math.sin(a).toFloat() * r * 0.97f, cy - Math.cos(a).toFloat() * r * 0.97f, tick
                )
            }
            val c = java.util.Calendar.getInstance()
            val sec = c.get(java.util.Calendar.SECOND) + (c.get(java.util.Calendar.MILLISECOND) / 1000.0)   // fractional → smooth sweep
            val m = c.get(java.util.Calendar.MINUTE) + sec / 60.0
            val h = c.get(java.util.Calendar.HOUR) + m / 60.0
            val ha = Math.toRadians(h * 30.0)
            val ma = Math.toRadians(m * 6.0)
            val sa = Math.toRadians(sec * 6.0)
            cv.drawLine(cx, cy, cx + Math.sin(ha).toFloat() * r * 0.5f, cy - Math.cos(ha).toFloat() * r * 0.5f, hourHand)
            cv.drawLine(cx, cy, cx + Math.sin(ma).toFloat() * r * 0.8f, cy - Math.cos(ma).toFloat() * r * 0.8f, minHand)
            // seconds hand with a short counterweight tail
            cv.drawLine(cx - Math.sin(sa).toFloat() * r * 0.12f, cy + Math.cos(sa).toFloat() * r * 0.12f,
                cx + Math.sin(sa).toFloat() * r * 0.88f, cy - Math.cos(sa).toFloat() * r * 0.88f, secHand)
            cv.drawCircle(cx, cy, dpPx(7).toFloat(), dot)
        }
    }

    private val screensaverCheck = object : Runnable {
        override fun run() {
            maybeShowScreensaver()
            mainHandler.postDelayed(this, 20_000)
        }
    }

    private fun screensaverDelayMs(): Long =
        getSharedPreferences("tvhome", MODE_PRIVATE).getLong("ss_delay_ms", 600000L)

    private fun maybeShowScreensaver() {
        if (screensaver != null || Karaoke.on) return
        // The Orbit PiP card is a real stream playing inside this app: a clock over it would hide the video
        // the viewer is still watching, so the screensaver waits until the card stops playing.
        if (OrbitHomeView.pipPlaying) return
        val delay = screensaverDelayMs()
        val idle = SystemClock.uptimeMillis() - lastInteraction
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val top = topPackage()
        val safe = top == null || top == packageName || MusicApps.isMusic(this, top)
        android.util.Log.i("TvScreen", "maybeSS delay=$delay idle=$idle interactive=${pm.isInteractive} top=$top safe=$safe")
        if (delay <= 0L) return
        if (idle < delay) return
        if (!pm.isInteractive) return
        if (!safe) return                        // only over the home screen or a music app, never over a video
        showScreensaver()
    }

    private val clockTick = object : Runnable {
        override fun run() {
            if (screensaver == null) return
            renderScreensaver(MusicWatcher.latest)   // keep the clock current, whether or not music is playing
            mainHandler.postDelayed(this, 30_000)
        }
    }

    private fun screensaverStylePref(): String =
        getSharedPreferences("tvhome", MODE_PRIVATE).getString("ss_style", "analog") ?: "analog"

    private fun showScreensaver() {
        fun dp(v: Int) = dpPx(v)
        val center = android.view.Gravity.CENTER
        val style = screensaverStylePref()
        screensaverStyle = style
        val np = style == "nowplaying"
        // Top line: a small label. For the now-playing face it's "NOW PLAYING · …"; otherwise the date.
        val kicker = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.parseColor(if (np) "#7DD3FC" else "#6E7684"))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (np) 16f else 21f)
            // Clock faces get a light, wide-tracked face for a more premium look; the now-playing face keeps its bold label.
            typeface = if (np) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
            letterSpacing = if (np) 0.15f else 0.32f; gravity = center
        }
        // Digital clock / now-playing title (not used by the analog face).
        val title = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.parseColor(if (np) "#FFFFFF" else "#4B5563"))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (np) 44f else 150f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD; maxLines = if (np) 2 else 1; gravity = center; includeFontPadding = false
        }
        // Bottom line: now-playing (clock faces) or the artist (now-playing face).
        val artist = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.parseColor(if (np) "#B3FFFFFF" else "#6B7280"))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (np) 24f else 22f); maxLines = 1; gravity = center
        }
        val clock = if (style == "analog") AnalogClockView(this) else null
        val djFace = if (style == "dj") DjScreenView(this) else null
        val orbitFace = if (style == "orbit") OrbitScreensaverView(this) else null
        screensaverKicker = kicker; screensaverTitle = title; screensaverArtist = artist; screensaverClock = clock
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; gravity = center
            setPadding(dp(48), dp(48), dp(48), dp(48))
            addView(kicker)
            if (clock != null) {
                addView(clock, android.widget.LinearLayout.LayoutParams(dp(440), dp(440)).apply { topMargin = dp(12); bottomMargin = dp(4) })
            } else {
                addView(title)
            }
            addView(artist, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        }
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(if (style == "orbit") android.graphics.Color.parseColor("#0c0d11") else android.graphics.Color.BLACK)
            addView(djFace ?: orbitFace ?: col, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { gravity = center })
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        )
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(root, lp)
        } catch (_: Exception) {
            return
        }
        screensaver = root
        screensaverShownAt = SystemClock.uptimeMillis()
        renderScreensaver(MusicWatcher.latest)
        MusicWatcher.addListener(screensaverListener)
        mainHandler.post(clockTick)
    }

    private fun renderScreensaver(np: TvSystem.NowPlaying?) {
        val now = java.util.Date()
        val playing = np != null && np.playing
        if (screensaverStyle == "dj" || screensaverStyle == "orbit") return   // those faces draw themselves
        if (screensaverStyle == "nowplaying") {
            // Original face: now-playing when something plays, otherwise a clock.
            if (playing) {
                screensaverKicker?.text = "NOW PLAYING · ${WatchListen.appLabel(this, np!!.pkg).uppercase()}"
                screensaverTitle?.text = np!!.title ?: WatchListen.appLabel(this, np.pkg)
                screensaverArtist?.text = np.artist ?: ""
            } else {
                screensaverKicker?.text = "BIZZFY TV"
                screensaverTitle?.text = android.text.format.DateFormat.getTimeFormat(this).format(now)
                screensaverArtist?.text = android.text.format.DateFormat.getLongDateFormat(this).format(now)
            }
            screensaverArtist?.visibility = android.view.View.VISIBLE
            return
        }
        // Clock faces (analog / digital): date on top, now-playing as a small line below, both always showing the clock.
        screensaverKicker?.text = android.text.format.DateFormat.getLongDateFormat(this).format(now).uppercase()
        if (screensaverStyle == "analog") screensaverClock?.invalidate()
        else screensaverTitle?.text = android.text.format.DateFormat.getTimeFormat(this).format(now)
        if (playing) {
            val line = listOfNotNull(np!!.title, np.artist).joinToString("  —  ").ifEmpty { WatchListen.appLabel(this, np.pkg) }
            screensaverArtist?.text = "♪  $line"
            screensaverArtist?.visibility = android.view.View.VISIBLE
        } else {
            screensaverArtist?.text = ""
            screensaverArtist?.visibility = android.view.View.GONE
        }
    }

    private fun hideScreensaver() {
        val s = screensaver ?: return
        screensaver = null
        screensaverClock = null
        MusicWatcher.removeListener(screensaverListener)
        mainHandler.removeCallbacks(clockTick)
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(s) } catch (_: Exception) {}
    }

    // ---------- Soft warning when many apps are open ----------
    // On this 1 GB TV every open app slows the others down (and the TV closes apps on its own when memory runs out).
    // More than three apps open, or little memory left: a small note at the top right for a few seconds, at most
    // once every 10 minutes.
    private var lastCrowdNotice = 0L
    private val crowdCheck = Runnable { checkCrowd() }

    private fun userApps(): Set<String> {
        val pm = packageManager
        val skip = setOf(packageName, "com.hisilicon.tvui", "com.hikeen.tvsettings", "com.android.tv.settings")
        return listOf(android.content.Intent.CATEGORY_LEANBACK_LAUNCHER, android.content.Intent.CATEGORY_LAUNCHER)
            .flatMap { c ->
                pm.queryIntentActivities(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(c), 0)
                    .map { it.activityInfo.packageName }
            }.filter { it !in skip }.toSet()
    }

    private fun memAvailableMb(): Int = try {
        java.io.File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }
            .filter { it.isDigit() }.toInt() / 1024
    } catch (_: Exception) {
        999
    }

    fun checkCrowd(force: Boolean = false) {
        if (!force && SystemClock.uptimeMillis() - lastCrowdNotice < 10 * 60_000L) return
        val mem = memAvailableMb()
        // Count apps with an open task (what the TV's own recents row shows), not background service
        // processes. Tailscale/Play Store keep a process alive, so this used to claim "4 apps open" with
        // nothing open, and "Close all" then killed the VPN, which the keeper restarted.
        TvSystem.runningUserApps(this) { running ->
            android.util.Log.i("TvCrowd", "open=${running.size} ${running.joinToString(",")} mem=${mem}MB")
            if (running.size > 3 || (running.size >= 2 && mem < 150)) {
                lastCrowdNotice = SystemClock.uptimeMillis()
                showNotice("${running.size} apps open · the TV may slow down", "Hold Home to see them and close some")
            }
        }
    }

    private var notice: android.view.View? = null

    private fun showNotice(title: String, detail: String) {
        notice?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {} }
        fun dp(v: Int) = dpPx(v)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(android.graphics.Color.parseColor("#E6161B27"))
                setStroke(dp(1), android.graphics.Color.parseColor("#66F59E0B"))
            }
            addView(android.widget.TextView(this@InputSwitchService).apply {
                text = "⚠  $title"
                setTextColor(android.graphics.Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            addView(android.widget.TextView(this@InputSwitchService).apply {
                text = detail
                setTextColor(android.graphics.Color.parseColor("#B3FFFFFF"))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            })
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.END
            x = dp(32)
            y = dp(28)
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, lp)
        } catch (_: Exception) {
            return
        }
        notice = box
        mainHandler.postDelayed({
            if (notice === box) {
                notice = null
                try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(box) } catch (_: Exception) {}
            }
        }, 7000)
    }

    // Home: a short press goes on as a normal Home; held for 600 ms it opens our Recent apps card instead of the
    // TV's own recents screen (the firmware opens that from its Home handling, which runs after this filter).
    private var homeHeld = false
    private val homeLongPress = Runnable {
        homeHeld = true
        showRecents()
    }

    private fun handleHome(event: KeyEvent): Boolean {
        // Bizflix's player supports picture-in-picture: ask it to shrink into PiP, then bring the launcher up
        // behind the PiP window.
        if (topIsBizflixPlaying()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                try {
                    sendBroadcast(android.content.Intent("app.bizflix.tv.ENTER_PIP").setPackage(BizflixContent.PKG))
                } catch (_: Exception) {
                }
                mainHandler.removeCallbacks(pipHomeRunnable)
                mainHandler.postDelayed(pipHomeRunnable, 450L)
            }
            return true
        }
        android.util.Log.i("TvHome", "HOME action=${event.action} repeat=${event.repeatCount} top=${topPackage()}")
        // Diagnostic: `settings put global tvhome_home_test consume` makes short-home only consume the key (no
        // navigation), to see whether consuming alone keeps the foreground app (YouCine) alive.
        val mode = try { android.provider.Settings.Global.getString(contentResolver, "tvhome_home_test") } catch (_: Exception) { null }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                homeHeld = false
                rememberStreamingBeforeHome()
                mainHandler.removeCallbacks(homeLongPress)
                mainHandler.postDelayed(homeLongPress, 600)
            }
            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(homeLongPress)
                if (!homeHeld && mode != "consume") {
                    panel?.hide()
                    goHome()
                }
            }
        }
        return true
    }

    /**
     * For Orbit's PiP card: what was in front and whether a video was actually playing when Home was pressed.
     * The streaming app usually pauses as soon as it loses focus, so this is captured on the Home key-down.
     */
    private fun rememberStreamingBeforeHome() {
        val top = try { topPackage() } catch (_: Exception) { null } ?: return
        if (top == packageName) return
        val playing = try {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).isMusicActive
        } catch (_: Exception) {
            false
        }
        try {
            getSharedPreferences("tvhome", MODE_PRIVATE).edit()
                .putString("left_pkg", top)
                .putBoolean("left_playing", playing && BizflixContent.StreamingApps.isStreaming(top))
                .putLong("left_time", System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
    }

    /**
     * True when the app in front is Bizflix's player, a video is playing, and the installed Bizflix declares
     * picture-in-picture support. In that case Home enters PiP first.
     */
    private val pipHomeRunnable = Runnable {
        panel?.hide()
        goHome()
    }

    private fun topIsBizflixPlaying(): Boolean {
        // Only worth asking for system PiP when the firmware actually has it. The Vitron TV does not
        // (no android.software.picture_in_picture), so the request would fail and Bizflix would pause on
        // leaving, which kills the mirrored stream the Orbit card needs.
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        val top = try { topPackage() } catch (_: Exception) { null } ?: return false
        if (top != BizflixContent.PKG) return false
        val playing = try {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).isMusicActive
        } catch (_: Exception) {
            false
        }
        if (!playing) return false
        return try {
            val ai = packageManager.getActivityInfo(
                android.content.ComponentName(BizflixContent.PKG, "app.bizflix.tv.ui.player.PlayerActivity"), 0
            )
            (ai.flags and 0x400000) != 0   // ActivityInfo.FLAG_SUPPORTS_PICTURE_IN_PICTURE (hidden constant, bit 22)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Home as an ordinary switch to the launcher. Android's own Home action also tells the app in front "Home was
     * pressed", and some apps close themselves on that (YouCine finishes and exits a second later); brought up like
     * any other app, the launcher leaves them running in the background. Android's Home is the fallback.
     */
    fun goHome() {
        val top = topPackage()
        if (top == null || top == packageName) return
        // Bring the launcher's own task to the front (no system Home → the app we leave keeps running). The launcher
        // task id comes from "am stack list"; moveTaskToFront works from here and does not make YouCine quit.
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        TvSystem.shellAsync(this, "am stack list") { out ->
            val id = out?.lines()?.firstOrNull { it.contains("taskId=") && it.contains("$packageName/") }
                ?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            mainHandler.post {
                if (id != null) {
                    try { am.moveTaskToFront(id, 0); android.util.Log.i("TvHome", "goHome moveTaskToFront $id"); return@post }
                    catch (e: Exception) { android.util.Log.w("TvHome", "moveTaskToFront: $e") }
                }
                try {
                    startActivity(android.content.Intent(this, MainActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                    android.util.Log.i("TvHome", "goHome startActivity")
                } catch (e: Exception) { android.util.Log.w("TvHome", "goHome startActivity: $e") }
            }
        }
    }

    private fun showRecents() {
        val host = overlay ?: addOverlay() ?: run { performGlobalAction(GLOBAL_ACTION_RECENTS); return }
        val p = panel ?: OverlayPanel(this, host).also {
            it.onHidden = { removeOverlay() }
            panel = it
        }
        TvMenus.showRecents(this, p)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        lastInteraction = SystemClock.uptimeMillis()
        // Any key dismisses the screensaver and is swallowed so it doesn't also act on the app underneath
        if (screensaver != null) {
            if (event.action == KeyEvent.ACTION_UP) hideScreensaver()
            return true
        }
        // karaoke lyrics on screen: Back ends karaoke (other keys pass, e.g. the volume)
        if (Karaoke.on && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) Karaoke.set(this, false)
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_HOME) return handleHome(event)
        // Red button: next sound preset (speakers and home theatre)
        if (event.keyCode == KeyEvent.KEYCODE_PROG_RED) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) SoundPresets.cycle(this)
            return true
        }
        // Green button: Spotify play/pause in the background; held, opens Spotify on screen
        if (event.keyCode == KeyEvent.KEYCODE_PROG_GREEN) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) greenDownAt = SystemClock.uptimeMillis()
            if (event.action == KeyEvent.ACTION_UP) {
                if (SystemClock.uptimeMillis() - greenDownAt >= 700) SpotifyPlay.openOnScreen(this) else SpotifyPlay.toggleInBackground(this)
            }
            return true
        }
        // Netflix / YouTube / Yellow / Blue: open the app chosen in Settings > Remote buttons
        if (RemoteButtons.handle(this, event)) return true
        if (event.keyCode > 255 && event.action == KeyEvent.ACTION_DOWN) android.util.Log.i("TvHome", "key ${event.keyCode} not handled")
        val p = panel
        if (p != null && p.isShowing) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) p.hide()
                return true
            }
            return p.handleKey(event)
        }
        if (event.keyCode != KeyEvent.KEYCODE_MENU) return false
        val top = topPackage() ?: return false
        if (top in keepOwnMenu) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showMenu(top)
        return true
    }

    private fun topPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (_: Exception) {
        null
    }

    private fun showMenu(top: String) {
        val host = overlay ?: addOverlay() ?: return
        val p = panel ?: OverlayPanel(this, host).also {
            it.onHidden = { removeOverlay() }
            panel = it
        }
        // Not host.post: the overlay is removed as soon as the card closes, and results (toasts) arrive after that
        TvMenus.showMenu(this, p, top) { f -> mainHandler.post(f) }
    }

    /** Full-screen, untouchable, never-focused window that only holds the card. */
    private fun addOverlay(): FrameLayout? {
        return try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val host = FrameLayout(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(host, lp)
            overlay = host
            host
        } catch (_: Exception) {
            null
        }
    }

    private fun removeOverlay() {
        val host = overlay ?: return
        overlay = null
        panel = null
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(host)
        } catch (_: Exception) {
        }
    }

    // ---------- Lists read from PlayFy and YouCine (AppCatalog), and selecting an entry for you (Tapper) ----------
    private var screen: String? = null
    private val catalogScan = Runnable {
        val root = try { rootInActiveWindow } catch (_: Exception) { null }
        val pkg = root?.packageName?.toString()
        if (root != null && (pkg == AppCatalog.PLAYFY || pkg == AppCatalog.YOUCINE || pkg == AppCatalog.MBOX)) {
            try { AppCatalog.scan(this, pkg, root, screen) } catch (_: Exception) {}
            if (pkg == AppCatalog.YOUCINE) try { Tapper.noteYouCine(this, root) } catch (_: Exception) {}
        }
    }

    // Bizflix's player: reads its seek bar and duration while the controls are up, so Orbit can show real progress
    private val bfPlayerScan = object : Runnable {
        override fun run() {
            if (screensaver != null) return
            val root = try { rootInActiveWindow } catch (_: Exception) { null }
            if (root == null || root.packageName?.toString() != BizflixContent.PKG) return
            try { BizflixContent.scanPlayer(this@InputSwitchService, root) } catch (_: Exception) {}
            mainHandler.postDelayed(this, 2500)
        }
    }

    private fun catalogEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Activities only (dialogs and views also send this event)
            event.className?.toString()?.takeIf { it.contains("Activity") }?.let { screen = it }
        }
        if (pkg == BizflixContent.PKG) {
            mainHandler.removeCallbacks(bfPlayerScan)
            mainHandler.postDelayed(bfPlayerScan, 700)
            return
        }
        if (pkg != AppCatalog.PLAYFY && pkg != AppCatalog.YOUCINE && pkg != AppCatalog.MBOX) return
        Tapper.tick()
        // At most one read every 2 s: these apps redraw constantly (match timers), so waiting for quiet never ends
        if (!scanPending) {
            scanPending = true
            mainHandler.postDelayed({ scanPending = false; catalogScan.run() }, 2000)
        }
    }
    private var scanPending = false

    /** adb debugging: the current screen's nodes (depth, class, flags, text) to logcat tag TvScreen. */
    fun dumpScreen() {
        val root = rootInActiveWindow ?: return
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo, d: Int) {
            if (d > 30) return
            val t = (n.text ?: n.contentDescription)?.toString()?.replace('\n', ' ')
            val flags = (if (n.isClickable) "C" else "") + (if (n.isFocusable) "F" else "") + (if (n.isScrollable) "S" else "") + (if (n.isFocused) "*" else "")
            android.util.Log.i("TvScreen", "${" ".repeat(d)}${n.className?.toString()?.substringAfterLast('.')} [$flags] ${n.viewIdResourceName ?: ""} ${t ?: ""}")
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        android.util.Log.i("TvScreen", "screen=$screen pkg=${root.packageName}")
        walk(root, 0)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { catalogEvent(it) }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // When another app's window appears, drop the screensaver (but DON'T treat it as user activity: background
            // apps fire window events on their own, which would keep resetting the idle timer so the screensaver never
            // appears. Real activity is a remote key press, handled in onKeyEvent). A short grace after showing stops
            // our own overlay's window event from dismissing it instantly.
            val wpkg = event.packageName?.toString()
            val isActivityWindow = event.className?.toString()?.contains("Activity") == true
            if (wpkg == packageName) {
                // The launcher just came to the front: if Bizflix was playing a second ago, offer the PiP card.
                if (StreamRelay.playingRecently() != null) {
                    StreamRelay.showOnHome = true
                    try {
                        getSharedPreferences("tvhome", MODE_PRIVATE).edit()
                            .putString("left_pkg", BizflixContent.PKG)
                            .putBoolean("left_playing", true)
                            .putLong("left_time", System.currentTimeMillis()).apply()
                    } catch (_: Exception) {
                    }
                }
            } else if (isActivityWindow && wpkg != BizflixContent.PKG) {
                // The viewer opened some other app: the mini player is no longer relevant
                StreamRelay.showOnHome = false
            }
            if (wpkg != null && wpkg != packageName) {
                if (screensaver != null && SystemClock.uptimeMillis() - screensaverShownAt > 1500L) hideScreensaver()
            }
            event.packageName?.toString()?.let { RecentApps.record(this, it) }
            // A different app came to the front: apply its saved picture/sound profile (once per app change)
            event.packageName?.toString()?.let { pkg ->
                if (pkg != lastProfileApp && pkg != packageName && (event.className?.toString()?.contains("Activity") == true)) {
                    lastProfileApp = pkg
                    if (Profiles.has(this, pkg)) mainHandler.postDelayed({ Profiles.apply(this, pkg) }, 800)
                }
            }
            // A different app in front: check how many apps are open (soft warning when the TV gets crowded)
            mainHandler.removeCallbacks(crowdCheck)
            mainHandler.postDelayed(crowdCheck, 3000)
            // A different app in front: show or hide the now-playing tile (once the window has settled)
            mainHandler.removeCallbacks(chipCheck)
            mainHandler.postDelayed(chipCheck, 400)
        }
        val entry = pendingEntry ?: return
        if (SystemClock.uptimeMillis() > pendingUntil) {
            pendingEntry = null
            return
        }
        for (w in windows) {
            val root = w.root ?: continue
            if (root.packageName?.toString() != "com.hikeen.tvsettings") continue
            val match = root.findAccessibilityNodeInfosByText(entry).firstOrNull { it.text?.toString() == entry } ?: continue
            var node: AccessibilityNodeInfo? = match
            while (node != null && !node.isClickable) node = node.parent
            if (node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                pendingEntry = null
                return
            }
        }
    }
}

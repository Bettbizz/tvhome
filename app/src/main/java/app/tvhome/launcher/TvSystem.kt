package app.tvhome.launcher

import android.content.Context
import android.os.PowerManager
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Things this firmware only lets its own system user do (switching inputs, choosing the sound output).
 * The launcher reaches them through the TV's network adb on 127.0.0.1:5555, the same access a PC gets with
 * "adb shell"; on this userdebug firmware "su 1000" then runs a command as the system user.
 * The first connection shows the TV's "Allow USB debugging?" prompt once ("Always allow" keeps it).
 */
internal object TvSystem {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var dadb: Dadb? = null
    private var keyPair: AdbKeyPair? = null
    private var arcKeeperStarted = false

    // Sound output codes used by the TV's audio service (VnAudioManager)
    private const val OUT_SPEAKER = 2
    private const val OUT_ARC = 262144

    private fun keys(ctx: Context): AdbKeyPair {
        keyPair?.let { return it }
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub).also { keyPair = it }
    }

    /** Runs a shell command on the TV; null when adb is unreachable or not allowed yet. Worker thread only. */
    private fun shell(ctx: Context, command: String): String? {
        for (attempt in 0..1) {
            try {
                val d = dadb ?: Dadb.create("127.0.0.1", 5555, keys(ctx), connectTimeout = 3000, socketTimeout = 15000)
                    .also { dadb = it }
                return d.shell(command).allOutput
            } catch (_: Throwable) {
                try { dadb?.close() } catch (_: Throwable) {}
                dadb = null
            }
        }
        return null
    }

    /** A separate adb connection to this TV for a long-running session (no read timeout); the caller closes it. */
    fun openDadb(ctx: Context): Dadb =
        Dadb.create("127.0.0.1", 5555, keys(ctx.applicationContext), connectTimeout = 3000, socketTimeout = 0)

    /** Synchronous root shell (dadb to self + su). Call off the main thread only. */
    fun rootShell(ctx: Context, command: String): String? = shell(ctx.applicationContext, command)

    /**
     * The TV player sets persist.sys.isTV=true while an input is on screen, and while it is true the framework's
     * "Home" is the TV player on the last input (ActivityTaskManagerService.getHomeIntent) - also at boot.
     * The stock Zeasn launcher cleared it; this launcher does the same whenever it is shown and at boot.
     */
    fun clearBootToTv(ctx: Context) {
        val app = ctx.applicationContext
        worker.execute { shell(app, "su 1000 setprop persist.sys.isTV false") }
    }

    /**
     * After a boot: clear the flag, then go Home. Starting the launcher from its boot receiver is blocked as a
     * background start (at that moment the framework still treats the TV player as Home), but adb's shell may.
     */
    fun openHomeAfterBoot(ctx: Context) {
        val app = ctx.applicationContext
        worker.execute {
            shell(app, "su 1000 setprop persist.sys.isTV false; am start -a android.intent.action.MAIN -c android.intent.category.HOME")
        }
    }

    /** Switches to a TV source id (9 = HDMI1, 10 = HDMI2, 3 = AV, 18 = DVB-T, 1 = DVB-C, 0 = ATV). */
    fun switchInput(ctx: Context, sourceId: Int, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext
        worker.execute {
            val out = shell(app, "su 1000 am start -n com.hisilicon.tvui/.MainActivity -f 0x10030000 --ei SourceName $sourceId")
            done(out != null && out.contains("Starting") && !out.contains("Error") && !out.contains("Exception"))
        }
    }

    /**
     * Silence one app (Android's PLAY_AUDIO switch: its video keeps playing, its sound is dropped).
     * Undo with "allow": on this firmware an explicit "default" also counts as muted.
     */
    fun setAppMuted(ctx: Context, pkg: String, muted: Boolean, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        worker.execute {
            shell(app, "appops set $pkg PLAY_AUDIO ${if (muted) "ignore" else "allow"}")
            done()
        }
    }

    /**
     * Stop one app from taking audio focus, so starting its video does not pause music playing in another app.
     * (Blocking the music app instead does not work: Spotify then refuses to play.)
     */
    fun setAppFocusBlocked(ctx: Context, pkg: String, blocked: Boolean, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        worker.execute {
            shell(app, "appops set $pkg TAKE_AUDIO_FOCUS ${if (blocked) "ignore" else "allow"}")
            done()
        }
    }

    /** Result on the worker thread; null when unknown. */
    fun isAppMuted(ctx: Context, pkg: String, done: (Boolean?) -> Unit) {
        val app = ctx.applicationContext
        worker.execute { done(shell(app, "appops get $pkg PLAY_AUDIO")?.contains("ignore")) }
    }

    /** Open a URI (e.g. a MovieBox deep link) through the adb shell's VIEW intent. */
    fun startActivityView(ctx: Context, uri: String) {
        shellAsync(ctx, "am start -a android.intent.action.VIEW -d '$uri'")
    }

    /** Turn Wi-Fi off and on again (through the adb shell) to recover from a dropped connection. */
    fun reconnectWifi(ctx: Context) {
        shellAsync(ctx, "svc wifi disable; sleep 2; svc wifi enable")
    }

    /** Any shell command on the worker; done gets its output (null when adb is unreachable). */
    fun shellAsync(ctx: Context, command: String, done: (String?) -> Unit = {}) {
        val app = ctx.applicationContext
        worker.execute { done(shell(app, command)) }
    }

    /**
     * Start an activity through adb's shell, which may start activities from the background (an accessibility
     * service may not). Falls back to a normal start.
     */
    fun startActivity(ctx: Context, component: String, extras: String = "") {
        val app = ctx.applicationContext
        worker.execute {
            val out = shell(app, "am start -n $component $extras")
            if (out == null || out.contains("Error")) {
                try {
                    val cn = android.content.ComponentName.unflattenFromString(component) ?: return@execute
                    app.startActivity(android.content.Intent().setComponent(cn).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Close apps completely (Recent apps "Clear all"). Never this launcher. */
    fun closeApps(ctx: Context, pkgs: List<String>) {
        val app = ctx.applicationContext
        val list = pkgs.filter { it != app.packageName && it.matches(Regex("[A-Za-z0-9_.]+")) }
        if (list.isEmpty()) return
        worker.execute { shell(app, list.joinToString("; ") { "am force-stop $it" }) }
    }

    /** Every app the viewer can launch (leanback or normal launcher entry), minus this launcher and the TV's own screens. */
    fun launchableUserApps(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val skip = setOf(
            ctx.packageName, "com.hisilicon.tvui", "com.hikeen.tvsettings", "com.android.tv.settings"
        )
        return listOf(android.content.Intent.CATEGORY_LEANBACK_LAUNCHER, android.content.Intent.CATEGORY_LAUNCHER)
            .flatMap { c ->
                pm.queryIntentActivities(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(c), 0)
                    .map { it.activityInfo.packageName }
            }
            .filter { it !in skip }
            .toSet()
    }

    /**
     * Apps that have an open task right now — i.e. what the TV's own recents row shows — not every process.
     * Counting processes was wrong: Tailscale and the Play Store keep background service processes, so the
     * "N apps open" note claimed 4 apps when nothing was open, and "Close all" force-stopped the VPN,
     * which TailscaleKeeper then restarted. Delivered on the main thread.
     */
    fun runningUserApps(ctx: Context, done: (List<String>) -> Unit) {
        val app = ctx.applicationContext
        val apps = launchableUserApps(app)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        worker.execute {
            val out = shell(app, "am stack list")
            val running = if (out == null) emptyList() else out.lines()
                .mapNotNull { Regex("""taskId=\d+:\s*([\w.]+)/""").find(it)?.groupValues?.get(1) }
                .filter { it in apps }
                .distinct()
            main.post { done(running) }
        }
    }

    // ---------- Background music (Watch + Listen) ----------
    // The music app is Android's "media button session" while it plays (video apps here don't register one), so
    // media keys reach it while another app is on screen. Its track comes from dumpsys media_session.

    class NowPlaying(val pkg: String, val title: String?, val artist: String?, val playing: Boolean)

    /** What the media button session is playing; null when none. Result on the worker thread. */
    fun nowPlaying(ctx: Context, done: (NowPlaying?) -> Unit) {
        val app = ctx.applicationContext
        worker.execute {
            val out = shell(app, "dumpsys media_session") ?: return@execute done(null)
            val lines = out.lines()
            val pkg = Regex("""Media button session is ([\w.]+)/""").find(out)?.groupValues?.get(1) ?: return@execute done(null)
            val start = lines.indexOfFirst { it.trim() == "package=$pkg" }
            var state = 0
            var title: String? = null
            var artist: String? = null
            if (start >= 0) {
                for (l in lines.drop(start + 1).take(60)) {
                    if (l.trim().startsWith("package=")) break
                    Regex("""state=PlaybackState \{state=(\d+)""").find(l)?.let { state = it.groupValues[1].toInt() }
                    Regex("""description=(.*)""").find(l)?.let {
                        val parts = it.groupValues[1].split(", ")
                        title = parts.getOrNull(0)?.takeIf { s -> s.isNotBlank() && s != "null" }
                        artist = parts.getOrNull(1)?.takeIf { s -> s.isNotBlank() && s != "null" }
                    }
                }
            }
            done(NowPlaying(pkg, fixUtf8(title), fixUtf8(artist), state == 3))
        }
    }

    /**
     * dumpsys output comes back decoded as Windows-1252, so a UTF-8 track title like "That's" arrives as "Thatâ€™s".
     * Re-encode to 1252 bytes and read them back as UTF-8 to recover the original. Guarded so plain ASCII is untouched.
     */
    private fun fixUtf8(s: String?): String? {
        if (s == null || (!s.contains('Ã') && !s.contains('â') && !s.contains('Â'))) return s
        return try {
            val decoded = String(s.toByteArray(charset("windows-1252")), Charsets.UTF_8)
            if (decoded.contains('�')) s else decoded
        } catch (_: Exception) { s }
    }

    /**
     * play-pause, next or previous for the media button session, sent as media keys (Android routes them to
     * that session; "cmd media_session dispatch" fails on this firmware with "packageName may not be empty").
     */
    fun mediaKey(ctx: Context, key: String, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        val code = when (key) {
            "next" -> "KEYCODE_MEDIA_NEXT"
            "previous" -> "KEYCODE_MEDIA_PREVIOUS"
            else -> "KEYCODE_MEDIA_PLAY_PAUSE"
        }
        worker.execute {
            shell(app, "input keyevent $code")
            done()
        }
    }

    /** Put the TV to sleep like the Power button (only if the screen is on, so it never wakes it instead). */
    fun goToSleep(ctx: Context) {
        val app = ctx.applicationContext
        worker.execute {
            val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm == null || pm.isInteractive) shell(app, "input keyevent KEYCODE_POWER")
        }
    }

    /** Open an installed app by package name (its TV launcher entry, or its phone one). */
    fun launchApp(ctx: Context, pkg: String) {
        val pm = ctx.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return
        val cn = intent.component ?: return
        startActivity(ctx, cn.flattenToShortString())
    }

    /**
     * If the app is already running, bring its task to the front as it was (no splash); otherwise open it fresh.
     * Lets apps like YouCine resume on the channel they were on instead of reloading.
     */
    fun resumeOrLaunch(ctx: Context, pkg: String) {
        val app = ctx.applicationContext
        shellAsync(app, "am stack list") { out ->
            val id = out?.lines()?.firstOrNull { it.contains("taskId=") && it.contains("$pkg/") }
                ?.let { Regex("""taskId=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            if (id != null) {
                try {
                    (app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(id, 0)
                    return@shellAsync
                } catch (_: Exception) {
                }
            }
            launchApp(app, pkg)
        }
    }

    private const val A11Y = "app.tvhome.launcher/.InputSwitchService"

    /** Android drops the accessibility helper when the app is updated; add it back if it is missing. */
    private fun ensureAccessibilityHelper(ctx: Context) {
        shell(
            ctx,
            "s=\$(settings get secure enabled_accessibility_services); case \"\$s\" in *$A11Y*) ;; null|'') " +
                "settings put secure enabled_accessibility_services $A11Y;; *) " +
                "settings put secure enabled_accessibility_services \"\$s:$A11Y\";; esac; " +
                "settings put secure accessibility_enabled 1"
        )
    }

    // ---------- TvCtl session (picture / sound settings) ----------
    // Apps may not load the TV's native library, so TvCtl runs as the system user through adb. Starting it takes
    // ~20 s on this TV, so one "serve" session is kept open on its own thread and connection and fed one command
    // per line.
    private val tvCtlWorker = Executors.newSingleThreadExecutor()
    private var tvCtlDadb: Dadb? = null
    private var tvCtlStream: dadb.AdbShellStream? = null
    private val tvCtlBuffer = StringBuilder()

    private fun tvCtlReadLine(stream: dadb.AdbShellStream): String? {
        while (true) {
            val nl = tvCtlBuffer.indexOf("\n")
            if (nl >= 0) {
                val line = tvCtlBuffer.substring(0, nl).trim()
                tvCtlBuffer.delete(0, nl + 1)
                return line
            }
            when (val p = stream.read()) {
                is dadb.AdbShellPacket.StdOut -> tvCtlBuffer.append(String(p.payload))
                is dadb.AdbShellPacket.StdError -> {}
                is dadb.AdbShellPacket.Exit -> return null
            }
        }
    }

    private fun tvCtlSession(ctx: Context): dadb.AdbShellStream? {
        tvCtlStream?.let { return it }
        val apk = ctx.applicationInfo.sourceDir
        val d = Dadb.create("127.0.0.1", 5555, keys(ctx), connectTimeout = 3000, socketTimeout = 90000)
        val s = d.openShell(
            "su 1000 sh -c 'CLASSPATH=/system/framework/HitvShare.jar:$apk exec app_process /system/bin app.tvhome.launcher.TvCtl serve'"
        )
        tvCtlBuffer.setLength(0)
        // Wait for "ready" (the slow start)
        while (true) {
            val line = tvCtlReadLine(s) ?: run { s.close(); d.close(); return null }
            if (line == "ready") break
        }
        tvCtlDadb = d
        tvCtlStream = s
        return s
    }

    private fun tvCtlReset() {
        try { tvCtlStream?.close() } catch (_: Throwable) {}
        try { tvCtlDadb?.close() } catch (_: Throwable) {}
        tvCtlStream = null
        tvCtlDadb = null
    }

    /**
     * Remote key presses for the launcher's helper: through the running TvCtl session when it is up (milliseconds),
     * otherwise "input keyevent" (about a second per call on this TV).
     */
    fun pressKeys(ctx: Context, codes: List<String>) {
        if (tvCtlStream != null) {
            tvCtl(ctx, "key", *codes.toTypedArray()) { answer ->
                if (answer?.startsWith("ok") != true) shellAsync(ctx, "input keyevent " + codes.joinToString(" "))
            }
        } else {
            shellAsync(ctx, "input keyevent " + codes.joinToString(" "))
        }
    }

    /** Run a TvCtl command (see TvCtl). Result: its one-line answer, or null; delivered on the TvCtl thread. */
    fun tvCtl(ctx: Context, vararg args: String, done: (String?) -> Unit = {}) {
        val app = ctx.applicationContext
        tvCtlLastUse = android.os.SystemClock.uptimeMillis()
        tvCtlWorker.execute {
            var answer: String? = null
            for (attempt in 0..1) {
                try {
                    val s = tvCtlSession(app) ?: break
                    s.write(args.joinToString(" ") + "\n")
                    answer = tvCtlReadLine(s)
                    if (answer != null) break
                    tvCtlReset()
                } catch (_: Throwable) {
                    tvCtlReset()
                }
            }
            done(answer)
        }
    }

    /** Start the TvCtl session in the background so the Menu's picture/sound cards answer at once later. */
    fun warmUpTvCtl(ctx: Context) {
        if (tvCtlStream == null) tvCtl(ctx, "get")
    }

    // The TvCtl session holds about 40 MB on a 1 GB TV: close it after 15 min without use. It starts again when
    // YouCine or the home screen comes up (warmUpTvCtl), or with the next command (about 20 s that time).
    @Volatile private var tvCtlLastUse = 0L

    private fun closeIdleTvCtl() {
        if (tvCtlStream != null && android.os.SystemClock.uptimeMillis() - tvCtlLastUse > 15 * 60_000L) {
            tvCtlWorker.execute { tvCtlReset() }
        }
    }

    /** Parse the answer of "get" into name -> value(s). */
    fun parseTvState(answer: String?): Map<String, String> =
        answer?.takeIf { !it.startsWith("error") }?.split(" ")?.mapNotNull {
            val i = it.indexOf('=')
            if (i > 0) it.substring(0, i) to it.substring(i + 1) else null
        }?.toMap() ?: emptyMap()

    /** The TV's current source id (persist.sys.memorysource), or null. Result on the worker thread. */
    fun currentSource(ctx: Context, done: (Int?) -> Unit) {
        val app = ctx.applicationContext
        worker.execute { done(shell(app, "getprop persist.sys.memorysource")?.trim()?.toIntOrNull()) }
    }

    /** true = home theatre (ARC), false = TV speakers, null = unknown. Result on the worker thread. */
    fun soundOnHomeTheatre(ctx: Context, done: (Boolean?) -> Unit) {
        val app = ctx.applicationContext
        worker.execute { done(readOutput(app)?.let { it == OUT_ARC }) }
    }

    /**
     * Sound to the TV speakers (also turns the automatic ARC off, or it would switch straight back), or to the
     * home theatre (turns it back on). Done = whether the home theatre is on, so the caller can explain silence.
     */
    fun setSoundOnHomeTheatre(ctx: Context, homeTheatre: Boolean, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext
        setArcAuto(app, homeTheatre)
        worker.execute {
            if (!homeTheatre) {
                shell(app, "su 1000 service call VnAudioManager 3 i32 $OUT_SPEAKER")
                done(false)
            } else {
                val on = homeTheatreOn(app)
                // Only force ARC while the home theatre answers; otherwise the check switches it once it does
                if (on) shell(app, "su 1000 service call VnAudioManager 3 i32 $OUT_ARC")
                done(on)
            }
        }
    }

    private fun readOutput(ctx: Context): Int? {
        val out = shell(ctx, "su 1000 service call VnAudioManager 4") ?: return null
        // Result: Parcel(00000000 00000002   '........')  -> second word is the output device
        return Regex("""Parcel\(\s*\w+\s+(\w+)""").find(out)?.groupValues?.get(1)?.toIntOrNull(16)
    }

    /**
     * After a reboot with the home theatre off, the TV falls back to its speakers and stops asking for ARC, so the
     * home theatre stays silent once switched on. Every 20 s while the screen is on: if the output is the speakers
     * and the home theatre ("AudSys" on HDMI-CEC) answered recently, choose ARC again. Never switches while the
     * home theatre is off, so the TV is not left silent.
     */
    fun startArcKeeper(ctx: Context) {
        if (arcKeeperStarted) return
        arcKeeperStarted = true
        val app = ctx.applicationContext
        worker.scheduleWithFixedDelay({ keepArc(app) }, 10, 20, TimeUnit.SECONDS)
        // Start the picture/sound helper a while after start-up, when the TV is no longer busy booting
        worker.schedule({ warmUpTvCtl(app) }, 45, TimeUnit.SECONDS)
        worker.scheduleWithFixedDelay({ closeIdleTvCtl() }, 5, 5, TimeUnit.MINUTES)
        // Every minute: keep the accessibility helper (Menu card in other apps, input tiles) switched on
        worker.scheduleWithFixedDelay({
            try { ensureAccessibilityHelper(app) } catch (_: Throwable) {}
        }, 15, 60, TimeUnit.SECONDS)
        // Keep the boot-to-TV-player flag off even while an input is on screen (only the boot/Home rule reads it),
        // so switching the TV off at the wall still boots straight into this launcher
        worker.scheduleWithFixedDelay({
            try {
                shell(app, "[ \"\$(getprop persist.sys.isTV)\" = true ] && su 1000 setprop persist.sys.isTV false")
            } catch (_: Throwable) {
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    fun arcAutoEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).getBoolean("arc_auto", true)

    fun setArcAuto(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE).edit().putBoolean("arc_auto", on).apply()
    }

    private fun keepArc(ctx: Context) {
        try {
            if (!arcAutoEnabled(ctx)) return
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return
            if (readOutput(ctx) != OUT_SPEAKER) return
            if (!homeTheatreOn(ctx)) return
            shell(ctx, "su 1000 service call VnAudioManager 3 i32 $OUT_ARC")
        } catch (_: Throwable) {
        }
    }

    /** The TV pings CEC devices every few seconds and logs each answer; the home theatre is "AudSys". */
    private fun homeTheatreOn(ctx: Context): Boolean {
        val out = shell(ctx, "logcat -d -v epoch -s HiMW_rxcec_manager:I -t 400 | grep 'AudSys success' | tail -n 1; date +%s")
            ?: return false
        val lines = out.trim().lines()
        if (lines.size < 2) return false
        val lastPing = lines.first().trim().substringBefore(' ').toDoubleOrNull() ?: return false
        val now = lines.last().trim().toDoubleOrNull() ?: return false
        return now - lastPing in 0.0..30.0
    }
}

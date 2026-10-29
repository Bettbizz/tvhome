package app.tvhome.launcher

import android.content.Context
import android.view.KeyEvent

/**
 * Remote buttons that open an app of your choice (Settings > Remote buttons), or do a sound action instead. The
 * stock keymap sends the Netflix and YouTube buttons as key codes 331 and 2012, which the firmware swallows after
 * trying Netflix / YouTube TV; a keymap override in /system/product/usr/keylayout turns them into BUTTON_15 / 16,
 * which reach the key filter like Yellow and Blue. Without that file they are still caught from the log (startWatcher).
 * A button with nothing chosen keeps its normal behaviour (Yellow / Blue in the TV player, for example).
 */
internal object RemoteButtons {
    /** logCode: the stock key code the firmware logs when it swallows the press (0 = reaches the key filter). */
    class Slot(val id: String, val label: String, val keyCode: Int, val logCode: Int, val defaultPkg: String?)

    val slots = listOf(
        Slot("netflix", "Netflix button", KeyEvent.KEYCODE_BUTTON_15, 331, AppCatalog.MBOX),
        Slot("youtube", "YouTube button", KeyEvent.KEYCODE_BUTTON_16, 2012, "io.gh.reisxd.tizentube.cobalt"),
        Slot("yellow", "Yellow button", KeyEvent.KEYCODE_PROG_YELLOW, 0, null),
        Slot("blue", "Blue button", KeyEvent.KEYCODE_PROG_BLUE, 0, null),
    )

    /** Things a button can do other than open an app; stored in place of a package name. */
    val actions = listOf("action:night" to "Night mode on / off", "action:sound" to "Next sound preset")

    fun actionLabel(value: String?): String? = actions.firstOrNull { it.first == value }?.second

    private fun run(app: Context, value: String) {
        when (value) {
            "action:night" -> SoundPresets.toggleNight(app, toast = true)
            "action:sound" -> SoundPresets.cycle(app)
            else -> TvSystem.resumeOrLaunch(app, value)
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)

    /** The app this button opens, or null for none. "" in prefs means the user chose Nothing. */
    fun appFor(ctx: Context, slot: Slot): String? {
        val p = prefs(ctx)
        return if (p.contains("button_${slot.id}")) p.getString("button_${slot.id}", "")?.ifEmpty { null } else slot.defaultPkg
    }

    fun set(ctx: Context, slot: Slot, pkg: String?) = prefs(ctx).edit().putString("button_${slot.id}", pkg ?: "").apply()

    /**
     * The firmware handles the Netflix / YouTube keys itself and never passes them on, but logs every press
     * ("PhoneWindowManagerEx: handleKeyEvent  keyCode=331, down=true"). This follows that log (READ_LOGS, granted
     * with adb pm grant; it is asked for once if missing) and opens the chosen app. Runs while the helper does.
     */
    private var watcher: Process? = null

    fun startWatcher(ctx: Context) {
        val app = ctx.applicationContext
        if (watcher != null) return
        if (app.checkSelfPermission("android.permission.READ_LOGS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // Log access comes with the process's groups, so it works from the next launcher start (or reboot)
            TvSystem.shellAsync(app, "pm grant ${app.packageName} android.permission.READ_LOGS")
            return
        }
        startWatcherNow(app)
    }

    private fun startWatcherNow(app: Context) {
        if (watcher != null) return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val keyLine = Regex("""handleKeyEvent\s+keyCode=(\d+), down=true""")
        Thread {
            try {
                // -T 1: start at the newest line (skipped below), so old presses don't replay
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-v", "brief", "-T", "1", "PhoneWindowManagerEx:D", "*:S"))
                watcher = p
                var first = true
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (first) { first = false; return@forEachLine }
                    val code = keyLine.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEachLine
                    val slot = slots.firstOrNull { it.logCode != 0 && it.logCode == code } ?: return@forEachLine
                    val pkg = appFor(app, slot) ?: return@forEachLine
                    main.post { run(app, pkg) }
                }
            } catch (e: Exception) {
                android.util.Log.w("TvHome", "button watcher: $e")
            }
            watcher = null
        }.start()
    }

    fun stopWatcher() {
        watcher?.destroy()
        watcher = null
    }

    /** From the accessibility key filter: true when the key was one of ours and its app or action was started. */
    fun handle(ctx: Context, event: KeyEvent): Boolean {
        val slot = slots.firstOrNull { it.keyCode == event.keyCode } ?: return false
        val pkg = appFor(ctx, slot) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) run(ctx.applicationContext, pkg)
        return true
    }
}

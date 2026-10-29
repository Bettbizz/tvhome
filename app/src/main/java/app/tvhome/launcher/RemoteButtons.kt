package app.tvhome.launcher

import android.content.Context
import android.view.KeyEvent

/**
 * Remote buttons that open an app of your choice (Settings > Remote buttons). The Netflix and YouTube buttons
 * arrive as key codes 331 and 2012; the firmware first tries to open Netflix / YouTube TV and their app store, which
 * aren't on this TV, so nothing else happens and the launcher opens the chosen app. Yellow and Blue are free.
 * A button with no app chosen keeps its normal behaviour (Yellow / Blue in the TV player, for example).
 */
internal object RemoteButtons {
    class Slot(val id: String, val label: String, val keyCode: Int, val defaultPkg: String?)

    val slots = listOf(
        Slot("netflix", "Netflix button", 331, AppCatalog.MBOX),
        Slot("youtube", "YouTube button", 2012, "io.gh.reisxd.tizentube.cobalt"),
        Slot("yellow", "Yellow button", KeyEvent.KEYCODE_PROG_YELLOW, null),
        Slot("blue", "Blue button", KeyEvent.KEYCODE_PROG_BLUE, null),
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)

    /** The app this button opens, or null for none. "" in prefs means the user chose Nothing. */
    fun appFor(ctx: Context, slot: Slot): String? {
        val p = prefs(ctx)
        return if (p.contains("button_${slot.id}")) p.getString("button_${slot.id}", "")?.ifEmpty { null } else slot.defaultPkg
    }

    fun set(ctx: Context, slot: Slot, pkg: String?) = prefs(ctx).edit().putString("button_${slot.id}", pkg ?: "").apply()

    /** From the accessibility key filter: true when the key was one of ours and opened (or will open) its app. */
    fun handle(ctx: Context, event: KeyEvent): Boolean {
        val slot = slots.firstOrNull { it.keyCode == event.keyCode } ?: return false
        val pkg = appFor(ctx, slot) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) TvSystem.resumeOrLaunch(ctx.applicationContext, pkg)
        return true
    }
}

package app.tvhome.launcher

import android.content.Context

/**
 * Per-app picture & sound profiles. When an app you've set a profile for comes to the front, the launcher applies
 * its picture mode, sound mode and sound output automatically (through TvCtl / ARC), so you don't adjust them each
 * time. A profile is saved from whatever the TV is set to right now (Menu > "Save picture & sound for this app").
 */
internal object Profiles {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("profiles", Context.MODE_PRIVATE)

    /** preset: SoundPresets index; older profiles have only the TV's own sound mode (sound). */
    class Profile(val picture: Int, val sound: Int, val homeTheatre: Boolean?, val preset: Int?)

    fun get(ctx: Context, pkg: String): Profile? {
        val raw = prefs(ctx).getString(pkg, null) ?: return null
        return try {
            val m = raw.split(";").associate { it.substringBefore("=") to it.substringAfter("=") }
            Profile(
                m["picture"]?.toIntOrNull() ?: return null,
                m["sound"]?.toIntOrNull() ?: return null,
                when (m["output"]) { "arc" -> true; "tv" -> false; else -> null },
                m["preset"]?.toIntOrNull()
            )
        } catch (_: Exception) {
            null
        }
    }

    fun has(ctx: Context, pkg: String): Boolean = prefs(ctx).contains(pkg)

    /** Save the TV's current picture/sound/output as this app's profile (reads the live state through TvCtl). */
    fun saveCurrent(ctx: Context, pkg: String, done: (Boolean) -> Unit) {
        TvSystem.tvCtl(ctx, "get") { answer ->
            val st = TvSystem.parseTvState(answer)
            val picture = st["picture"]?.toIntOrNull()
            val sound = st["sound"]?.toIntOrNull()
            if (picture == null || sound == null) {
                done(false); return@tvCtl
            }
            TvSystem.soundOnHomeTheatre(ctx) { ht ->
                val out = when (ht) { true -> "arc"; false -> "tv"; else -> "keep" }
                val preset = SoundPresets.current(ctx)
                prefs(ctx).edit().putString(pkg, "picture=$picture;sound=$sound;output=$out;preset=$preset").apply()
                done(true)
            }
        }
    }

    fun clear(ctx: Context, pkg: String) = prefs(ctx).edit().remove(pkg).apply()

    fun all(ctx: Context): Map<String, *> = prefs(ctx).all

    /** Apply this app's profile if it has one (called when the app comes to the front). */
    fun apply(ctx: Context, pkg: String) {
        val p = get(ctx, pkg) ?: return
        TvSystem.tvCtl(ctx, "picture", p.picture.toString())
        if (p.preset != null) {
            if (p.preset != SoundPresets.current(ctx)) SoundPresets.select(ctx, p.preset, toast = false)
        } else {
            TvSystem.tvCtl(ctx, "sound", p.sound.toString())
        }
        if (p.homeTheatre != null) {
            TvSystem.soundOnHomeTheatre(ctx) { now ->
                if (now != p.homeTheatre) TvSystem.setSoundOnHomeTheatre(ctx, p.homeTheatre) {}
            }
        }
    }
}

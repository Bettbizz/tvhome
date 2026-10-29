package app.tvhome.launcher

import android.content.Context
import android.media.audiofx.Equalizer
import android.util.Log
import android.widget.Toast

/**
 * Sound presets on the platform Equalizer attached to the global output mix (session 0). On this TV every app's
 * audio goes through one mixer that feeds both the speakers and HDMI ARC, so unlike the TV's own sound modes
 * (speakers only) these also shape the home theatre. The red remote button cycles them and the Menu's Sound card
 * picks them or edits the Custom curve. The effect lives in the launcher's process, which the accessibility helper
 * keeps running; the saved preset is re-applied when it starts.
 */
internal object SoundPresets {
    private class Preset(val name: String, val levels: IntArray)

    // Millibels at 60 Hz, 230 Hz, 910 Hz, 3.6 kHz and 14 kHz (the TV's 5 Equalizer bands)
    private val bandHz = intArrayOf(60, 230, 910, 3600, 14000)
    val bandLabels = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")
    private val presets = listOf(
        Preset("Standard", intArrayOf(0, 0, 0, 0, 0)),
        Preset("Music", intArrayOf(400, 200, 0, 200, 400)),
        Preset("Movie", intArrayOf(500, 200, -100, 200, 300)),
        Preset("Sports", intArrayOf(100, -200, 300, 400, 100)),
        Preset("News", intArrayOf(-300, 0, 400, 300, -100)),
    )
    const val CUSTOM = 5
    val names = presets.map { it.name } + "Custom"
    private const val PREF = "sound_preset"
    private const val PREF_CUSTOM = "sound_custom"
    private var eq: Equalizer? = null

    fun current(ctx: Context): Int = prefs(ctx).getInt(PREF, 0).coerceIn(0, CUSTOM)

    fun restore(ctx: Context) {
        val i = current(ctx)
        if (i != 0) apply(levels(ctx, i))
    }

    /** Red button: next preset (Custom only once it has been set up in the Menu). */
    fun cycle(ctx: Context) {
        val count = if (customLevels(ctx).any { it != 0 }) names.size else presets.size
        select(ctx, (current(ctx) + 1) % count, toast = true)
    }

    fun select(ctx: Context, i: Int, toast: Boolean) {
        val ok = apply(levels(ctx, i))
        prefs(ctx).edit().putInt(PREF, i).apply()
        // The TV's own sound mode would shape the speakers a second time on top of this, so keep it on Standard
        if (ok) TvSystem.tvCtl(ctx, "sound", "0")
        if (toast) Toast.makeText(ctx, if (ok) "Sound: ${names[i]}" else "Sound presets aren't available", Toast.LENGTH_SHORT).show()
    }

    fun customLevels(ctx: Context): IntArray {
        val saved = prefs(ctx).getString(PREF_CUSTOM, null)?.split(",")?.mapNotNull { it.toIntOrNull() }
        return if (saved != null && saved.size == bandHz.size) saved.toIntArray() else IntArray(bandHz.size)
    }

    /** Change one band of the Custom curve (millibels) and switch to Custom. */
    fun setCustomBand(ctx: Context, band: Int, mB: Int) {
        val l = customLevels(ctx)
        l[band] = mB
        prefs(ctx).edit().putString(PREF_CUSTOM, l.joinToString(",")).apply()
        if (current(ctx) != CUSTOM) select(ctx, CUSTOM, toast = false) else apply(l)
    }

    fun resetCustom(ctx: Context) {
        prefs(ctx).edit().remove(PREF_CUSTOM).apply()
        if (current(ctx) == CUSTOM) apply(IntArray(bandHz.size))
    }

    private fun levels(ctx: Context, i: Int) = if (i == CUSTOM) customLevels(ctx) else presets[i].levels

    private fun apply(levels: IntArray): Boolean = try {
        if (levels.all { it == 0 }) {
            eq?.release()
            eq = null
        } else {
            val e = eq ?: Equalizer(Int.MAX_VALUE, 0).also { eq = it }
            val range = e.bandLevelRange
            for (b in bandHz.indices) {
                val band = e.getBand(bandHz[b] * 1000)
                if (band >= 0) e.setBandLevel(band, levels[b].coerceIn(range[0].toInt(), range[1].toInt()).toShort())
            }
            e.enabled = true
        }
        true
    } catch (e: Exception) {
        Log.w("TvHome", "sound preset: $e")
        eq = null
        false
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
}

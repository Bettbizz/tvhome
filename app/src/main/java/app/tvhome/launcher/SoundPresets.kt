package app.tvhome.launcher

import android.content.Context
import android.media.audiofx.Equalizer
import android.util.Log
import android.widget.Toast

/**
 * Sound presets on the platform Equalizer attached to the global output mix (session 0). On this TV every app's
 * audio goes through one mixer that feeds both the speakers and HDMI ARC, so unlike the TV's own sound modes
 * (speakers only) these also shape the home theatre. The red remote button cycles them. The effect lives in the
 * launcher's process, which the accessibility helper keeps running; the saved preset is re-applied when it starts.
 */
internal object SoundPresets {
    private class Preset(val name: String, val levels: IntArray)

    // Millibels at 60 Hz, 230 Hz, 910 Hz, 3.6 kHz and 14 kHz (the TV's 5 Equalizer bands)
    private val bandHz = intArrayOf(60, 230, 910, 3600, 14000)
    private val presets = listOf(
        Preset("Standard", intArrayOf(0, 0, 0, 0, 0)),
        Preset("Music", intArrayOf(400, 200, 0, 200, 400)),
        Preset("Movie", intArrayOf(500, 200, -100, 200, 300)),
        Preset("Sports", intArrayOf(100, -200, 300, 400, 100)),
        Preset("News", intArrayOf(-300, 0, 400, 300, -100)),
    )
    private const val PREF = "sound_preset"
    private var eq: Equalizer? = null

    fun restore(ctx: Context) {
        val i = prefs(ctx).getInt(PREF, 0)
        if (i != 0) apply(i)
    }

    fun cycle(ctx: Context) {
        val i = (prefs(ctx).getInt(PREF, 0) + 1) % presets.size
        val ok = apply(i)
        prefs(ctx).edit().putInt(PREF, i).apply()
        Toast.makeText(ctx, if (ok) "Sound: ${presets[i].name}" else "Sound presets aren't available", Toast.LENGTH_SHORT).show()
    }

    private fun apply(i: Int): Boolean = try {
        val p = presets[i]
        if (p.levels.all { it == 0 }) {
            eq?.release()
            eq = null
        } else {
            val e = eq ?: Equalizer(Int.MAX_VALUE, 0).also { eq = it }
            val range = e.bandLevelRange
            for (b in bandHz.indices) {
                val band = e.getBand(bandHz[b] * 1000)
                if (band >= 0) e.setBandLevel(band, p.levels[b].coerceIn(range[0].toInt(), range[1].toInt()).toShort())
            }
            e.enabled = true
        }
        true
    } catch (e: Exception) {
        Log.w("TvHome", "sound preset $i: $e")
        eq = null
        false
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)
}

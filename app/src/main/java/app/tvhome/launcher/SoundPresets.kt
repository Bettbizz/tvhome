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
        applyDynamics(ctx)
        applyBass(ctx)
    }

    // ---------- Night mode, volume levelling and bass boost (same global output mix, so also on ARC) ----------
    // Night mode squeezes loud bangs down and lifts quiet dialogue; levelling is a gentler version that evens out
    // adverts and channels. Both are a two-band compressor in DynamicsProcessing (bass and the rest separately).
    private const val PREF_NIGHT = "sound_night"
    private const val PREF_LEVEL = "sound_level"
    private const val PREF_BASS = "sound_bass"
    val bassNames = listOf("Off", "Low", "Medium", "High")
    private val bassStrength = intArrayOf(0, 350, 650, 1000)
    private var dyn: android.media.audiofx.DynamicsProcessing? = null
    private var bass: android.media.audiofx.BassBoost? = null

    fun nightMode(ctx: Context) = prefs(ctx).getBoolean(PREF_NIGHT, false)
    fun levelling(ctx: Context) = prefs(ctx).getBoolean(PREF_LEVEL, false)
    fun bassLevel(ctx: Context) = prefs(ctx).getInt(PREF_BASS, 0).coerceIn(0, bassNames.size - 1)

    fun toggleNight(ctx: Context, toast: Boolean) {
        prefs(ctx).edit().putBoolean(PREF_NIGHT, !nightMode(ctx)).apply()
        val ok = applyDynamics(ctx)
        if (toast) Toast.makeText(ctx, if (!ok) "Night mode isn't available" else if (nightMode(ctx)) "Night mode on" else "Night mode off", Toast.LENGTH_SHORT).show()
    }

    fun toggleLevelling(ctx: Context) {
        prefs(ctx).edit().putBoolean(PREF_LEVEL, !levelling(ctx)).apply()
        applyDynamics(ctx)
    }

    fun setBass(ctx: Context, level: Int) {
        prefs(ctx).edit().putInt(PREF_BASS, level.coerceIn(0, bassNames.size - 1)).apply()
        applyBass(ctx)
    }

    fun cycleBass(ctx: Context) {
        prefs(ctx).edit().putInt(PREF_BASS, (bassLevel(ctx) + 1) % bassNames.size).apply()
        applyBass(ctx)
    }

    // One DynamicsProcessing serves Night mode / levelling (its compressor bands) and the DJ's fades (input gain and a bass
    // band in its pre-EQ): Android hands every DynamicsProcessing on the same session the one shared effect, so
    // two separate ones would fight over it.
    private var djActive = false
    private var nightOn = false
    private var levelOn = false

    private fun dynamics(): android.media.audiofx.DynamicsProcessing {
        dyn?.let { return it }
        val cfg = android.media.audiofx.DynamicsProcessing.Config.Builder(
            android.media.audiofx.DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
            true, 2, true, 2, false, 0, true
        ).build()
        val d = android.media.audiofx.DynamicsProcessing(Int.MAX_VALUE, 0, cfg)
        d.setPreEqAllChannelsTo(android.media.audiofx.DynamicsProcessing.Eq(true, true, 2).apply {
            setBand(0, android.media.audiofx.DynamicsProcessing.EqBand(true, 150f, 0f))
            setBand(1, android.media.audiofx.DynamicsProcessing.EqBand(true, 20000f, 0f))
        })
        d.enabled = true
        dyn = d
        return d
    }

    private fun applyDynamics(ctx: Context): Boolean = try {
        nightOn = nightMode(ctx)
        levelOn = levelling(ctx)
        if (!nightOn && !levelOn && !djActive) {
            dyn?.release()
            dyn = null
        } else {
            // Two bands split at 150 Hz, so a kick drum or bass line never turns the rest of the song down (a single
            // full-band compressor made the music "pump" on every bass note). Slow releases so it doesn't breathe.
            // MbcBand: on, cutoff Hz, attack ms, release ms, ratio, threshold dB, knee dB, gate dB, expander, pre, post
            fun band(cut: Float, att: Float, rel: Float, ratio: Float, thr: Float, post: Float) =
                android.media.audiofx.DynamicsProcessing.MbcBand(true, cut, att, rel, ratio, thr, 8f, -90f, 1f, 0f, post)
            val (low, high) = when {
                nightOn -> band(150f, 40f, 900f, 2f, -24f, 2f) to band(20000f, 15f, 900f, 3f, -30f, 7f)
                levelOn -> band(150f, 60f, 1800f, 1.5f, -20f, 1f) to band(20000f, 40f, 1800f, 2f, -24f, 4f)
                else -> band(150f, 1f, 50f, 1f, 0f, 0f) to band(20000f, 1f, 50f, 1f, 0f, 0f)
            }
            val d = dynamics()
            d.setMbcAllChannelsTo(android.media.audiofx.DynamicsProcessing.Mbc(true, true, 2).apply { setBand(0, low); setBand(1, high) })
            // safety limiter: only catches peaks above -1 dB, no make-up gain
            d.setLimiterAllChannelsTo(android.media.audiofx.DynamicsProcessing.Limiter(true, nightOn || levelOn, 0, 1f, 80f, 10f, -1f, 0f))
        }
        true
    } catch (e: Exception) {
        Log.w("TvHome", "night mode: $e")
        dyn = null
        false
    }

    /** DJ transitions: take over the shared stage for a mix (begin), ramp it (gain / bass, dB), then hand it back. */
    fun djBegin(ctx: Context): Boolean {
        djActive = true
        return applyDynamics(ctx) && dyn != null
    }

    fun djLevels(gainDb: Float, bassDb: Float) {
        try {
            val d = dyn ?: return
            d.setInputGainAllChannelsTo(gainDb)
            d.setPreEqBandAllChannelsTo(0, android.media.audiofx.DynamicsProcessing.EqBand(true, 150f, bassDb))
        } catch (e: Exception) {
            Log.w("TvHome", "dj levels: $e")
        }
    }

    fun djEnd(ctx: Context) {
        djLevels(0f, 0f)
        djActive = false
        applyDynamics(ctx)
    }

    private fun applyBass(ctx: Context) {
        try {
            val s = bassStrength[bassLevel(ctx)]
            if (s == 0) {
                bass?.release()
                bass = null
            } else {
                val b = bass ?: android.media.audiofx.BassBoost(Int.MAX_VALUE, 0).also { bass = it }
                b.setStrength(s.toShort())
                b.enabled = true
            }
        } catch (e: Exception) {
            Log.w("TvHome", "bass boost: $e")
            bass = null
        }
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

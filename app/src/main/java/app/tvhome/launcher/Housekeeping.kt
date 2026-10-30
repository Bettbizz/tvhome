package app.tvhome.launcher

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import java.io.File

/**
 * Keeps the TV's storage (4.6 GB for everything) from filling up. Once a day (when the home screen shows) and when a
 * DJ set stops:
 * - under 1 GB free: every app's cache is cleared with Android's own command (pm trim-caches; nothing is signed
 *   out, the apps rebuild what they need) - Spotify's two decks are the big ones
 * - the DJ's voice drops: 20 MB at most, the ones not played for longest go first (re-recorded if ever needed)
 * - the DJ's song data (tempo, genre, style, lyrics...): a store past 2 MB is emptied and refills as songs play
 */
internal object Housekeeping {
    private const val TAG = "TvHome"
    private const val MIN_FREE = 1_000_000_000L
    private const val VOICE_MAX = 20L * 1024 * 1024
    private const val STORE_MAX = 2L * 1024 * 1024
    private val STORES = listOf("dj_music", "dj_style", "dj_lyrics", "dj_energy", "dj_key", "dj_riddim_cache", "dj_source",
        "dj_style_artists")

    fun freeBytes(): Long = try { StatFs(Environment.getDataDirectory().path).availableBytes } catch (_: Exception) { -1 }

    fun freeLabel(): String = freeBytes().let { if (it < 0) "?" else "%.1f GB free".format(it / 1e9) }

    /** At most once a day. */
    fun daily(ctx: Context) {
        val p = ctx.getSharedPreferences("housekeeping", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - p.getLong("at", 0) < 24 * 3600_000L) return
        p.edit().putLong("at", System.currentTimeMillis()).apply()
        run(ctx)
    }

    fun run(ctx: Context) {
        val app = ctx.applicationContext
        Thread {
            try {
                val before = freeBytes()
                // voice drops: newest-used first, the rest past 20 MB go
                val clips = File(app.filesDir, "voice").listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
                var total = 0L; var gone = 0
                for (f in clips) { total += f.length(); if (total > VOICE_MAX && f.delete()) gone++ }
                // song data stores past 2 MB
                val prefsDir = File(app.applicationInfo.dataDir, "shared_prefs")
                val emptied = STORES.filter { File(prefsDir, "$it.xml").length() > STORE_MAX }
                emptied.forEach { name ->
                    // settings kept (keys starting "_", e.g. your genres in dj_music); only the per-song data goes
                    val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                    val keep = sp.all.filterKeys { it.startsWith("_") }
                    sp.edit().clear().apply { keep.forEach { (k, v) -> if (v is String) putString(k, v) } }.apply()
                }
                // short of space: every app's cache
                val trimmed = before in 0 until MIN_FREE
                if (trimmed) TvSystem.rootShell(app, "pm trim-caches 999G")
                Log.i(TAG, "housekeeping: ${"%.2f".format(before / 1e9)} GB free -> ${"%.2f".format(freeBytes() / 1e9)} GB; " +
                    "voice clips removed $gone; stores emptied $emptied; caches cleared $trimmed")
            } catch (e: Exception) {
                Log.w(TAG, "housekeeping: $e")
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }
}

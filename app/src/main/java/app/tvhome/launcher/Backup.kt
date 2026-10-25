package app.tvhome.launcher

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Backs up the launcher's settings (favourites, playlists, pinned channels/matches, per-app profiles, resume, ARC
 * choice…) to a single file in Download, and restores them. Lets a reinstall or wipe keep your setup. The file is
 * written/read through the adb shell (Android blocks direct writes to shared storage).
 */
internal object Backup {
    private val stores = listOf("tvhome", "playlists", "catalog", "profiles")
    const val PATH = "/sdcard/Download/bizzfy-settings.json"

    /** Build the backup JSON for all stores. */
    fun toJson(ctx: Context): String {
        val root = JSONObject()
        for (name in stores) {
            val p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val o = JSONObject()
            for ((k, v) in p.all) {
                when (v) {
                    is Set<*> -> o.put(k, JSONObject().put("_set", JSONArray(v.toList())))
                    is Boolean -> o.put(k, JSONObject().put("_bool", v))
                    is Int -> o.put(k, JSONObject().put("_int", v))
                    is Long -> o.put(k, JSONObject().put("_long", v))
                    is Float -> o.put(k, JSONObject().put("_float", v.toDouble()))
                    else -> o.put(k, v.toString())
                }
            }
            root.put(name, o)
        }
        root.put("_savedAt", System.currentTimeMillis())
        return root.toString()
    }

    /** Write the backup to Download via the shell (base64 avoids any quoting trouble). */
    fun backup(ctx: Context, done: (Boolean) -> Unit) {
        val b64 = Base64.encodeToString(toJson(ctx).toByteArray(), Base64.NO_WRAP)
        TvSystem.shellAsync(ctx, "mkdir -p /sdcard/Download; echo $b64 | base64 -d > $PATH") { out ->
            done(out != null)
        }
    }

    /** Read the backup from Download via the shell and apply it. */
    fun restore(ctx: Context, done: (Boolean) -> Unit) {
        TvSystem.shellAsync(ctx, "base64 $PATH 2>/dev/null") { out ->
            val json = try {
                if (out.isNullOrBlank()) null else String(Base64.decode(out, Base64.DEFAULT))
            } catch (_: Exception) {
                null
            }
            done(if (json != null) applyJson(ctx, json) else false)
        }
    }

    private fun applyJson(ctx: Context, text: String): Boolean = try {
        val root = JSONObject(text)
        for (name in stores) {
            val o = root.optJSONObject(name) ?: continue
            val e = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
            for (k in o.keys()) {
                when (val v = o.get(k)) {
                    is JSONObject -> when {
                        v.has("_set") -> e.putStringSet(k, (0 until v.getJSONArray("_set").length())
                            .map { v.getJSONArray("_set").getString(it) }.toSet())
                        v.has("_bool") -> e.putBoolean(k, v.getBoolean("_bool"))
                        v.has("_int") -> e.putInt(k, v.getInt("_int"))
                        v.has("_long") -> e.putLong(k, v.getLong("_long"))
                        v.has("_float") -> e.putFloat(k, v.getDouble("_float").toFloat())
                    }
                    else -> e.putString(k, v.toString())
                }
            }
            e.apply()
        }
        true
    } catch (_: Exception) {
        false
    }
}

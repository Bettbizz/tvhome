package app.tvhome.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Songs you started AI DJ sets from, most recent first (last 20), shared by the TV's search screen and the phone remote. */
internal object DjRecent {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_recent", Context.MODE_PRIVATE)

    fun load(ctx: Context): List<DjSet.Track> = try {
        val arr = JSONArray(prefs(ctx).getString("songs", "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { DjSet.Track(it.getString("u"), it.getString("t"), it.optString("a")) }
    } catch (_: Exception) {
        emptyList()
    }

    fun add(ctx: Context, t: DjSet.Track) {
        val list = (listOf(t) + load(ctx).filter { it.uri != t.uri }).take(20)
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("u", it.uri).put("t", it.title).put("a", it.artist)) }
        prefs(ctx).edit().putString("songs", arr.toString()).apply()
    }
}

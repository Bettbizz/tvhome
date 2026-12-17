package app.tvhome.launcher

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * MovieBox's "continue watching", read straight from its own database (tv_history) so we get the poster image and
 * the subject id — not just the title on screen. The DB is private to MovieBox, so it's copied out with root into
 * this app's folder and opened read-only. Opening a title uses MovieBox's deep link (reliable, exact movie).
 */
internal object MovieBoxHistory {
    private const val KEY = "mbox_history"
    private const val SRC = "/data/data/com.community.mbox.tv/databases/tv-db"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("catalog", Context.MODE_PRIVATE)

    class Item(
        val title: String,
        val subjectId: String,
        val coverUrl: String?,
        val percent: Int,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val ts: Long = 0L
    )

    /** The MovieBox deep link that opens a title straight on its detail/player page. */
    fun deepLink(subjectId: String) = "oneroom://com.community.mbox.tv/tv/detail_player?subjectId=$subjectId"

    fun list(ctx: Context): List<Item> =
        try {
            val arr = JSONArray(prefs(ctx).getString(KEY, "[]"))
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .map {
                    Item(
                        it.getString("t"), it.getString("id"), it.optString("cover").ifEmpty { null }, it.optInt("p"),
                        it.optLong("pos", 0L), it.optLong("dur", 0L), it.optLong("ts", 0L)
                    )
                }
        } catch (_: Exception) {
            emptyList()
        }

    /** Copy MovieBox's history DB out with root, read the latest items, and save them. done runs on a worker thread. */
    fun refresh(ctx: Context, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        val dest = File(app.getExternalFilesDir(null), "mbx-tvdb")
        TvSystem.shellAsync(app, "su 0 sh -c \"cp $SRC '${dest.absolutePath}' 2>/dev/null; chmod 644 '${dest.absolutePath}'\"") {
            try {
                if (dest.exists()) read(app, dest)
            } catch (_: Exception) {
            }
            done()
        }
    }

    private fun read(ctx: Context, dbFile: File) {
        val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        val items = ArrayList<Item>()
        db.use {
            val c = it.rawQuery(
                "SELECT subjectId,title,coverUrl,progress,totalDuration,timeStamp FROM tv_history ORDER BY timeStamp DESC LIMIT 12",
                null
            )
            c.use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getString(0) ?: continue
                    val title = cur.getString(1) ?: continue
                    val cover = cur.getString(2)
                    val progress = cur.getLong(3)
                    val total = cur.getLong(4)
                    val ts = cur.getLong(5)
                    val pct = if (total > 0) ((progress * 100) / total).toInt().coerceIn(0, 100) else 0
                    items.add(Item(title, id, cover, pct, progress, total, ts))
                }
            }
        }
        val json = JSONArray().also { arr ->
            items.forEach {
                arr.put(
                    JSONObject().put("t", it.title).put("id", it.subjectId).put("cover", it.coverUrl ?: "")
                        .put("p", it.percent).put("pos", it.positionMs).put("dur", it.durationMs).put("ts", it.ts)
                )
            }
        }.toString()
        prefs(ctx).edit().putString(KEY, json).apply()
    }
}

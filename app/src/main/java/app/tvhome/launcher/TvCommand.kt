package app.tvhome.launcher

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Voice and typed commands from the phone ("play some Nameless", "put on Lingala", "open YouTube", "turn it up",
 * "watch Black Panther"): the Space's AI picks the action (brain/command.py), the TV does it here. Speaking works
 * through the phone keyboard's mic (the remote page is plain http, where browsers don't allow the page's own mic).
 */
internal object TvCommand {
    private const val TAG = "TvRemote"
    private val main = Handler(Looper.getMainLooper())

    private fun apps(app: Context): List<Pair<String, String>> {
        val pm = app.packageManager
        val seen = HashSet<String>()
        return (pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0) +
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0))
            .map { it.activityInfo.packageName }.filter { it != app.packageName && seen.add(it) }
            .map { p -> p to (try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { p }) }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** Understand and do one command; the reply to show on the phone. Worker thread. */
    fun run(app: Context, text: String): JSONObject {
        val list = apps(app)
        val ctxJ = JSONObject().put("text", text).put("dj", DjSet.running)
            .put("genres", JSONArray(DjMusic.genres.map { it.second })).put("apps", JSONArray(list.map { it.second }))
        val o = DjBrain.command(app, ctxJ) ?: return JSONObject().put("reply", "The AI service didn't answer. Try again in a moment.").put("ok", false)
        val action = o.optString("action"); val a = o.optJSONObject("args") ?: JSONObject()
        var reply = o.optString("reply")
        Log.i(TAG, "command \"$text\": $action $a")
        var ok = true
        when (action) {
            "play_song" -> {
                val hit = SpotifyApi.searchTracks(app, a.optString("query"), 1).firstOrNull()
                if (hit == null) { ok = false; reply = "Couldn't find that on Spotify." }
                else {
                    val t = DjSet.Track(hit.uri, hit.title, hit.artist)
                    if (DjSet.running) { Party.request(t, "you", "remote"); reply = "${t.title} by ${t.artist} plays next." }
                    else { DjRecent.add(app, t); main.post { DjSet.startFrom(app, t) }; reply = "Starting the DJ with ${t.title}." }
                }
            }
            "play_genre" -> {
                val g = a.optString("genre")
                val id = DjMusic.genres.firstOrNull { norm(it.second) == norm(g) }?.first
                    ?: DjMusic.genres.firstOrNull { norm(it.second).contains(norm(g)) || norm(g).contains(norm(it.second)) }?.first
                if (id == null) { ok = false; reply = "I don't have $g as a genre." } else main.post { DjSet.switchGenre(app, id) }
            }
            "dj_stop" -> main.post { DjSet.stop() }
            "dj_skip" -> DjSet.skipNext()
            "dj_mix_now" -> DjSet.mixNow()
            "volume" -> {
                val n = a.optInt("steps", 2).coerceIn(1, 10)
                TvSystem.pressKeys(app, List(n) { if (a.optString("dir") == "down") "KEYCODE_VOLUME_DOWN" else "KEYCODE_VOLUME_UP" })
            }
            "mute" -> TvSystem.pressKeys(app, listOf("KEYCODE_VOLUME_MUTE"))
            "open_app" -> {
                val want = norm(a.optString("app"))
                val p = list.firstOrNull { norm(it.second) == want } ?: list.firstOrNull { norm(it.second).contains(want) && want.isNotEmpty() }
                if (p == null) { ok = false; reply = "That app isn't on the TV." } else TvSystem.resumeOrLaunch(app, p.first)
            }
            "movie" -> {
                if (BizflixContent.installed(app)) {
                    val q = a.optString("title")
                    BizflixContent.openSearch(app, q.ifBlank { null })
                    reply = "Searching Bizflix for $q."
                } else {
                    ok = false; reply = "Bizflix isn't installed."
                }
            }
            "karaoke" -> Karaoke.set(app, a.optBoolean("on", true))
            "record" -> if (a.optBoolean("on", true)) MixRecorder.start(app) else MixRecorder.stop(app)
            "input" -> {
                val id = mapOf("hdmi1" to 9, "hdmi2" to 10, "av" to 3, "tv" to 18)[a.optString("source").lowercase()]
                if (id == null) { ok = false; reply = "I don't know that input." } else TvSystem.switchInput(app, id) {}
            }
            "tv_off" -> TvSystem.goToSleep(app)
            else -> {}
        }
        return JSONObject().put("reply", reply.ifBlank { "Done." }).put("ok", ok).put("action", action)
    }
}

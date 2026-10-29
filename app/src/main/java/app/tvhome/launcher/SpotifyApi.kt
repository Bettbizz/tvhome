package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Spotify Web API (Spotify Connect) for the AI DJ's two decks: "main" is the normal Spotify app with your account,
 * "hidden" is the second copy of Spotify in the hidden user (DjDeck) with the second account. Each deck is
 * approved once from the PC with tvhome-tools\spotify-auth.ps1, which hands the launcher the app's Client ID and a
 * refresh token (MusicCmdReceiver --es djAuth deck:clientId:token). Spotify only lets apps start songs on Premium
 * accounts. PKCE refresh tokens change on every refresh, so the new one is saved each time.
 */
internal object SpotifyApi {
    private const val TAG = "TvDj"
    private val tokens = HashMap<String, Pair<String, Long>>()     // deck -> access token, expiry (ms)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_auth", Context.MODE_PRIVATE)

    fun save(ctx: Context, packed: String) {
        val parts = packed.split(":")
        if (parts.size != 3 || parts[0] !in listOf("main", "hidden")) { Log.w(TAG, "djAuth: expected deck:clientId:token"); return }
        prefs(ctx).edit().putString("${parts[0]}_client", parts[1]).putString("${parts[0]}_refresh", parts[2]).apply()
        tokens.remove(parts[0])
        Log.i(TAG, "djAuth saved for ${parts[0]}")
    }

    fun approved(ctx: Context, deck: String) = prefs(ctx).getString("${deck}_refresh", null) != null

    /** Access token for a deck, refreshed when needed; null if the deck isn't approved or Spotify refused. */
    @Synchronized
    fun token(ctx: Context, deck: String): String? {
        tokens[deck]?.let { (t, exp) -> if (System.currentTimeMillis() < exp - 60_000) return t }
        val p = prefs(ctx)
        val client = p.getString("${deck}_client", null) ?: return null
        val refresh = p.getString("${deck}_refresh", null) ?: return null
        return try {
            val c = URL("https://accounts.spotify.com/api/token").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 10000
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use {
                it.write("grant_type=refresh_token&refresh_token=${enc(refresh)}&client_id=${enc(client)}".toByteArray())
            }
            if (c.responseCode != 200) {
                Log.w(TAG, "token $deck: HTTP ${c.responseCode} ${c.errorStream?.bufferedReader()?.readText()?.take(200)}")
                return null
            }
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val access = o.getString("access_token")
            o.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { p.edit().putString("${deck}_refresh", it).apply() }
            tokens[deck] = access to System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000
            access
        } catch (e: Exception) {
            Log.w(TAG, "token $deck: $e"); null
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** One Web API call; returns (HTTP code, body). */
    private fun call(ctx: Context, deck: String, method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val t = token(ctx, deck) ?: return -1 to "not approved"
        return try {
            val c = URL("https://api.spotify.com/v1$path").openConnection() as HttpURLConnection
            c.requestMethod = method; c.connectTimeout = 10000; c.readTimeout = 10000
            c.setRequestProperty("Authorization", "Bearer $t")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            } else if (method == "PUT" || method == "POST") {
                c.doOutput = true; c.setFixedLengthStreamingMode(0)
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            code to text
        } catch (e: Exception) {
            -1 to e.toString()
        }
    }

    class Device(val id: String, val name: String, val type: String, val active: Boolean)

    fun devices(ctx: Context, deck: String): List<Device> {
        val (code, text) = call(ctx, deck, "GET", "/me/player/devices")
        if (code != 200) { Log.w(TAG, "devices $deck: $code $text"); return emptyList() }
        val arr: JSONArray = JSONObject(text).getJSONArray("devices")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { Device(it.optString("id"), it.optString("name"), it.optString("type"), it.optBoolean("is_active")) }
    }

    /** This TV as the deck's Connect device: a TV-type device (each account only sees its own copy of Spotify). */
    fun tvDevice(ctx: Context, deck: String): Device? =
        devices(ctx, deck).let { list -> list.firstOrNull { it.type.equals("TV", true) && it.name == "Bizz" } ?: list.firstOrNull { it.type.equals("TV", true) } }

    /** Start a song on the deck's device at a position. true when Spotify accepted it. */
    fun play(ctx: Context, deck: String, deviceId: String, uri: String, positionMs: Long): Boolean {
        val (code, text) = call(ctx, deck, "PUT", "/me/player/play?device_id=${enc(deviceId)}",
            JSONObject().put("uris", JSONArray().put(uri)).put("position_ms", positionMs))
        if (code !in 200..299) Log.w(TAG, "play $deck: $code ${text.take(300)}")
        return code in 200..299
    }

    fun pause(ctx: Context, deck: String, deviceId: String): Boolean =
        call(ctx, deck, "PUT", "/me/player/pause?device_id=${enc(deviceId)}").first in 200..299

    /** "premium", "free" or null. */
    fun product(ctx: Context, deck: String): String? {
        val (code, text) = call(ctx, deck, "GET", "/me")
        return if (code == 200) JSONObject(text).optString("product") else null
    }

    /** Playback state of the deck's account: (is playing, track uri, progress ms, duration ms) or null. */
    fun state(ctx: Context, deck: String): Triple<Boolean, String?, Pair<Long, Long>>? {
        val (code, text) = call(ctx, deck, "GET", "/me/player")
        if (code != 200 || text.isBlank()) return null
        val o = JSONObject(text)
        val item = o.optJSONObject("item")
        return Triple(o.optBoolean("is_playing"), item?.optString("uri"), o.optLong("progress_ms") to (item?.optLong("duration_ms") ?: 0L))
    }
}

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
        if (parts.size != 3 || parts[0] !in listOf("main", "hidden", "lookup")) { Log.w(TAG, "djAuth: expected deck:clientId:token"); return }
        prefs(ctx).edit().putString("${parts[0]}_client", parts[1]).putString("${parts[0]}_refresh", parts[2]).apply()
        tokens.remove(parts[0])
        blockedUntil.remove(parts[0])                           // a newly approved app isn't under the old one's wait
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

    private val playBlockedUntil = HashMap<String, Long>()

    /** Per account: until when its look-ups wait because Spotify said "too many requests" (uptime ms). */
    private val blockedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun isLookup(method: String, path: String) =
        method == "GET" && (path.startsWith("/search") || path.startsWith("/albums") || path.startsWith("/tracks") || path.startsWith("/artists"))

    /**
     * One Web API call; returns (HTTP code, body). Look-ups (search, albums, tracks) go through the second app
     * ("lookup", MusicCmdReceiver --es djAuth lookup:<its Client ID>:<token>) when it's set up: Spotify's request
     * allowance is per app, so playing the decks keeps the main app's to itself. An app Spotify has told to wait is
     * skipped and the other one used; playing the decks is never held back.
     */
    private fun call(ctx: Context, deck: String, method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val now = android.os.SystemClock.uptimeMillis()
        // a deck's status checks wait with the look-ups (asking while told to wait only prolongs it); its play commands don't
        if (!isLookup(method, path)) {
            if (method == "GET" && now < (blockedUntil[deck] ?: 0L)) return 429 to "waiting (too many requests)"
            // play commands refused too: one try every 2 minutes, not on every tick
            if (now < (playBlockedUntil[deck] ?: 0L)) return 429 to "waiting (too many requests)"
            return send(ctx, deck, method, path, body)
        }
        var last: Pair<Int, String> = 429 to "waiting (too many requests)"
        for (acct in (if (approved(ctx, "lookup")) listOf("lookup", deck) else listOf(deck)).distinct()) {
            if (now < (blockedUntil[acct] ?: 0L)) continue
            last = send(ctx, acct, method, path, body)
            if (last.first != 429) return last
        }
        return last
    }

    private fun send(ctx: Context, deck: String, method: String, path: String, body: JSONObject?): Pair<Int, String> {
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
            if (code == 429) {
                val wait = (c.getHeaderField("Retry-After")?.toLongOrNull() ?: 60L).coerceIn(10, 3600)
                blockedUntil[deck] = android.os.SystemClock.uptimeMillis() + wait * 1000
                if (method != "GET") playBlockedUntil[deck] = android.os.SystemClock.uptimeMillis() + 120_000
                Log.w(TAG, "Spotify ($deck): too many requests, its look-ups wait $wait s")
            }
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

    class Song(val uri: String, val title: String, val artist: String, val album: String, val albumId: String, val popularity: Int)

    private fun song(o: JSONObject, album: JSONObject? = o.optJSONObject("album")): Song {
        val artists = o.optJSONArray("artists")
        val names = (0 until (artists?.length() ?: 0)).joinToString(", ") { artists!!.getJSONObject(it).optString("name") }
        return Song(o.optString("uri"), o.optString("name"), names, album?.optString("name") ?: "", album?.optString("id") ?: "", o.optInt("popularity", -1))
    }

    private fun q(s: String) = enc(s).replace("+", "%20")

    /** false when the last song search failed (network or Spotify refused), as opposed to finding nothing. */
    @Volatile var lastSearchOk = true

    /**
     * Spotify search for songs (any deck's approval works; the main one is used). Spotify allows apps in development
     * mode at most 10 results per request, so larger searches are fetched in pages of 10.
     */
    fun searchTracks(ctx: Context, query: String, limit: Int = 10): List<Song> {
        val out = ArrayList<Song>()
        var offset = 0
        while (out.size < limit) {
            val n = minOf(10, limit - out.size)
            val (code, text) = call(ctx, "main", "GET", "/search?type=track&limit=$n&offset=$offset&q=${q(query)}")
            if (code != 200) { Log.w(TAG, "search: $code ${text.take(200)}"); lastSearchOk = out.isNotEmpty(); return out }
            val arr = JSONObject(text).getJSONObject("tracks").getJSONArray("items")
            (0 until arr.length()).forEach { out.add(song(arr.getJSONObject(it))) }
            if (arr.length() < n) break
            offset += n
        }
        lastSearchOk = true
        return out
    }

    class Album(val id: String, val name: String)

    fun searchAlbums(ctx: Context, query: String, limit: Int = 10): List<Album> {
        val (code, text) = call(ctx, "main", "GET", "/search?type=album&limit=${limit.coerceAtMost(10)}&q=${q(query)}")
        if (code != 200) { Log.w(TAG, "album search: $code ${text.take(200)}"); return emptyList() }
        val arr = JSONObject(text).getJSONObject("albums").getJSONArray("items")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { Album(it.optString("id"), it.optString("name")) }
    }

    /** One song's details (album name tells a riddim compilation). */
    /** A GET on the Web API with the main account (JSON, or null). */
    fun get(ctx: Context, path: String): JSONObject? {
        val (code, text) = call(ctx, "main", "GET", path)
        if (code != 200) { Log.w(TAG, "GET $path: $code ${text.take(120)}"); return null }
        return try { JSONObject(text) } catch (_: Exception) { null }
    }

    fun track(ctx: Context, uri: String): Song? {
        val (code, text) = call(ctx, "main", "GET", "/tracks/${uri.substringAfterLast(":")}")
        return if (code == 200) song(JSONObject(text)) else null
    }

    /** Songs on an album, in album order. */
    fun albumTracks(ctx: Context, album: Album): List<Song> {
        // pages of 10 (the development-mode limit), up to 40 songs
        val albumObj = JSONObject().put("name", album.name).put("id", album.id)
        val list = ArrayList<Song>()
        var offset = 0
        while (offset < 40) {
            val (code, text) = call(ctx, "main", "GET", "/albums/${album.id}/tracks?limit=10&offset=$offset")
            if (code != 200) { Log.w(TAG, "album tracks: $code ${text.take(200)}"); break }
            val arr = JSONObject(text).getJSONArray("items")
            (0 until arr.length()).forEach { list.add(song(arr.getJSONObject(it), albumObj)) }
            if (arr.length() < 10) break
            offset += 10
        }
        // (popularity would need /tracks?ids, which development-mode apps are refused: the album order is kept)
        return list
    }

    /** "premium", "free" or null. */
    fun product(ctx: Context, deck: String): String? {
        val (code, text) = call(ctx, deck, "GET", "/me")
        return if (code == 200) JSONObject(text).optString("product") else null
    }

    /**
     * What a deck's account is playing. Spotify may play a song under another id than the one asked for (relinking,
     * e.g. a regional copy); linkedFrom is then the id that was asked for.
     */
    class PlayState(val playing: Boolean, val uri: String?, val linkedFrom: String?, val title: String, val artist: String,
                    val progressMs: Long, val durationMs: Long)

    fun state(ctx: Context, deck: String): PlayState? {
        val (code, text) = call(ctx, deck, "GET", "/me/player")
        if (code != 200 || text.isBlank()) return null
        val o = JSONObject(text)
        val item = o.optJSONObject("item")
        val s = item?.let { song(it) }
        return PlayState(o.optBoolean("is_playing"), s?.uri, item?.optJSONObject("linked_from")?.optString("uri"),
            s?.title ?: "", s?.artist ?: "", o.optLong("progress_ms"), item?.optLong("duration_ms") ?: 0L)
    }
}

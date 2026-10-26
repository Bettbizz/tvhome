package app.tvhome.launcher

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import java.net.URL

/**
 * Resolves a title (from the TMDB trending row, or a typed search) to a MovieBox subjectId so the launcher can deep
 * link straight onto the movie's detail/player page — the same jump the Resume tile makes.
 *
 * MovieBox's content API (api*.aoneroom.com, path /wefeed-tv-bff/...) signs every request with an "x-tr-signature"
 * header. The scheme (recovered from the app's own gateway SDK, com.transsion.api.gateway):
 *   stringToSign = METHOD\n accept\n content-type\n content-length\n timestamp\n md5(body)hex\n path?sortedQuery
 *   signature    = base64( HmacMD5( base64decode(secret), stringToSign ) )           // default algorithm HmacMD5
 *   header       = "x-tr-signature: <timestamp>|2|<signature>"                        // 2 = key version
 * timestamp = currentTimeMillis + offset; if the server rejects the time (GW.4410) it returns the real time
 * AES/GCM-encrypted with secret[0..16), which we decode to set the offset and retry once.
 *
 * This runs as the launcher talking to the same backend MovieBox already uses on this device, to open content the
 * user watches in MovieBox. All calls are GETs with no body.
 */
internal object MovieBoxApi {
    private const val TAG = "TvMbox"
    // tv.aoneroom.com is the TV BFF host (verified); api6 kept only as a fallback.
    private val HOSTS = listOf("tv.aoneroom.com", "api6.aoneroom.com")
    // The "host" query param MovieBox sends is the full base-URL string (CacheIpPool.g()); the BFF uses it to pick the catalog.
    private const val HOST_PARAM = "https://tv.aoneroom.com"
    // MovieBox keeps its login state (including the JWT) in this MMKV file, key "login_user" -> {"token":"eyJ..."}.
    private const val LOGIN_MMKV = "/data/data/com.community.mbox.tv/files/mmkv/kv_login"
    @Volatile private var timeOffset = 0L
    @Volatile private var cachedSecret: String? = null
    @Volatile private var cachedToken: String? = null
    @Volatile private var cachedClientInfo: String? = null

    /**
     * The signing secret is NOT shipped with the launcher. It is read at runtime from MovieBox's own installed app
     * (manifest meta-data "gateway_secret_online"), so nothing secret lives in this repo and a MovieBox update that
     * rotates the value is picked up automatically. Empty when MovieBox isn't installed → the feature just no-ops.
     */
    private fun secret(ctx: Context): String {
        cachedSecret?.let { return it }
        val s = try {
            val ai = ctx.packageManager.getApplicationInfo(
                AppCatalog.MBOX, android.content.pm.PackageManager.GET_META_DATA
            )
            ai.metaData?.getString("gateway_secret_online") ?: ""
        } catch (_: Exception) { "" }
        cachedSecret = s
        return s
    }

    /**
     * MovieBox's own login JWT, read from its MMKV store with root (the user authorised using their MovieBox session;
     * the launcher only replays the token MovieBox already holds, it never logs in or stores credentials). MMKV appends,
     * so the last "token" written is the live one. Cached; refreshed on a 401.
     */
    private fun token(ctx: Context, force: Boolean = false): String? {
        if (!force) cachedToken?.let { return it }
        val out = TvSystem.rootShell(ctx, "su 0 cat $LOGIN_MMKV") ?: return null
        val t = Regex("\"token\":\"(eyJ[A-Za-z0-9_.\\-]+)\"").findAll(out).lastOrNull()?.groupValues?.get(1)
        if (t != null) cachedToken = t
        return t
    }

    /**
     * The X-Client-Info header MovieBox's header interceptor (mg.b.c()) sends: a compact JSON of app + device + region
     * info. The BFF needs it to pick a catalog (without it, searches return code:0 ok but empty items). Built from the
     * installed MovieBox's package info + this device's build/locale.
     */
    private fun clientInfo(ctx: Context): String {
        cachedClientInfo?.let { return it }
        val pi = runCatching { ctx.packageManager.getPackageInfo(AppCatalog.MBOX, 0) }.getOrNull()
        val vCode = pi?.let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()
        } ?: 0L
        val aid = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull() ?: ""
        val json = JSONObject()
            .put("package_name", AppCatalog.MBOX)
            .put("version_name", pi?.versionName ?: "")
            .put("version_code", vCode)
            .put("os", "android")
            .put("os_version", Build.VERSION.RELEASE)
            .put("device_id", aid)
            .put("brand", Build.BRAND)
            .put("model", Build.MODEL)
            .put("system_language", Locale.getDefault().language)
            .put("net", "WIFI")
            .put("region", Locale.getDefault().country)
            .put("timezone", TimeZone.getDefault().id)
            .put("sp_code", "")
            .toString()
        cachedClientInfo = json
        return json
    }

    data class Hit(val subjectId: String, val title: String, val subjectType: Int, val cover: String?)

    private fun sign(secret: String, method: String, path: String, sortedDecodedQuery: String, bodyMd5Hex: String = ""): String {
        val ts = System.currentTimeMillis() + timeOffset
        val pathq = if (sortedDecodedQuery.isEmpty()) path else "$path?$sortedDecodedQuery"
        val sts = "${method.uppercase()}\n\n\n\n$ts\n$bodyMd5Hex\n$pathq"
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(Base64.decode(secret, Base64.NO_WRAP), "HmacMD5"))
        val sig = Base64.encodeToString(mac.doFinal(sts.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        return "$ts|2|$sig"
    }

    /** One signed GET. Returns body on 200, "GW.4410:<encTime>" on a time rejection, or "401" when the token is stale. */
    private fun get(secret: String, token: String?, clientInfo: String, host: String, path: String, query: Map<String, String>): String? {
        val sorted = query.toSortedMap()
        val signQuery = sorted.entries.joinToString("&") { "${it.key}=${it.value}" }         // decoded, for the signature
        val urlQuery = sorted.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }      // encoded, for the URL
        val sigHeader = sign(secret, "GET", path, signQuery)
        return try {
            val conn = (URL("https://$host$path?$urlQuery").openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("x-tr-signature", sigHeader)
                setRequestProperty("X-Client-Info", clientInfo)
                setRequestProperty("X-Client-Status", "1")
                if (!token.isNullOrEmpty()) setRequestProperty("Authorization", "Bearer $token")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            Log.i(TAG, "GET $host$path code=$code len=${body.length}")
            when {
                code in 200..299 -> body
                code == 401 -> "401"
                else -> {
                    // time rejection → hand the encrypted server time back for a retry
                    val enc = runCatching { JSONObject(body) }.getOrNull()?.optString("errorMsg").takeIf {
                        runCatching { JSONObject(body).optString("errorCode") }.getOrNull() == "GW.4410"
                    }
                    if (!enc.isNullOrEmpty()) "GW.4410:$enc" else { Log.w(TAG, "body=${body.take(300)}"); null }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "GET $host$path failed: $e"); null
        }
    }

    private fun getWithTimeFix(ctx: Context, secret: String, ci: String, host: String, path: String, query: Map<String, String>): String? {
        var r = get(secret, token(ctx), ci, host, path, query) ?: return null
        if (r == "401") {                                   // stale token → re-read MovieBox's current one and retry once
            Log.i(TAG, "401, refreshing token")
            r = get(secret, token(ctx, force = true), ci, host, path, query) ?: return null
        }
        if (r.startsWith("GW.4410:")) {
            val serverTime = GatewayTime.decode(r.removePrefix("GW.4410:"), secret)
            if (serverTime > 0) {
                timeOffset = serverTime - System.currentTimeMillis()
                Log.i(TAG, "clock off by ${timeOffset}ms, retrying")
                val r2 = get(secret, token(ctx), ci, host, path, query)
                return if (r2 != null && !r2.startsWith("GW.4410:") && r2 != "401") r2 else null
            }
            return null
        }
        return if (r == "401") null else r
    }

    /** Try each host until one answers. */
    private fun fetch(ctx: Context, path: String, query: Map<String, String>): String? {
        val secret = secret(ctx)
        if (secret.isEmpty()) { Log.w(TAG, "no MovieBox secret (app not installed?)"); return null }
        val ci = clientInfo(ctx)
        for (h in HOSTS) { val r = getWithTimeFix(ctx, secret, ci, h, path, query); if (r != null) return r }
        return null
    }

    /** Raw suggest JSON (for inspecting the response shape during bring-up). */
    fun rawSuggest(ctx: Context, keyword: String): String? =
        fetch(ctx, "/wefeed-tv-bff/search/suggest",
            mapOf("keyword" to keyword, "perPage" to "10", "host" to HOST_PARAM))

    /** Raw result JSON (bring-up). */
    fun rawResult(ctx: Context, keyword: String): String? =
        fetch(ctx, "/wefeed-tv-bff/search/result",
            mapOf("keyword" to keyword, "page" to "1", "perPage" to "20", "subjectType" to "0", "host" to HOST_PARAM))

    /**
     * Resolve a title to the best-matching MovieBox hit. Tries suggest, then the full result list.
     * Matching: exact (case-insensitive, trimmed) wins; else the first hit.
     */
    fun resolve(ctx: Context, keyword: String): Hit? {
        val norm = keyword.trim().lowercase()
        val hits = ArrayList<Hit>()
        rawSuggest(ctx, keyword)?.let { collectHits(it, hits) }
        if (hits.none { it.title.trim().lowercase() == norm }) {
            fetch(ctx, "/wefeed-tv-bff/search/result",
                mapOf("keyword" to keyword, "page" to "1", "perPage" to "20", "subjectType" to "0", "host" to HOST_PARAM))
                ?.let { collectHits(it, hits) }
        }
        return hits.firstOrNull { it.title.trim().lowercase() == norm }
            ?: hits.firstOrNull { it.title.trim().lowercase().startsWith(norm) }
            ?: hits.firstOrNull()
    }

    /** Walk any JSON and pull out {subjectId,title,subjectType,cover} objects, wherever they are nested. */
    private fun collectHits(json: String, out: MutableList<Hit>) {
        fun walk(o: Any?) {
            when (o) {
                is JSONObject -> {
                    val sid = o.optString("subjectId").ifEmpty { o.optString("subject_id") }
                    val title = o.optString("title").ifEmpty { o.optString("name") }
                    if (sid.isNotEmpty() && title.isNotEmpty()) {
                        val cover = o.optJSONObject("cover")?.optString("url")
                            ?: o.optString("cover").ifEmpty { o.optString("coverUrl").ifEmpty { null } }
                        out.add(Hit(sid, title, o.optInt("subjectType", o.optInt("subject_type", 0)), cover))
                    }
                    for (k in o.keys()) walk(o.get(k))
                }
                is org.json.JSONArray -> for (i in 0 until o.length()) walk(o.get(i))
            }
        }
        runCatching { walk(JSONObject(json)) }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** oneroom deep link onto the exact detail/player page (same route the Resume tile uses). */
    fun deepLink(subjectId: String) = "oneroom://com.community.mbox.tv/tv/detail_player?subjectId=$subjectId"

    /** A trending/home item straight from MovieBox's catalog: already has the subjectId, so it deep-links with no lookup. */
    data class Trend(val subjectId: String, val title: String, val subjectType: Int, val poster: String?, val banner: String?, val desc: String)

    /**
     * MovieBox's own home feed (/wefeed-tv-bff/home/operating) flattened into a trending list: every entry is a real
     * catalog subject with its subjectId, poster (cover) and landscape bannerImage. Far better than TMDB for this TV
     * because each tile then opens the exact title with no title-matching. "Continue watching" sections are skipped
     * (the launcher already has its own Resume tile). Refresh it hourly for an up-to-date list.
     */
    fun trending(ctx: Context): List<Trend> {
        val json = fetch(ctx, "/wefeed-tv-bff/home/operating",
            mapOf("page" to "1", "perPage" to "30", "host" to HOST_PARAM)) ?: return emptyList()
        val out = LinkedHashMap<String, Trend>()
        runCatching {
            val items = JSONObject(json).optJSONObject("data")?.optJSONArray("items") ?: return@runCatching
            for (i in 0 until items.length()) {
                val section = items.optJSONObject(i) ?: continue
                if (section.optString("title").lowercase().contains("continue")) continue
                val subs = section.optJSONArray("subjects") ?: continue
                for (j in 0 until subs.length()) {
                    val s = subs.optJSONObject(j) ?: continue
                    val sid = s.optString("subjectId"); val title = s.optString("title")
                    if (sid.isEmpty() || title.isEmpty() || out.containsKey(sid)) continue
                    val bits = listOfNotNull(
                        s.optString("genre").replace(",", " · ").ifEmpty { null },
                        s.optString("releaseDate").take(4).ifEmpty { null },
                        s.optString("imdbRatingValue").ifEmpty { null }?.let { "IMDb $it" }
                    )
                    out[sid] = Trend(
                        sid, title, s.optInt("subjectType"),
                        s.optJSONObject("cover")?.optString("url")?.ifEmpty { null },
                        s.optJSONObject("bannerImage")?.optString("url")?.ifEmpty { null },
                        bits.joinToString("   ·   ")
                    )
                }
            }
        }
        Log.i(TAG, "trending: ${out.size} items")
        return out.values.toList()
    }

    /** Raw home feed (bring-up). */
    fun rawHome(ctx: Context): String? =
        fetch(ctx, "/wefeed-tv-bff/home/operating", mapOf("page" to "1", "perPage" to "30", "host" to HOST_PARAM))
}

/** AES/GCM decode of the gateway's time-correction payload (key = secret[0..16) as UTF-8). */
private object GatewayTime {
    fun decode(encB64: String, secret: String): Long = try {
        val all = Base64.decode(encB64, Base64.NO_WRAP)
        val iv = all.copyOfRange(0, 12)
        val ct = all.copyOfRange(12, all.size)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            SecretKeySpec(secret.substring(0, 16).toByteArray(Charsets.UTF_8), "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        JSONObject(String(cipher.doFinal(ct))).optLong("time", 0L)
    } catch (_: Exception) { 0L }
}

package app.tvhome.launcher

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.URLEncoder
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
    // api6.aoneroom.com is MovieBox's own default base host (CacheIpPool.mHost); the others are fallbacks.
    private val HOSTS = listOf("api6.aoneroom.com", "api4.aoneroom.com", "tv.aoneroom.com")
    // The "host" query param MovieBox sends is the full base-URL string (CacheIpPool.g()); the BFF uses it for routing.
    private const val HOST_PARAM = "https://api6.aoneroom.com"
    @Volatile private var timeOffset = 0L
    @Volatile private var cachedSecret: String? = null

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

    /** One signed GET. Returns body on 200, or "GW.4410:<encTime>" so the caller can fix the clock and retry. */
    private fun get(secret: String, host: String, path: String, query: Map<String, String>): String? {
        val sorted = query.toSortedMap()
        val signQuery = sorted.entries.joinToString("&") { "${it.key}=${it.value}" }         // decoded, for the signature
        val urlQuery = sorted.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }      // encoded, for the URL
        val sigHeader = sign(secret, "GET", path, signQuery)
        return try {
            val conn = (URL("https://$host$path?$urlQuery").openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("x-tr-signature", sigHeader)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            Log.i(TAG, "GET $host$path code=$code len=${body.length}")
            if (code in 200..299) body
            else {
                // time rejection → hand the encrypted server time back for a retry
                val enc = runCatching { JSONObject(body) }.getOrNull()?.optString("errorMsg").takeIf {
                    runCatching { JSONObject(body).optString("errorCode") }.getOrNull() == "GW.4410"
                }
                if (!enc.isNullOrEmpty()) "GW.4410:$enc" else { Log.w(TAG, "body=${body.take(300)}"); null }
            }
        } catch (e: Exception) {
            Log.w(TAG, "GET $host$path failed: $e"); null
        }
    }

    private fun getWithTimeFix(secret: String, host: String, path: String, query: Map<String, String>): String? {
        val r = get(secret, host, path, query) ?: return null
        if (r.startsWith("GW.4410:")) {
            val serverTime = GatewayTime.decode(r.removePrefix("GW.4410:"), secret)
            if (serverTime > 0) {
                timeOffset = serverTime - System.currentTimeMillis()
                Log.i(TAG, "clock off by ${timeOffset}ms, retrying")
                val r2 = get(secret, host, path, query)
                return if (r2 != null && !r2.startsWith("GW.4410:")) r2 else null
            }
            return null
        }
        return r
    }

    /** Try each host until one answers. */
    private fun fetch(ctx: Context, path: String, query: Map<String, String>): String? {
        val secret = secret(ctx)
        if (secret.isEmpty()) { Log.w(TAG, "no MovieBox secret (app not installed?)"); return null }
        for (h in HOSTS) { val r = getWithTimeFix(secret, h, path, query); if (r != null) return r }
        return null
    }

    /** Raw suggest JSON (for inspecting the response shape during bring-up). */
    fun rawSuggest(ctx: Context, keyword: String): String? =
        fetch(ctx, "/wefeed-tv-bff/search/suggest",
            mapOf("keyword" to keyword, "perPage" to "10", "host" to HOST_PARAM))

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

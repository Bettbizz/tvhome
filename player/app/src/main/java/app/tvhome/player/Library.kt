package app.tvhome.player

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** One stream from an M3U playlist. */
data class Channel(
    val id: String,
    val name: String,
    val url: String,
    val logo: String?,
    val group: String,
    /** Original tvg-id from the playlist — may be a TMDB ID (numeric or tmdb:123456). */
    val tvgId: String? = null,
)

/** One EPG entry. */
data class Programme(
    val start: Long,
    val stop: Long,
    val title: String,
    val desc: String?,
)

/** Something the owner was watching, so it can be resumed. */
data class Resume(
    val url: String,
    val name: String,
    val logo: String?,
    val positionMs: Long,
    val durationMs: Long,
    val live: Boolean,
    val at: Long,
)

/** Settings, stored on the TV only. Nothing here is ever committed or uploaded. */
class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("bizzfy_player", Context.MODE_PRIVATE)

    var playlistUrl: String
        get() = sp.getString("playlist_url", "") ?: ""
        set(value) = sp.edit().putString("playlist_url", value.trim()).apply()

    var epgUrl: String
        get() = sp.getString("epg_url", "") ?: ""
        set(value) = sp.edit().putString("epg_url", value.trim()).apply()

    var browserUrl: String
        get() = sp.getString("browser_url", "https://") ?: "https://"
        set(value) = sp.edit().putString("browser_url", value.trim()).apply()

    /** TMDB API key (v3), stored on this TV only. Set via Settings or: adb shell am start -n app.tvhome.player/.MainActivity --es tmdb_key "YOUR_KEY" */
    var tmdbKey: String
        get() = sp.getString("tmdb_key", "") ?: ""
        set(value) = sp.edit().putString("tmdb_key", value.trim()).apply()

    var showLogos: Boolean
        get() = sp.getBoolean("logos", true)
        set(value) = sp.edit().putBoolean("logos", value).apply()

    private fun favouritesSet(): MutableSet<String> =
        (sp.getStringSet("favourites", emptySet()) ?: emptySet()).toMutableSet()

    fun isFavourite(url: String): Boolean = favouritesSet().contains(url)

    fun toggleFavourite(url: String): Boolean {
        val set = favouritesSet()
        val now: Boolean
        if (set.contains(url)) {
            set.remove(url)
            now = false
        } else {
            set.add(url)
            now = true
        }
        sp.edit().putStringSet("favourites", set).apply()
        return now
    }

    fun resumeList(): List<Resume> {
        val raw = sp.getString("resume", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Resume(
                    url = o.optString("url"),
                    name = o.optString("name"),
                    logo = o.optString("logo").ifBlank { null },
                    positionMs = o.optLong("pos"),
                    durationMs = o.optLong("dur"),
                    live = o.optBoolean("live"),
                    at = o.optLong("at"),
                )
            }.filter { it.url.isNotBlank() }.sortedByDescending { it.at }
        }.getOrElse { emptyList() }
    }

    fun rememberResume(entry: Resume) {
        val keep = resumeList().filterNot { it.url == entry.url }.take(11)
        val arr = JSONArray()
        (listOf(entry) + keep).forEach { r ->
            arr.put(
                JSONObject()
                    .put("url", r.url)
                    .put("name", r.name)
                    .put("logo", r.logo ?: "")
                    .put("pos", r.positionMs)
                    .put("dur", r.durationMs)
                    .put("live", r.live)
                    .put("at", r.at)
            )
        }
        sp.edit().putString("resume", arr.toString()).apply()
    }

    fun forgetResume(url: String) {
        val keep = resumeList().filterNot { it.url == url }
        val arr = JSONArray()
        keep.forEach { r ->
            arr.put(
                JSONObject()
                    .put("url", r.url)
                    .put("name", r.name)
                    .put("logo", r.logo ?: "")
                    .put("pos", r.positionMs)
                    .put("dur", r.durationMs)
                    .put("live", r.live)
                    .put("at", r.at)
            )
        }
        sp.edit().putString("resume", arr.toString()).apply()
    }

    fun position(url: String): Long = sp.getLong("pos:$url", 0L)

    fun savePosition(url: String, ms: Long) = sp.edit().putLong("pos:$url", ms).apply()

    /** Sites you typed into the browser tab. */
    fun bookmarks(): List<String> {
        val raw = sp.getString("bookmarks", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
        }.getOrElse { emptyList() }
    }

    fun addBookmark(url: String) {
        val clean = url.trim()
        if (clean.isBlank()) return
        val list = (listOf(clean) + bookmarks().filterNot { it == clean }).take(12)
        sp.edit().putString("bookmarks", JSONArray(list).toString()).apply()
    }

    fun removeBookmark(url: String) {
        val list = bookmarks().filterNot { it == url }
        sp.edit().putString("bookmarks", JSONArray(list).toString()).apply()
    }
}

/** A playlist entry that is a file rather than a live channel resumes like a movie. */
val Channel.isVod: Boolean
    get() = url.substringBefore('?').lowercase().let {
        it.endsWith(".mp4") || it.endsWith(".mkv") || it.endsWith(".avi") ||
            it.endsWith(".mov") || it.endsWith(".webm") || it.endsWith(".m4v")
    }

/** Playlist and guide storage, cached on the TV. */
object Library {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    var channels: List<Channel> = emptyList()
        private set

    @Volatile
    var programmes: Map<String, List<Programme>> = emptyMap()
        private set

    @Volatile
    var lastPlaylistError: String? = null

    @Volatile
    var lastEpgError: String? = null

    private fun cacheFile(context: Context) = File(context.filesDir, "channels.json")

    /** Load the cached playlist if there is one; returns true when channels are available. */
    fun loadCache(context: Context): Boolean {
        if (channels.isNotEmpty()) return true
        val file = cacheFile(context)
        if (!file.exists()) return false
        return runCatching {
            val arr = JSONArray(file.readText())
            val list = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Channel(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    url = o.optString("url"),
                    logo = o.optString("logo").ifBlank { null },
                    group = o.optString("group").ifBlank { "Live TV" },
                    tvgId = o.optString("tvgId").ifBlank { null },
                )
            }
            channels = list
            list.isNotEmpty()
        }.getOrElse { false }
    }

    private fun saveCache(context: Context, list: List<Channel>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("url", c.url)
                    .put("logo", c.logo ?: "")
                    .put("group", c.group)
                    .put("tvgId", c.tvgId ?: "")
            )
        }
        runCatching { cacheFile(context).writeText(arr.toString()) }
    }

    suspend fun refreshPlaylist(context: Context, url: String): String? {
        lastPlaylistError = null
        if (url.isBlank()) {
            lastPlaylistError = "No playlist URL set"
            return lastPlaylistError
        }
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "BizzfyPlayer/0.1")
                .build()
            val text = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("Playlist HTTP ${response.code}")
                    response.body?.string() ?: error("Empty playlist response")
                }
            }
            val list = M3u.parse(text).ifEmpty { error("No channels found in that playlist") }
            channels = list
            saveCache(context, list)
            null
        }.getOrElse { e ->
            lastPlaylistError = e.message ?: e.javaClass.simpleName
            lastPlaylistError
        }
    }

    suspend fun refreshEpg(context: Context, url: String, wanted: Set<String>): String? {
        lastEpgError = null
        if (url.isBlank()) return null
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "BizzfyPlayer/0.1")
                .build()
            val parsed = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("Guide HTTP ${response.code}")
                    val body = response.body ?: error("Empty guide response")
                    body.byteStream().use { stream ->
                        Xmltv.parse(stream, wanted, System.currentTimeMillis() - 3_600_000L)
                    }
                }
            }
            programmes = parsed
            null
        }.getOrElse { e ->
            lastEpgError = e.message ?: e.javaClass.simpleName
            lastEpgError
        }
    }

    fun nowPlaying(channel: Channel): Programme? {
        val now = System.currentTimeMillis()
        return programmes[channel.id]?.firstOrNull { now in it.start until it.stop }
    }

    fun nextUp(channel: Channel): Programme? {
        val now = System.currentTimeMillis()
        return programmes[channel.id]?.firstOrNull { it.start > now }
    }
}

/** Minimal, tolerant M3U / M3U8 playlist reader (the #EXTINF shape IPTV providers use). */
object M3u {

    private val attribute = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun parse(text: String): List<Channel> {
        val out = ArrayList<Channel>(2048)
        var attrs: Map<String, String> = emptyMap()
        var pendingName: String? = null
        var pendingGroup: String? = null
        var pendingTvgId: String? = null
        var pendingLogo: String? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingName = line.substringAfterLast(',').trim().ifBlank { null }
                    attrs = attribute.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                    pendingTvgId = attrs["tvg-id"]?.takeIf { it.isNotBlank() }
                    pendingLogo = (attrs["tvg-logo"] ?: attrs["logo"])?.takeIf { it.isNotBlank() }
                    pendingGroup = attrs["group-title"]?.takeIf { it.isNotBlank() }
                }
                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    pendingGroup = line.substringAfter(':').trim().ifBlank { pendingGroup }
                }
                line.startsWith("#") -> Unit
                else -> {
                    if (line.startsWith("http://") || line.startsWith("https://") || line.startsWith("rtmp")) {
                        val name = pendingName ?: line.substringAfterLast('/')
                        val id = pendingTvgId ?: name.lowercase().replace(' ', '.')
                        out.add(
                            Channel(
                                id = id,
                                name = name,
                                url = line,
                                logo = pendingLogo,
                                group = pendingGroup ?: "Live TV",
                                tvgId = pendingTvgId,
                            )
                        )
                    }
                    pendingName = null
                    pendingTvgId = null
                    pendingLogo = null
                    pendingGroup = null
                    attrs = emptyMap()
                }
            }
        }
        return out.distinctBy { it.url }
    }
}

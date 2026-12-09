package app.tvhome.player

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** TMDB (The Movie Database) integration — artwork, metadata, cast, ratings.
 *
 *   Matching: channel.tvgId is used directly when it looks like a TMDB ID:
 *     - numeric: "550" → movie 550 (Fight Club)
 *     - prefixed: "tmdb:550" or "tv:1399" → explicit type + ID
 *   Fallback: none — owner controls the playlist, so tvg-id is the contract.
 *
 *   Caching: JSON in app filesDir/tmdb_cache.json, keyed by "movie:550" / "tv:1399".
 *   Images: base URL "https://image.tmdb.org/t/p/" + size + path.
 *     backdrop: w1280 (hero), w780 (cards), original (details)
 *     poster:   w342 (cards), w500 (details)
 *
 *   API key lives in Prefs.tmdbKey (set via Settings or adb intent extra). No key in repo.
 */
object Tmdb {

    private const val BASE = "https://api.themoviedb.org/3"
    private const val IMG_BASE = "https://image.tmdb.org/t/p/"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** TMDB item type. */
    enum class MediaType(val prefix: String) {
        MOVIE("movie"),
        TV("tv"),
    }

    /** Parsed TMDB reference from a channel's tvgId. */
    data class Ref(
        val type: MediaType,
        val id: Int,
    ) {
        override fun toString(): String = "${type.prefix}:$id"
        val cacheKey: String get() = toString()
        val detailUrl: String get() = "$BASE/${type.prefix}/$id?append_to_response=credits,images,videos,external_ids"

        fun backdropUrl(size: String = "w1280"): String? = backdropPath?.let { "$IMG_BASE$size$it" }
        fun posterUrl(size: String = "w342"): String? = posterPath?.let { "$IMG_BASE$size$it" }

        var backdropPath: String? = null
        var posterPath: String? = null
        var title: String = ""
        var overview: String = ""
        var voteAverage: Double = 0.0
        var voteCount: Int = 0
        var releaseDate: String? = null
        var firstAirDate: String? = null
        var genres: List<String> = emptyList()
        var cast: List<CastMember> = emptyList()
        var runtime: Int? = null
        var episodeRuntime: List<Int> = emptyList()
        var numberOfSeasons: Int? = null
        var numberOfEpisodes: Int? = null
        var status: String = ""
        var tagline: String = ""
        var homepage: String = ""
        var imdbId: String? = null
        var tvdbId: Int? = null
    }

    data class CastMember(
        val name: String,
        val character: String?,
        val profilePath: String?,
        val order: Int,
    ) {
        fun profileUrl(size: String = "w185"): String? = profilePath?.let { "$IMG_BASE$size$it" }
    }

    /** Extract a TMDB Ref from a channel's tvgId. Returns null if not a valid TMDB reference. */
    fun parseRef(tvgId: String?): Ref? {
        tvgId?.trim()?.let { raw ->
            val lower = raw.lowercase()
            return when {
                lower.startsWith("tmdb:") -> {
                    val idStr = lower.substringAfter("tmdb:").takeIf { it.matches(Regex("^\\d+$")) }?.toIntOrNull()
                    idStr?.let { Ref(MediaType.MOVIE, it) }
                }
                lower.startsWith("tv:") -> {
                    val idStr = lower.substringAfter("tv:").takeIf { it.matches(Regex("^\\d+$")) }?.toIntOrNull()
                    idStr?.let { Ref(MediaType.TV, it) }
                }
                lower.matches(Regex("^\\d+$")) -> {
                    // Numeric only — assume movie (most common for IPTV). Owner can prefix tv: for series.
                    Ref(MediaType.MOVIE, raw.toInt())
                }
                else -> null
            }
        }
        return null
    }

    /** Fetch full details for a Ref, using on-disk cache. Returns null if no API key or fetch fails. */
    suspend fun fetch(context: Context, ref: Ref, apiKey: String): Ref? {
        Log.i("BizzfyPlayer", "Tmdb.fetch: ref=$ref apiKeyLen=${apiKey.length}")
        if (apiKey.isBlank()) return null
        val cacheFile = File(context.filesDir, "tmdb_cache.json")
        val cached: JSONObject? = runCatching {
            if (cacheFile.exists()) {
                val obj = JSONObject(cacheFile.readText())
                obj.optJSONObject(ref.cacheKey)
            } else {
                null
            }
        }.getOrElse { null }

        if (cached != null) {
            Log.i("BizzfyPlayer", "Tmdb.fetch: cache HIT for ${ref.cacheKey}")
            return hydrate(ref, cached)
        }

        Log.i("BizzfyPlayer", "Tmdb.fetch: cache MISS, fetching from API for ${ref.cacheKey}")
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(ref.detailUrl)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $apiKey")
                .build()
            client.newCall(request).execute().use { response ->
                Log.i("BizzfyPlayer", "Tmdb.fetch: HTTP ${response.code} for ${ref.cacheKey}")
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val obj = JSONObject(body)
                // Persist to cache
                runCatching {
                    val cacheObj = if (cacheFile.exists()) JSONObject(cacheFile.readText()) else JSONObject()
                    cacheObj.put(ref.cacheKey, obj)
                    cacheFile.writeText(cacheObj.toString())
                }
                Log.i("BizzfyPlayer", "Tmdb.fetch: cached and hydrated ${ref.cacheKey}")
                hydrate(ref, obj)
            }
        }
    }

    private fun hydrate(ref: Ref, obj: JSONObject): Ref {
        ref.title = obj.optString("title", obj.optString("name", ""))
        ref.overview = obj.optString("overview", "")
        ref.voteAverage = obj.optDouble("vote_average", 0.0)
        ref.voteCount = obj.optInt("vote_count", 0)
        ref.releaseDate = obj.optString("release_date").takeIf { it.isNotBlank() }
        ref.firstAirDate = obj.optString("first_air_date").takeIf { it.isNotBlank() }
        ref.backdropPath = obj.optString("backdrop_path").takeIf { it.isNotBlank() }
        ref.posterPath = obj.optString("poster_path").takeIf { it.isNotBlank() }
        ref.genres = JSONArray(obj.optString("genres", "[]")).toList().mapNotNull { (it as JSONObject).optString("name").takeIf { it.isNotBlank() } }
        val creditsObj = obj.optJSONObject("credits")
        val castArray = creditsObj?.optJSONArray("cast") ?: JSONArray()
        ref.cast = castArray.toList()
            .mapNotNull { c ->
                val o = c as JSONObject
                val name = o.optString("name")
                val character = o.optString("character").takeIf { it.isNotBlank() }
                val profile = o.optString("profile_path").takeIf { it.isNotBlank() }
                val order = o.optInt("order", 999)
                if (name.isBlank()) null else CastMember(name, character, profile, order)
            }
            .sortedBy { it.order }
            .take(12)
        ref.runtime = obj.optInt("runtime").takeIf { it > 0 }
        ref.episodeRuntime = JSONArray(obj.optString("episode_run_time", "[]")).toList().mapNotNull { (it as Int).takeIf { it > 0 } }
        ref.numberOfSeasons = obj.optInt("number_of_seasons").takeIf { it > 0 }
        ref.numberOfEpisodes = obj.optInt("number_of_episodes").takeIf { it > 0 }
        ref.status = obj.optString("status", "")
        ref.tagline = obj.optString("tagline", "")
        ref.homepage = obj.optString("homepage", "")
        ref.imdbId = obj.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.isNotBlank() }
        ref.tvdbId = obj.optJSONObject("external_ids")?.optInt("tvdb_id")?.takeIf { it > 0 }
        return ref
    }

    /** Clear the TMDB cache (useful when API key changes). */
    fun clearCache(context: Context) {
        File(context.filesDir, "tmdb_cache.json").delete()
    }

    private fun JSONArray.toList(): List<Any> = (0 until length()).map { get(it) }
}
package app.tvhome.launcher

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Live scores for the Orbit home.
 *
 * ESPN's scoreboard is the canonical feed, but this ISP drops it (and the Livescore CDN) outright, so each
 * request first tries ESPN directly and then the same URL through a reader endpoint that answers properly
 * from here. Results are split into three groups for the three home rows: playing now, finished, and
 * still to come (the "next" row). Team crests and league badges come with the same payload.
 *
 * Each league is cached on its own and only re-fetched every few minutes: the reader endpoint throttles
 * bursts, so asking for a dozen leagues every minute just returns errors.
 */
internal object LiveScores {

    class Line(
        val league: String,
        val badge: String,
        val home: String,
        val away: String,
        val homeLogo: String,
        val awayLogo: String,
        val homeScore: Int,
        val awayScore: Int,
        val minute: String,
        val kickoff: String,
        val live: Boolean
    )

    class Groups(
        val live: List<Line>,
        val finished: List<Line>,
        val upcoming: List<Line>
    )

    /** espn slug -> short display name, in the order the rows should prefer them. */
    private val leagues = listOf(
        "soccer/eng.1" to "PL",
        "soccer/uefa.champions" to "UCL",
        "soccer/esp.1" to "LaLiga",
        "soccer/ita.1" to "SerieA",
        "soccer/ger.1" to "Bundes",
        "soccer/fra.1" to "Ligue1",
        "soccer/caf.champions" to "CAF",
        "basketball/nba" to "NBA"
    )

    private val pool = Executors.newFixedThreadPool(6)
    private val reader = "https://r.jina.ai/"

    /** When the direct hosts time out, skip them for a while instead of paying the timeout per request. */
    @Volatile private var directBlockedUntil = 0L

    /** Per league: last good lines and when they were fetched. Keeps the rows useful when one call fails. */
    private val leagueCache = HashMap<String, Pair<Long, List<Line>>>()

    @Volatile private var cached = Groups(emptyList(), emptyList(), emptyList())
    @Volatile private var cachedAt = 0L

    private const val LEAGUE_TTL_MS = 3 * 60_000L
    private const val GROUPS_TTL_MS = 45_000L

    fun cachedGroups(): Groups = cached

    fun fetch(ctx: Context, onUpdate: ((Groups) -> Unit)? = null): Groups {
        val now = System.currentTimeMillis()
        if (now - cachedAt < GROUPS_TTL_MS &&
            (cached.live.isNotEmpty() || cached.finished.isNotEmpty() || cached.upcoming.isNotEmpty())
        ) return cached

        // Merge everything we hold into the three rows the home screen wants.
        fun snapshot(): Groups {
            val live = ArrayList<Line>()
            val finished = ArrayList<Line>()
            val upcoming = ArrayList<Line>()
            synchronized(leagueCache) {
                leagues.forEach { (slug, _) ->
                    leagueCache[slug]?.second?.forEach { line ->
                        when {
                            line.live -> live.add(line)
                            line.minute == "FT" -> finished.add(line)
                            else -> upcoming.add(line)
                        }
                    }
                }
            }
            return Groups(live, finished, upcoming)
        }

        // Only ask for leagues we do not already hold; the rest are reused from the cache.
        val todo = leagues.filter { (slug, _) ->
            val hit = synchronized(leagueCache) { leagueCache[slug] }
            hit == null || now - hit.first > LEAGUE_TTL_MS
        }
        val jobs = todo.map { (slug, name) ->
            pool.submit {
                val lines = runCatching { fetchLeague(slug, name) }.getOrElse { e ->
                    android.util.Log.w("TvHome", "scores $slug failed: ${e.javaClass.simpleName}")
                    emptyList()
                }
                if (lines.isNotEmpty()) {
                    synchronized(leagueCache) { leagueCache[slug] = System.currentTimeMillis() to lines }
                }
                if (lines.isNotEmpty()) runCatching { onUpdate?.invoke(snapshot()) }
            }
        }
        jobs.forEach { runCatching { it.get(25, TimeUnit.SECONDS) } }

        val groups = snapshot()
        if (groups.live.isNotEmpty() || groups.finished.isNotEmpty() || groups.upcoming.isNotEmpty()) {
            cached = groups
            cachedAt = System.currentTimeMillis()
        }
        return groups
    }

    private fun fetchLeague(slug: String, name: String): List<Line> {
        val url = "https://site.api.espn.com/apis/site/v2/sports/$slug/scoreboard"
        val body = get(url)
        if (body == null) {
            android.util.Log.w("TvHome", "scores $slug: no body")
            return emptyList()
        }
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            android.util.Log.w("TvHome", "scores $slug: not json (${body.length}) ${body.take(90)}")
            return emptyList()
        }
        val events = root.optJSONArray("events")
        if (events == null) {
            android.util.Log.w("TvHome", "scores $slug: no events (${body.length}) ${body.take(90)}")
            return emptyList()
        }
        val badge = root.optJSONArray("leagues")?.optJSONObject(0)
            ?.optJSONArray("logos")?.optJSONObject(0)?.optString("href").orEmpty()

        val lines = ArrayList<Line>()
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val comp = ev.optJSONArray("competitions")?.optJSONObject(0) ?: continue
            val status = comp.optJSONObject("status") ?: ev.optJSONObject("status")
            val type = status?.optJSONObject("type")
            val state = type?.optString("state").orEmpty()
            val detail = type?.optString("shortDetail").orEmpty()
            val competitors = comp.optJSONArray("competitors") ?: continue
            var home = ""
            var away = ""
            var homeLogo = ""
            var awayLogo = ""
            var hs = 0
            var as_ = 0
            for (c in 0 until competitors.length()) {
                val o = competitors.optJSONObject(c) ?: continue
                val team = o.optJSONObject("team")
                val title = team?.optString("shortDisplayName").orEmpty()
                    .ifEmpty { team?.optString("displayName").orEmpty() }
                val logo = team?.optString("logo").orEmpty()
                if (o.optString("homeAway") == "home") {
                    home = title
                    homeLogo = logo
                    hs = o.optString("score").toIntOrNull() ?: 0
                } else {
                    away = title
                    awayLogo = logo
                    as_ = o.optString("score").toIntOrNull() ?: 0
                }
            }
            if (home.isEmpty() || away.isEmpty()) continue
            val live = state == "in"
            val finishedState = state == "post"
            val minute = when {
                live -> detail.ifEmpty { "LIVE" }
                finishedState -> "FT"
                else -> ""
            }
            lines.add(
                Line(
                    league = name,
                    badge = badge,
                    home = home,
                    away = away,
                    homeLogo = homeLogo,
                    awayLogo = awayLogo,
                    homeScore = hs,
                    awayScore = as_,
                    minute = minute,
                    kickoff = kickoffLabel(ev.optString("date")),
                    live = live
                )
            )
        }
        return lines
    }

    /** ESPN's ISO kickoff in the TV's own clock, e.g. 20:00. */
    private fun kickoffLabel(iso: String): String {
        if (iso.isEmpty()) return ""
        return runCatching {
            val inFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = inFmt.parse(iso) ?: return ""
            SimpleDateFormat("HH:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }.format(date)
        }.getOrDefault("")
    }

    /** Direct first; when the ISP drops the host, retry through the reader and keep the JSON part. */
    private fun get(url: String): String? {
        if (System.currentTimeMillis() >= directBlockedUntil) {
            direct(url)?.let { return it }
            directBlockedUntil = System.currentTimeMillis() + 10 * 60_000L
        }
        // The reader caches pages, so an unchanging URL can answer with scores from an hour ago.
        val bust = url + (if (url.contains('?')) "&" else "?") + "_=" + System.currentTimeMillis()
        val viaReader = direct(reader + bust, 8000) ?: return null
        val start = viaReader.indexOf('{')
        return if (start >= 0) viaReader.substring(start) else null
    }

    private fun direct(url: String, connectMs: Int = 3000): String? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = 8000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12; TV)")
        // The reader answers with its own JSON envelope when asked for JSON; ask for text and keep the
        // raw page (the score JSON) instead.
        conn.setRequestProperty("Accept", if (url.contains("r.jina.ai")) "text/plain" else "application/json")
        try {
            if (conn.responseCode != 200) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { conn.disconnect() }
        }
    } catch (_: Exception) {
        null
    }
}
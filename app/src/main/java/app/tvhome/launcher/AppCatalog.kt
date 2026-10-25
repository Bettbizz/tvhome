package app.tvhome.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Lists read from other apps' screens by the accessibility helper: PlayFy's matches and YouCine's live channels.
 * Neither app offers its lists to other apps, so whatever they show on screen is saved here (titles only) and the
 * home screen shows it. Playing one opens the app and selects that entry (Tapper).
 */
internal object AppCatalog {
    const val PLAYFY = "com.playfy.tv"
    const val YOUCINE = "com.world.youcinetv"

    class Entry(val title: String, val detail: String?, val seenAt: Long)

    private const val PREFS = "catalog"
    private const val MAX = 60
    // Matches are dropped 12 h after they were last seen; channels stay until seen again (they rarely change)
    private const val MATCH_TTL = 12 * 3600_000L

    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(l: (String) -> Unit) { listeners.add(l) }
    fun removeListener(l: (String) -> Unit) { listeners.remove(l) }

    fun entries(ctx: Context, pkg: String): List<Entry> {
        val raw = ctx.getSharedPreferences(PREFS, 0).getString(pkg, null) ?: return emptyList()
        val now = System.currentTimeMillis()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .map { Entry(it.getString("t"), it.optString("d").ifEmpty { null }, it.optLong("s")) }
                .filter { pkg != PLAYFY || now - it.seenAt < MATCH_TTL }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Called by the helper (debounced) while one of the apps is on screen. */
    fun scan(ctx: Context, pkg: String, root: AccessibilityNodeInfo, screen: String?) {
        val found = when (pkg) {
            PLAYFY -> readMatches(root)
            YOUCINE -> if (isYouCineLiveScreen(root, screen)) readChannels(root) else emptyList()
            else -> emptyList()
        }
        if (found.isEmpty()) return
        val now = System.currentTimeMillis()
        // Newly seen entries first in screen order, then the older ones not on screen now
        val seen = found.map { Entry(it.first, it.second, now) }
        val titles = seen.map { it.title }.toSet()
        val merged = (seen + entries(ctx, pkg).filter { it.title !in titles }).take(MAX)
        val old = ctx.getSharedPreferences(PREFS, 0).getString(pkg, null)
        val json = JSONArray().also { arr ->
            merged.forEach { arr.put(JSONObject().put("t", it.title).put("d", it.detail ?: "").put("s", it.seenAt)) }
        }.toString()
        ctx.getSharedPreferences(PREFS, 0).edit().putString(pkg, json).apply()
        // Tell the home screen only when the titles changed (seen times alone change on every scan)
        if (old == null || JSONArray(old).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("t") } } != merged.map { it.title }) {
            main.post { listeners.forEach { it(pkg) } }
        }
    }

    // ---------- Reading the screens ----------

    /** Every clickable or focusable item that has no clickable item inside it, with its texts in screen order. */
    private fun items(root: AccessibilityNodeInfo): List<List<String>> {
        val out = ArrayList<List<String>>()
        fun texts(n: AccessibilityNodeInfo, acc: MutableList<String>, depth: Int) {
            if (depth > 8) return
            (n.text ?: n.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { acc.add(it) }
            for (i in 0 until n.childCount) n.getChild(i)?.let { texts(it, acc, depth + 1) }
        }
        fun hasClickableChild(n: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 8) return false
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                if (c.isClickable || c.isFocusable || hasClickableChild(c, depth + 1)) return true
            }
            return false
        }
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30 || !n.isVisibleToUser) return
            if ((n.isClickable || n.isFocusable) && !hasClickableChild(n, 0)) {
                val t = ArrayList<String>()
                texts(n, t, 0)
                if (t.isNotEmpty()) out.add(t.distinct())
                return
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    private val vs = Regex("""\s(vs\.?|v|x|-)\s""", RegexOption.IGNORE_CASE)
    private val time = Regex("""\b([01]?\d|2[0-3])[:h.][0-5]\d\b|\bLIVE\b|\bAO VIVO\b|\bEN VIVO\b|\bFT\b|\d+'""", RegexOption.IGNORE_CASE)

    /**
     * PlayFy: an item is a match when it names two teams ("A vs B" in one text, or two team names plus a time).
     * Title "A vs B"; detail the rest (kick-off time, LIVE, league).
     */
    // PlayFy match card texts: "Football | Premier League", "Match Started", "1:33:35", "Liverpool FC", "Live", "Brighton…"
    private val status = Regex("""^(live|hot|match started|starts? in.*|upcoming|ended|finished|ft|ht|today|tomorrow)$""", RegexOption.IGNORE_CASE)

    private fun readMatches(root: AccessibilityNodeInfo): List<Pair<String, String?>> =
        items(root).mapNotNull { t ->
            val vsText = t.firstOrNull { vs.containsMatchIn(it) && it.length <= 70 }
            if (vsText != null) {
                return@mapNotNull vsText to t.filter { it != vsText }.joinToString(" · ").ifEmpty { null }
            }
            val league = t.firstOrNull { it.contains(" | ") }
            val live = t.any { it.equals("Live", true) || it.equals("Match Started", true) }
            // Kick-off time or date for upcoming matches (anything with digits that is not the running timer)
            val whenText = if (live) null else t.firstOrNull { it != league && it.any { c -> c.isDigit() } && it.length <= 30 }
            val teams = t.filter {
                it != league && it != whenText && !status.matches(it.trim()) && it.any { c -> c.isLetter() } &&
                    !Regex("""^\d+(:\d\d){1,2}$""").matches(it.trim()) && it.length in 2..40
            }
            if (teams.size < 2) return@mapNotNull null
            val sport = league?.substringAfter(" | ")?.trim()
            "${teams[0]} vs ${teams[1]}" to listOfNotNull(if (live) "LIVE" else whenText, sport).joinToString(" · ").ifEmpty { null }
        }.distinctBy { it.first }

    // YouCine's live channel screens (activity names checked after reading the real screen; text fallback)
    private val youCineLiveScreens = listOf("live", "channel", "iptv", "tv")

    private fun isYouCineLiveScreen(root: AccessibilityNodeInfo, screen: String?): Boolean {
        val s = screen?.substringAfterLast('.')?.lowercase() ?: ""
        if (youCineLiveScreens.any { s.contains(it) } && !s.contains("home") && !s.contains("welcome")) return true
        return false
    }

    /** YouCine channels: short single-name items (a channel name, maybe with a programme line). */
    private fun readChannels(root: AccessibilityNodeInfo): List<Pair<String, String?>> =
        items(root).mapNotNull { t ->
            val name = t.first()
            if (name.length !in 2..40) null else name to t.drop(1).joinToString(" · ").ifEmpty { null }
        }.distinctBy { it.first }
}

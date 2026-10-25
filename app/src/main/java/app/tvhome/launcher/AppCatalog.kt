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
    const val MBOX = "com.community.mbox.tv"

    /** num: YouCine's channel number (from its player's channel list), when known. */
    class Entry(val title: String, val detail: String?, val seenAt: Long, val num: Int? = null)

    private const val PREFS = "catalog"
    private const val MAX = 150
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
                .map {
                    Entry(it.getString("t"), it.optString("d").ifEmpty { null }, it.optLong("s"),
                        if (it.has("n")) it.getInt("n") else null)
                }
                .filter { pkg != PLAYFY || now - it.seenAt < MATCH_TTL }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Called by the helper (debounced) while one of the apps is on screen. */
    fun scan(ctx: Context, pkg: String, root: AccessibilityNodeInfo, screen: String?) {
        val now = System.currentTimeMillis()
        val seen = when (pkg) {
            PLAYFY -> readMatches(root).map { Entry(it.first, it.second, now) }
            YOUCINE -> when {
                isYouCinePlayer(root) -> numberedChannels(root).map { Entry(it.second, null, now, it.first) }
                isYouCineLiveScreen(root, screen) -> readChannels(root).map { Entry(it.first, it.second, now) }
                else -> emptyList()
            }
            MBOX -> readMovieBoxContinue(root).map { Entry(it.first, it.second, now) }
            else -> emptyList()
        }
        if (seen.isEmpty()) return
        // MovieBox's "continue watching" replaces the list in its current on-screen order (no stale movies kept)
        if (pkg == MBOX) {
            val json = JSONArray().also { arr -> seen.forEach { arr.put(JSONObject().put("t", it.title).put("d", it.detail ?: "").put("s", it.seenAt)) } }.toString()
            val old = ctx.getSharedPreferences(PREFS, 0).getString(pkg, null)
            ctx.getSharedPreferences(PREFS, 0).edit().putString(pkg, json).apply()
            if (old == null || JSONArray(old).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("t") } } != seen.map { it.title }) {
                main.post { listeners.forEach { it(pkg) } }
            }
            return
        }
        // Newly seen entries first in screen order, then the older ones not on screen now (keeping known numbers);
        // YouCine's channels in channel-number order
        val titles = seen.map { it.title.lowercase() }.toSet()
        val before = entries(ctx, pkg)
        val nums = before.filter { it.num != null }.associate { it.title.lowercase() to it.num }
        var merged = (seen.map { if (it.num == null && nums[it.title.lowercase()] != null) Entry(it.title, it.detail, it.seenAt, nums[it.title.lowercase()]) else it } +
            before.filter { it.title.lowercase() !in titles })
        if (pkg == YOUCINE) merged = merged.sortedBy { it.num ?: Int.MAX_VALUE }
        merged = merged.take(MAX)
        val old = ctx.getSharedPreferences(PREFS, 0).getString(pkg, null)
        val json = JSONArray().also { arr ->
            merged.forEach {
                val o = JSONObject().put("t", it.title).put("d", it.detail ?: "").put("s", it.seenAt)
                it.num?.let { n -> o.put("n", n) }
                arr.put(o)
            }
        }.toString()
        ctx.getSharedPreferences(PREFS, 0).edit().putString(pkg, json).apply()
        // Tell the home screen only when the titles changed (seen times alone change on every scan)
        if (old == null || JSONArray(old).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("t") } } != merged.map { it.title }) {
            main.post { listeners.forEach { it(pkg) } }
        }
    }

    // ---------- Reading the screens ----------

    // MovieBox's "Continue watching" row: items have a content-description like "Delivery Man, 36 percent watched".
    private val mboxItem = Regex("""^(.+?),\s*(\d+)\s*percent watched$""", RegexOption.IGNORE_CASE)

    fun readMovieBoxContinue(root: AccessibilityNodeInfo): List<Pair<String, String?>> {
        val out = ArrayList<Pair<String, String?>>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25) return
            (n.contentDescription ?: n.text)?.toString()?.let { t ->
                mboxItem.find(t.trim())?.let { m -> out.add(m.groupValues[1].trim() to "${m.groupValues[2]}% watched") }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return out.distinctBy { it.first }
    }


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
                // Clickable only: PlayFy's cards hold a focusable (not clickable) league label
                if (c.isClickable || hasClickableChild(c, depth + 1)) return true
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

    // YouCine's channel list: com.live.ui.activity.LiveStreamListActivity (a list of channel names)
    private fun isYouCineLiveScreen(root: AccessibilityNodeInfo, screen: String?): Boolean =
        screen?.substringAfterLast('.')?.lowercase()?.contains("livestreamlist") == true

    /**
     * YouCine's player (a channel playing): its overlay shows the download speed ("366KB/S") and there is no HOME
     * tab. Read from the screen itself: the activity name the helper last saw is not always up to date.
     */
    fun isYouCinePlayer(root: AccessibilityNodeInfo): Boolean {
        var speed = false
        var home = false
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 12 || (speed && home)) return
            val t = n.text?.toString()?.trim()
            if (t != null) {
                if (Regex("""^\d+(\.\d+)?\s?[KM]B/S$""", RegexOption.IGNORE_CASE).matches(t)) speed = true
                if (t == "HOME") home = true
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return speed && !home
    }

    /** YouCine's player channel list (OK while a channel plays): items "35  NAT GEO WILD" -> (35, "NAT GEO WILD"). */
    fun numberedChannels(root: AccessibilityNodeInfo): List<Pair<Int, String>> =
        items(root).mapNotNull { t ->
            val m = Regex("""^(\d+)\s+(.+)$""").find(t.first().trim()) ?: return@mapNotNull null
            m.groupValues[1].toInt() to m.groupValues[2].trim()
        }

    /** YouCine channels: short single-name items (a channel name, maybe with a programme line). */
    private fun readChannels(root: AccessibilityNodeInfo): List<Pair<String, String?>> =
        items(root).mapNotNull { t ->
            val name = t.first()
            if (name.length !in 2..40) null else name to t.drop(1).joinToString(" · ").ifEmpty { null }
        }.distinctBy { it.first }
}

package app.tvhome.launcher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Party requests: guests scan the QR code on the DJ screen (or open http://<TV>:8765/party), search for a song and
 * request it, or vote for one already asked for. The AI DJ plays the most-voted request next (oldest first on a tie),
 * fitting it in like any other song (a cut when its tempo is out of reach), and the voice says who asked for it. A
 * guest has at most two requests waiting, so one phone can't fill the list.
 */
internal object Party {
    private const val TAG = "TvDj"
    private const val PER_GUEST = 2

    class Req(val track: DjSet.Track, val by: String, val guest: String, val at: Long) {
        val votes = LinkedHashSet<String>().apply { add(guest) }
    }

    private val waiting = ArrayList<Req>()
    private val played = ArrayDeque<Req>()            // the last few requests played, with who asked

    // kept in prefs, so an update or restart of the launcher doesn't lose the guests' requests (Octavia's did)
    @Volatile private var app: Context? = null
    private var loaded = false

    /** Called when the phone remote starts: where the list is kept. */
    @Synchronized
    fun init(ctx: Context) {
        app = ctx.applicationContext
        if (loaded) return
        loaded = true
        val p = ctx.getSharedPreferences("party", Context.MODE_PRIVATE)
        val cutoff = System.currentTimeMillis() - 3 * 3600_000L
        fun read(key: String) = try { org.json.JSONArray(p.getString(key, "[]")) } catch (_: Exception) { org.json.JSONArray() }
        fun req(o: JSONObject) = Req(DjSet.Track(o.getString("u"), o.optString("t"), o.optString("a")), o.optString("by"), o.optString("g"), o.optLong("at"))
            .also { r -> o.optJSONArray("v")?.let { v -> for (i in 0 until v.length()) r.votes.add(v.getString(i)) } }
        read("waiting").let { a -> for (i in 0 until a.length()) req(a.getJSONObject(i)).takeIf { it.at > cutoff }?.let { waiting.add(it) } }
        read("played").let { a -> for (i in 0 until a.length()) req(a.getJSONObject(i)).takeIf { it.at > cutoff }?.let { played.addLast(it) } }
        if (waiting.isNotEmpty()) Log.i(TAG, "party: ${waiting.size} requests still waiting")
    }

    private fun save() {
        val a = app ?: return
        fun j(r: Req) = JSONObject().put("u", r.track.uri).put("t", r.track.title).put("a", r.track.artist).put("by", r.by)
            .put("g", r.guest).put("at", r.at).put("v", JSONArray(r.votes.toList()))
        a.getSharedPreferences("party", Context.MODE_PRIVATE).edit()
            .putString("waiting", JSONArray(waiting.map { j(it) }).toString())
            .putString("played", JSONArray(played.map { j(it) }).toString()).apply()
    }

    private fun clean(name: String) = name.trim().replace(Regex("[^\\p{L}0-9 '.-]"), "").take(24)

    @Synchronized
    fun request(t: DjSet.Track, by: String, guest: String): String {
        if (waiting.any { it.track.uri == t.uri }) return vote(t.uri, guest)
        if (played.any { it.track.uri == t.uri }) return "That one has just played"
        if (waiting.count { it.guest == guest } >= PER_GUEST) return "You have $PER_GUEST requests waiting: vote for others meanwhile"
        val name = clean(by).ifEmpty { "a guest" }
        waiting.add(Req(t, name, guest, System.currentTimeMillis())); save()
        Log.i(TAG, "party: ${t.title} requested by $name")
        return "Requested"
    }

    @Synchronized
    fun vote(uri: String, guest: String): String {
        val r = waiting.firstOrNull { it.track.uri == uri } ?: return "Not in the list any more"
        return if (r.votes.add(guest)) { save(); "Voted" } else "You've voted for it"
    }

    private fun order() = waiting.sortedWith(compareByDescending<Req> { it.votes.size }.thenBy { it.at })

    /** The request the DJ plays next, if any (it stays in the list until it starts). */
    @Synchronized
    fun top(): DjSet.Track? = order().firstOrNull()?.track

    /** A song starting: if it was a request, it leaves the list; returns who asked for it. */
    @Synchronized
    fun started(uri: String): String? {
        val r = waiting.firstOrNull { it.track.uri == uri } ?: return null
        waiting.remove(r)
        played.addLast(r); while (played.size > 10) played.removeFirst()
        save()
        return r.by
    }

    /** Who asked for a song (waiting or just started), for the voice. */
    @Synchronized
    fun requestedBy(uri: String): String? = (waiting + played).lastOrNull { it.track.uri == uri }?.by

    @Synchronized
    fun clear() { waiting.clear(); save() }

    @Synchronized
    fun state(guest: String): JSONObject = JSONObject()
        .put("dj", DjSet.running)
        .put("now", DjSet.current?.let { JSONObject().put("t", it.title).put("a", it.artist).put("by", requestedBy(it.uri) ?: "") })
        .put("queue", JSONArray(order().map { r ->
            JSONObject().put("u", r.track.uri).put("t", r.track.title).put("a", r.track.artist).put("by", r.by)
                .put("votes", r.votes.size).put("mine", guest in r.votes)
        }))
        .put("played", JSONArray(played.reversed().take(5).map { JSONObject().put("t", it.track.title).put("a", it.track.artist).put("by", it.by) }))

    /** The party page's address on the home network (for the QR code), or null with no Wi-Fi address. */
    fun url(): String? = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
            ?.let { "http://${it.hostAddress}:${PhoneRemote.PORT}/party" }
    } catch (_: Exception) { null }
}

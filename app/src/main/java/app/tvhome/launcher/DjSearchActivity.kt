package app.tvhome.launcher

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * AI DJ > Start from a song: songs you started sets from before (most recent first), your playlists' songs (typing
 * filters both) and, after a short pause in typing, any song on Spotify. Choosing one starts a set that grows from it
 * (DjSet.startFrom) and puts it at the top of the recent ones (last 20, prefs "dj_recent").
 */
class DjSearchActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var recent: List<DjSet.Track> = emptyList()
    private var local: List<DjSet.Track> = emptyList()
    private var remote: List<DjSet.Track> = emptyList()
    private var shown: List<DjSet.Track> = emptyList()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var hint: TextView
    private var query = ""
    private var searchSeq = 0
    private var remoteFailed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        recent = loadRecent()
        local = DjSet.tracksFrom(this, Playlists.ids(this)).distinctBy { it.uri }.sortedBy { it.title.lowercase() }
        val title = TextView(this).apply {
            text = "AI DJ · start from a song"; setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); letterSpacing = 0.1f
        }
        val field = EditText(this).apply {
            hint = "Type a song or artist"; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        }
        hint = TextView(this).apply {
            setTextColor(Color.parseColor("#6E7684")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            text = "Your playlists · ${local.size} songs"
        }
        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList()) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.parseColor("#D1D5DB")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                }
        }
        val list = ListView(this).apply {
            this.adapter = this@DjSearchActivity.adapter
            onItemClickListener = AdapterView.OnItemClickListener { _, _, i, _ -> choose(shown.getOrNull(i)) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0D1015"))
            setPadding(dp(64), dp(40), dp(64), dp(24))
            addView(title); addView(field); addView(hint)
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                remote = emptyList(); remoteFailed = false
                render()
                val seq = ++searchSeq
                // Spotify search once typing pauses
                if (query.length >= 2) main.postDelayed({ if (seq == searchSeq) searchSpotify(query, seq) }, 700)
            }
        })
        render()
    }

    private fun render() {
        val q = query.lowercase()
        fun matches(t: DjSet.Track) = q.isEmpty() || t.title.lowercase().contains(q) || t.artist.lowercase().contains(q)
        val before = recent.filter { matches(it) }
        val mine = local.filter { matches(it) && before.none { r -> r.uri == it.uri } }
        val more = remote.filter { r -> mine.none { it.uri == r.uri } && before.none { it.uri == r.uri } }
        shown = before + mine + more
        adapter.clear()
        adapter.addAll(before.map { "◷ ${it.title}  —  ${it.artist}" } + mine.map { "${it.title}  —  ${it.artist}" } +
            more.map { "♪ ${it.title}  —  ${it.artist}" })
        hint.text = when {
            q.isEmpty() -> (if (recent.isNotEmpty()) "◷ Recent · " else "") + "Your playlists · ${local.size} songs · type to search Spotify too"
            remote.isEmpty() && !remoteFailed -> "Your playlists: ${mine.size} · searching Spotify…"
            remoteFailed -> "Your playlists: ${mine.size} · Spotify search failed (check the internet)"
            else -> "Your playlists: ${mine.size} · Spotify (♪): ${more.size}"
        }
    }

    private fun searchSpotify(q: String, seq: Int) {
        val app = applicationContext
        Thread {
            val found = SpotifyApi.searchTracks(app, q, 20).map { DjSet.Track(it.uri, it.title, it.artist) }
            val failed = !SpotifyApi.lastSearchOk
            main.post { if (seq == searchSeq) { remote = found; remoteFailed = failed; render() } }
        }.start()
    }

    private fun recentPrefs() = getSharedPreferences("dj_recent", MODE_PRIVATE)

    private fun loadRecent(): List<DjSet.Track> = try {
        val arr = org.json.JSONArray(recentPrefs().getString("songs", "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { DjSet.Track(it.getString("u"), it.getString("t"), it.optString("a")) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun saveRecent(t: DjSet.Track) {
        val list = (listOf(t) + loadRecent().filter { it.uri != t.uri }).take(20)
        val arr = org.json.JSONArray()
        list.forEach { arr.put(org.json.JSONObject().put("u", it.uri).put("t", it.title).put("a", it.artist)) }
        recentPrefs().edit().putString("songs", arr.toString()).apply()
    }

    private fun choose(t: DjSet.Track?) {
        t ?: return
        if (DjSet.running) {
            Toast.makeText(this, "Stop the DJ set first (Menu > AI DJ)", Toast.LENGTH_SHORT).show()
            return
        }
        saveRecent(t)
        DjSet.startFrom(this, t)
        Toast.makeText(this, "AI DJ: starting from ${t.title}", Toast.LENGTH_SHORT).show()
        finish()
    }
}

package app.tvhome.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sound and AI DJ remote for your phone: open http://<TV's address>:8765 on the home Wi-Fi (or add it to the
 * phone's home screen). Volume -/+ and mute press the TV's own volume keys (so the home theatre follows, as with the
 * remote); then the launcher's sound settings (output, presets, Custom equalizer, night mode, levelling, bass boost)
 * and everything in Menu > AI DJ: what's playing, mix now / different next song / stop, start a set from a
 * playlist or from one song (recent songs, your playlists and a Spotify search), and genres. Started with the
 * accessibility helper; only reachable on the home network.
 */
internal object PhoneRemote {
    private const val TAG = "TvRemote"
    const val PORT = 8765
    @Volatile private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())

    // Volume as the TV last reported it. With the sound on the home theatre (ARC) the level lives there; the TV's
    // volume service (VnAudioService.broadcastArcVolume) passes each report on as a VOLUME_CHANGED broadcast.
    @Volatile private var volume = -1
    @Volatile private var muted = false
    private var listening = false

    private fun listenForVolume(app: Context) {
        if (listening) return
        listening = true
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                val stream = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (i.hasExtra("android.media.EXTRA_STREAM_VOLUME_MUTED")) muted = i.getBooleanExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", false)
                Log.i(TAG, "volume broadcast ${i.action} stream=$stream value=$v extras=${i.extras?.keySet()}")
                if (v >= 0 && (stream == 3 || stream == -1)) { volume = v; if (i.action == android.media.AudioManager.VOLUME_CHANGED_ACTION && v > 0) muted = false }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction("android.media.VOLUME_CHANGED_ACTION"); addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        }
        app.registerReceiver(r, f)
    }

    fun start(ctx: Context) {
        listenForVolume(ctx.applicationContext)
        if (server != null) return
        val app = ctx.applicationContext
        Thread {
            try {
                val s = ServerSocket(PORT)
                server = s
                Log.i(TAG, "phone remote on port $PORT")
                while (true) {
                    val c = s.accept()
                    Thread { try { handle(app, c) } catch (e: Exception) { Log.w(TAG, "request: $e") } finally { try { c.close() } catch (_: Exception) {} } }.start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "server: $e")
                server = null
            }
        }.start()
    }

    private fun handle(app: Context, c: Socket) {
        c.soTimeout = 10000
        val r = BufferedReader(InputStreamReader(c.getInputStream()))
        val first = r.readLine() ?: return
        while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
        val target = first.split(" ").getOrNull(1) ?: "/"
        val path = target.substringBefore("?")
        val q = target.substringAfter("?", "").split("&").filter { it.contains("=") }
            .associate { it.substringBefore("=") to java.net.URLDecoder.decode(it.substringAfter("="), "UTF-8") }
        val (type, body) = when (path) {
            "/api/state" -> "application/json" to state(app).toString()
            "/api/do" -> { act(app, q); "application/json" to """{"ok":true}""" }
            "/api/dj" -> "application/json" to djState(app).toString()
            "/api/dj/do" -> { djAct(app, q); "application/json" to """{"ok":true}""" }
            "/api/search" -> "application/json" to search(app, q["q"] ?: "").toString()
            "/api/decks" -> "application/json" to decks().toString()
            "/manifest.json" -> "application/json" to MANIFEST
            else -> "text/html; charset=utf-8" to PAGE
        }
        val bytes = body.toByteArray()
        val out = c.getOutputStream()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(bytes)
        out.flush()
    }

    /** Runs on the main thread (sound settings show toasts on the TV) and waits for it, up to 3 s. */
    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        main.post { try { block() } finally { done.countDown() } }
        done.await(3, TimeUnit.SECONDS)
    }

    private fun act(app: Context, q: Map<String, String>) {
        val i = q["i"]?.toIntOrNull() ?: 0
        when (q["a"]) {
            "volup" -> TvSystem.pressKeys(app, List(i.coerceIn(1, 10)) { "KEYCODE_VOLUME_UP" })
            "voldown" -> TvSystem.pressKeys(app, List(i.coerceIn(1, 10)) { "KEYCODE_VOLUME_DOWN" })
            "mute" -> TvSystem.pressKeys(app, listOf("KEYCODE_VOLUME_MUTE"))
            "preset" -> onMain { SoundPresets.select(app, i.coerceIn(0, SoundPresets.CUSTOM), toast = true) }
            "night" -> onMain { if (SoundPresets.nightMode(app) != (q["on"] == "1")) SoundPresets.toggleNight(app, toast = true) }
            "level" -> onMain { if (SoundPresets.levelling(app) != (q["on"] == "1")) SoundPresets.toggleLevelling(app) }
            "bass" -> onMain { SoundPresets.setBass(app, i) }
            "eq" -> onMain { SoundPresets.setCustomBand(app, i.coerceIn(0, 4), ((q["v"]?.toIntOrNull() ?: 0) * 100).coerceIn(-1200, 1200)) }
            "eqreset" -> onMain { SoundPresets.resetCustom(app) }
            "output" -> TvSystem.setSoundOnHomeTheatre(app, q["to"] == "arc") {}
        }
    }

    private fun state(app: Context): JSONObject {
        var arc: Boolean? = null
        val got = CountDownLatch(1)
        TvSystem.soundOnHomeTheatre(app) { arc = it; got.countDown() }
        got.await(3, TimeUnit.SECONDS)
        return JSONObject()
            .put("presets", JSONArray(SoundPresets.names)).put("preset", SoundPresets.current(app))
            .put("bands", JSONArray(SoundPresets.bandLabels))
            .put("custom", JSONArray(SoundPresets.customLevels(app).map { it / 100 }))
            .put("night", SoundPresets.nightMode(app)).put("level", SoundPresets.levelling(app))
            .put("bassNames", JSONArray(SoundPresets.bassNames)).put("bass", SoundPresets.bassLevel(app))
            .put("output", when (arc) { true -> "arc"; false -> "tv"; else -> "" })
            .put("dj", if (DjSet.running) DjSet.status else "")
            .put("volume", volume).put("muted", muted)
    }

    /** The two decks as the DJ screensaver draws them (DjScreenView), for the phone's Decks panel. */
    private fun decks(): JSONObject {
        fun deck(t: String?, a: String?, bpm: Double?, pos: Long, dur: Long, playing: Boolean, gain: Float) = JSONObject()
            .put("t", t ?: "").put("a", a ?: "").put("bpm", bpm ?: 0.0).put("pos", pos).put("dur", dur)
            .put("playing", playing).put("gain", gain.toDouble())
        val o = JSONObject().put("dj", DjSet.running).put("next", DjSet.next?.title ?: "")
        if (DjSet.running) {
            val (a, b, xf) = DjSet.decksForScreen()
            o.put("decks", JSONArray(listOf(a, b).map { deck(it.title, it.artist, it.bpm, it.progressMs, it.durationMs, it.playing, it.gain) }))
            o.put("xf", xf.toDouble())
        } else {
            val np = MusicWatcher.latest
            o.put("decks", JSONArray(listOf(
                deck(np?.title, np?.artist, null, 0, 0, np?.playing == true, 1f),
                deck(null, null, null, 0, 0, false, 0f)
            )))
            o.put("xf", 0.0)
        }
        return o
    }

    // ---------------- AI DJ ----------------

    private fun track(t: DjSet.Track) = JSONObject().put("u", t.uri).put("t", t.title).put("a", t.artist)

    private fun djState(app: Context): JSONObject {
        val chosen = DjMusic.chosenGenres(app)
        return JSONObject()
            .put("running", DjSet.running).put("status", DjSet.status)
            .put("msg", if (System.currentTimeMillis() - DjSet.lastMessageAt < 90_000) DjSet.lastMessage else "")
            .put("now", DjSet.current?.let { track(it) }).put("next", DjSet.next?.let { track(it) })
            .put("playlists", JSONArray(Playlists.ids(app).map { id ->
                val pl = Playlists.cached(app, id)
                JSONObject().put("id", id).put("name", pl?.name ?: "Playlist").put("count", pl?.songs?.size ?: 0)
            }))
            .put("genres", JSONArray(DjMusic.genres.map { (id, name) -> JSONObject().put("id", id).put("name", name).put("on", id in chosen) }))
            .put("auto", chosen.isEmpty())
            .put("recent", JSONArray(DjRecent.load(app).map { track(it) }))
    }

    /** Your playlists' songs matching the words, and up to 20 from Spotify. */
    private fun search(app: Context, query: String): JSONObject {
        val ql = query.trim().lowercase()
        val local = if (ql.isEmpty()) emptyList() else DjSet.tracksFrom(app, Playlists.ids(app)).distinctBy { it.uri }
            .filter { it.title.lowercase().contains(ql) || it.artist.lowercase().contains(ql) }.take(30)
        val spotify = if (ql.length < 2) emptyList() else SpotifyApi.searchTracks(app, query.trim(), 20)
            .filter { s -> local.none { it.uri == s.uri } }.map { DjSet.Track(it.uri, it.title, it.artist) }
        return JSONObject().put("local", JSONArray(local.map { track(it) })).put("spotify", JSONArray(spotify.map { track(it) }))
            .put("spotifyOk", SpotifyApi.lastSearchOk)
    }

    /** Song lists of the chosen playlists, loading any not fetched yet (up to 15 s). */
    private fun loaded(app: Context, ids: List<String>): List<DjSet.Track> {
        val missing = ids.filter { Playlists.cached(app, it) == null }
        if (missing.isNotEmpty()) {
            val done = CountDownLatch(missing.size)
            missing.forEach { id -> main.post { Playlists.load(app, id) { done.countDown() } } }
            done.await(15, TimeUnit.SECONDS)
        }
        return DjSet.tracksFrom(app, ids)
    }

    private fun djAct(app: Context, q: Map<String, String>) {
        when (q["a"]) {
            "mixnow" -> DjSet.mixNow()
            "skipnext" -> DjSet.skipNext()
            "stop" -> onMain { DjSet.stop() }
            "playlist" -> if (!DjSet.running) {
                val ids = Playlists.ids(app)
                val which = if (q["id"] == "all") ids else ids.filter { it == q["id"] }
                val tracks = loaded(app, which)
                val name = if (q["id"] == "all") "all playlists" else Playlists.cached(app, which.firstOrNull() ?: "")?.name ?: "your playlist"
                if (tracks.size >= 2) onMain { DjSet.start(app, name, tracks, app.packageName) }
            }
            "song" -> if (!DjSet.running) {
                val t = DjSet.Track(q["u"] ?: return, q["t"] ?: "", q["ar"] ?: "")
                DjRecent.add(app, t)
                onMain { DjSet.startFrom(app, t) }
            }
            "genre" -> {
                val id = q["id"]?.toLongOrNull() ?: return
                val set = DjMusic.chosenGenres(app).toMutableSet()
                if (q["on"] == "1") set.add(id) else set.remove(id)
                DjMusic.setGenres(app, set)
            }
            "genreauto" -> DjMusic.setGenres(app, emptySet())
        }
    }

    private const val MANIFEST = """{"name":"Bizzfy TV remote","short_name":"TV remote","start_url":"/","display":"standalone","background_color":"#0D1015","theme_color":"#0D1015"}"""

    private val PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="theme-color" content="#0D1015"><meta name="apple-mobile-web-app-capable" content="yes">
<link rel="manifest" href="/manifest.json"><title>TV remote</title>
<style>
:root{--bg:#0D1015;--card:#161A21;--line:#232833;--text:#D1D5DB;--dim:#7B8494;--acc:#3E8E7E}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;background:var(--bg);color:var(--text);font:16px system-ui,sans-serif;padding:16px 16px 40px}
h1{font-size:13px;letter-spacing:.3em;color:var(--dim);font-weight:500;margin:4px 0 14px}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:14px;margin-bottom:14px}
.lbl{font-size:12px;letter-spacing:.15em;color:var(--dim);margin-bottom:10px;text-transform:uppercase}
.row{display:flex;gap:10px;flex-wrap:wrap}
button{flex:1;min-width:64px;background:#1E242D;color:var(--text);border:1px solid var(--line);border-radius:12px;padding:14px 10px;font-size:16px}
button.on{background:var(--acc);border-color:var(--acc);color:#fff}
button:active{transform:scale(.97)}
/* every text stays inside its box: long names wrap (even mid-word), nothing scrolls sideways */
html,body{overflow-x:hidden;max-width:100%}
button,.card,.np,.np *,#banner,.song div,.song small,.sub,.lbl,#dj{min-width:0;max-width:100%;white-space:normal;overflow-wrap:anywhere;word-break:break-word;line-height:1.3}
.row>button{flex:1 1 0;min-width:84px}
.card{overflow:hidden}
.vol button{font-size:30px;padding:18px 0}
.band{display:flex;align-items:center;gap:10px;margin:8px 0}
.band span{width:64px;color:var(--dim);font-size:14px}.band b{width:56px;text-align:center}
.band button{flex:0 0 52px;padding:10px 0;font-size:20px}
#dj{color:var(--dim);font-size:13px;margin:-6px 0 12px}
.song{display:block;width:100%;text-align:left;margin:6px 0;padding:12px}
.song small{display:block;color:var(--dim);font-size:13px;margin-top:2px}
input{width:100%;background:#1E242D;color:var(--text);border:1px solid var(--line);border-radius:12px;padding:14px;font-size:16px}
.np{font-size:15px;margin:4px 0}.np b{display:block;font-size:17px;color:#fff}
#banner{display:none;background:#12312B;border:1px solid var(--acc);color:#CFEFE7;border-radius:12px;padding:12px;margin-bottom:12px;font-size:15px}
.sub{font-size:12px;letter-spacing:.12em;color:var(--dim);margin:14px 0 4px;text-transform:uppercase}
</style></head><body>
<h1>BIZZFY TV · REMOTE</h1><div id="dj"></div>
<div class="row" style="margin-bottom:14px"><button id="decksBtn" onclick="toggleDecks()">Show decks</button></div>
<div class="card" id="decksCard" style="display:none;background:#000;padding:10px 6px"><canvas id="decks" style="width:100%;display:block"></canvas></div>
<div class="card"><div class="lbl">AI DJ</div><div id="banner"></div><div id="djbox"></div></div>
<div class="card vol"><div class="lbl">Volume</div>
<div id="vollevel" style="font-size:44px;font-weight:700;text-align:center;margin:-4px 0 10px">—</div><div class="row">
<button onclick="go('voldown',{i:1})">−</button><button onclick="go('mute')" style="font-size:16px">Mute</button><button onclick="go('volup',{i:1})">+</button></div>
<div class="row" style="margin-top:10px"><button onclick="go('voldown',{i:5})" style="font-size:16px">−5</button><button onclick="go('volup',{i:5})" style="font-size:16px">+5</button></div></div>
<div class="card"><div class="lbl">Output</div><div class="row" id="out"></div></div>
<div class="card"><div class="lbl">Sound preset</div><div class="row" id="presets"></div></div>
<div class="card"><div class="lbl">Equalizer (Custom)</div><div id="eq"></div><div class="row" style="margin-top:8px"><button onclick="go('eqreset')">Reset to flat</button></div></div>
<div class="card"><div class="lbl">Night mode · Levelling</div><div class="row" id="dyn"></div></div>
<div class="card"><div class="lbl">Bass boost</div><div class="row" id="bass"></div></div>
<script>
let S=null;
function q(o){return Object.entries(o||{}).map(([k,v])=>k+'='+encodeURIComponent(v)).join('&')}
async function go(a,o){await fetch('/api/do?a='+a+'&'+q(o));setTimeout(load,350);setTimeout(load,1200)}
function b(label,on,fn){const x=document.createElement('button');x.textContent=label;if(on)x.className='on';x.onclick=fn;return x}
function fill(id,items){const e=document.getElementById(id);e.innerHTML='';items.forEach(i=>e.appendChild(i))}
async function load(){try{S=await (await fetch('/api/state')).json()}catch(e){return}
document.getElementById('vollevel').textContent=S.volume>=0?(S.muted?S.volume+' · muted':S.volume):'—';

fill('out',[b('TV speakers',S.output=='tv',()=>go('output',{to:'tv'})),b('Home theatre',S.output=='arc',()=>go('output',{to:'arc'}))]);
fill('presets',S.presets.map((n,i)=>b(n,i==S.preset,()=>go('preset',{i}))));
const eq=document.getElementById('eq');eq.innerHTML='';
S.bands.forEach((n,i)=>{const r=document.createElement('div');r.className='band';const v=S.custom[i];
r.innerHTML='<span>'+n+'</span>';const m=b('−',0,()=>go('eq',{i,v:Math.max(-12,v-1)}));const val=document.createElement('b');val.textContent=(v>0?'+':'')+v+' dB';
const p=b('+',0,()=>go('eq',{i,v:Math.min(12,v+1)}));r.append(m,val,p);eq.appendChild(r)});
fill('dyn',[b('Night mode',S.night,()=>go('night',{on:S.night?0:1})),b('Levelling',S.level,()=>go('level',{on:S.level?0:1}))]);
fill('bass',S.bassNames.map((n,i)=>b(n,i==S.bass,()=>go('bass',{i}))))}

let D=null,sq='',st=null,R=null,said='',saidAt=0,fastUntil=0;
const say={song:o=>'Starting the AI DJ from "'+o.t+'"… both decks take about a minute to get ready.',
 playlist:o=>'Starting the AI DJ from '+(o.id=='all'?'all your playlists':'that playlist')+'… both decks take about a minute to get ready.',
 mixnow:()=>'Mixing into the next song at the next bar…',skipnext:()=>'Choosing a different next song…',stop:()=>'Stopping the AI DJ… Spotify carries on playing.',
 genre:()=>'Genres updated.',genreauto:()=>'Genres: Auto (stays in the genre that is playing).'};
function banner(){const e=document.getElementById('banner');let t='';
 if(D&&D.msg)t=D.msg;
 if(said&&Date.now()-saidAt<20000)t=said;
 if(D&&D.running&&!D.now&&D.status)t=D.status;
 e.textContent=t;e.style.display=t?'block':'none'}
async function dj(a,o){said=(say[a]||(()=>''))(o||{});saidAt=Date.now();fastUntil=Date.now()+90000;banner();
 await fetch('/api/dj/do?a='+a+'&'+q(o));setTimeout(loadDj,800)}
function song(t,label){const x=document.createElement('button');x.className='song';
const n=document.createElement('div');n.textContent=(label||'')+t.t;const s=document.createElement('small');s.textContent=t.a;x.append(n,s);
x.onclick=()=>{if(confirm('Start the AI DJ from "'+t.t+'"?'))dj('song',{u:t.u,t:t.t,ar:t.a})};return x}
function sub(t){const d=document.createElement('div');d.className='sub';d.textContent=t;return d}
async function loadDj(){try{D=await (await fetch('/api/dj')).json()}catch(e){return}
const box=document.getElementById('djbox');const keep=document.getElementById('sq');const had=keep&&document.activeElement===keep;
box.innerHTML='';
if(D.running){
 const np=document.createElement('div');np.className='np';
 const a=document.createElement('b');a.textContent=D.now?D.now.t:'Starting…';const a2=document.createElement('div');a2.textContent=D.now?D.now.a:'';
 const n=document.createElement('div');n.style.color='var(--dim)';n.style.marginTop='8px';n.textContent='Next: '+(D.next?D.next.t+' — '+D.next.a:'choosing…');
 np.append(a,a2,n);box.appendChild(np);
 const r=document.createElement('div');r.className='row';r.style.marginTop='12px';
 r.append(b('Mix now',0,()=>dj('mixnow')),b('Different next',0,()=>dj('skipnext')),b('Stop DJ',0,()=>{if(confirm('Stop the AI DJ?'))dj('stop')}));box.appendChild(r);
}else{
 box.appendChild(sub('Start from a playlist'));
 const r=document.createElement('div');r.className='row';
 if(D.playlists.length>1)r.appendChild(b('All playlists',0,()=>dj('playlist',{id:'all'})));
 D.playlists.forEach(p=>r.appendChild(b(p.name+(p.count?' ('+p.count+')':''),0,()=>dj('playlist',{id:p.id}))));box.appendChild(r);
 box.appendChild(sub('Start from a song'));
 const i=document.createElement('input');i.id='sq';i.placeholder='Search your playlists and Spotify';i.value=sq;
 i.oninput=()=>{sq=i.value;R=null;renderRes();clearTimeout(st);st=setTimeout(search,600)};box.appendChild(i);
 const res=document.createElement('div');res.id='res';box.appendChild(res);
 if(had){i.focus();i.setSelectionRange(sq.length,sq.length)}
 renderRes();
}
box.appendChild(sub('Genres'));
const g=document.createElement('div');g.className='row';
g.appendChild(b('Auto',D.auto,()=>dj('genreauto')));
D.genres.forEach(x=>g.appendChild(b(x.name,x.on,()=>dj('genre',{id:x.id,on:x.on?0:1}))));box.appendChild(g);banner()}
async function search(){if(!sq.trim()){R=null;renderRes();return}const t=sq;const j=await (await fetch('/api/search?q='+encodeURIComponent(t))).json();if(t===sq){R=j;renderRes()}}
function renderRes(){const res=document.getElementById('res');if(!res)return;res.innerHTML='';
if(!sq.trim()){if(D&&D.recent.length){res.appendChild(sub('Recent'));D.recent.forEach(t=>res.appendChild(song(t,'◷ ')))}return}
const rec=D.recent.filter(t=>(t.t+' '+t.a).toLowerCase().includes(sq.toLowerCase()));
if(rec.length){res.appendChild(sub('Recent'));rec.forEach(t=>res.appendChild(song(t,'◷ ')))}
if(!R){res.appendChild(sub('Searching…'));return}
if(R.local.length){res.appendChild(sub('Your playlists'));R.local.forEach(t=>res.appendChild(song(t)))}
res.appendChild(sub(R.spotifyOk?'Spotify':'Spotify search failed'));R.spotify.forEach(t=>res.appendChild(song(t,'♪ ')))}
// ---- Decks panel: the screensaver's two dials, small, drawn the same way (DjScreenView) ----
let K=null,kAt=0,showDecks=false;
try{showDecks=localStorage.getItem('decks')=='1'}catch(e){}
function toggleDecks(){showDecks=!showDecks;try{localStorage.setItem('decks',showDecks?'1':'0')}catch(e){}decksUi()}
function decksUi(){document.getElementById('decksCard').style.display=showDecks?'block':'none';
 document.getElementById('decksBtn').textContent=showDecks?'Hide decks':'Show decks';if(showDecks)loadDecks()}
async function loadDecks(){if(!showDecks)return;try{K=await (await fetch('/api/decks')).json();kAt=performance.now()}catch(e){}}
function ell(c,t,w){if(c.measureText(t).width<=w)return t;while(t.length&&c.measureText(t+'…').width>w)t=t.slice(0,-1);return t+'…'}
function drawDecks(){requestAnimationFrame(drawDecks);if(!showDecks||!K)return;
 const cv=document.getElementById('decks'),dpr=window.devicePixelRatio||1,W=cv.clientWidth,H=Math.round(W*0.78);
 if(cv.width!=W*dpr||cv.height!=H*dpr){cv.width=W*dpr;cv.height=H*dpr;cv.style.height=H+'px'}
 const c=cv.getContext('2d');c.setTransform(dpr,0,0,dpr,0,0);c.fillStyle='#000';c.fillRect(0,0,W,H);
 const el=performance.now()-kAt,r=W*0.2,cy=r+14,acc=['#3E8E7E','#4F7FA8'];
 K.decks.forEach((d,i)=>{const cx=i?W*0.75:W*0.25,al=(70+185*Math.max(0,Math.min(1,d.gain)))/255;c.globalAlpha=al;
  c.lineCap='round';c.strokeStyle='#30363F';c.lineWidth=2;c.beginPath();c.arc(cx,cy,r,0,7);c.stroke();
  c.strokeStyle='#3A4150';for(let k=0;k<12;k++){const a=k*Math.PI/6,q=k%3==0,inn=q?r*.84:r*.9;c.lineWidth=q?2.5:1.2;
   c.beginPath();c.moveTo(cx+Math.sin(a)*inn,cy-Math.cos(a)*inn);c.lineTo(cx+Math.sin(a)*r*.97,cy-Math.cos(a)*r*.97);c.stroke()}
  const pos=d.playing?d.pos+el:d.pos;
  if(d.dur>0){const a=2*Math.PI*Math.min(1,pos/d.dur);c.strokeStyle='#5B6472';c.lineWidth=5;c.beginPath();c.moveTo(cx,cy);
   c.lineTo(cx+Math.sin(a)*r*.62,cy-Math.cos(a)*r*.62);c.stroke()}
  if(d.playing){const per=d.bpm>0?240000/d.bpm:1800,a=2*Math.PI*((performance.now()%per)/per);c.strokeStyle=acc[i];c.lineWidth=1.3;
   c.beginPath();c.moveTo(cx-Math.sin(a)*r*.12,cy+Math.cos(a)*r*.12);c.lineTo(cx+Math.sin(a)*r*.88,cy-Math.cos(a)*r*.88);c.stroke()}
  const hub=r*.24;c.fillStyle='#000';c.beginPath();c.arc(cx,cy,hub,0,7);c.fill();c.strokeStyle='#30363F';c.lineWidth=1.5;c.stroke();
  c.textAlign='center';c.fillStyle='#8B95A5';c.font='bold '+Math.round(r*.2)+'px system-ui';c.fillText(d.bpm>0?Math.round(d.bpm):'—',cx,cy+r*.06);
  c.fillStyle='#5B6472';c.font=Math.round(r*.09)+'px system-ui';c.fillText('BPM',cx,cy+r*.18);
  const tw=W*0.46;let y=cy+r+22;c.fillStyle='#8B95A5';c.font='bold 14px system-ui';
  c.fillText(ell(c,d.t||(d.playing||d.dur>0?'Unknown song':(i?'—':'Nothing playing')),tw),cx,y);
  y+=18;c.fillStyle='#6B7280';c.font='12px system-ui';c.fillText(ell(c,d.a||'',tw),cx,y);
  if(d.dur>0){y+=17;const left=Math.max(0,Math.round((d.dur-pos)/1000));c.fillStyle='#5B6472';c.fillText('-'+Math.floor(left/60)+':'+String(left%60).padStart(2,'0'),cx,y)}
 });
 c.globalAlpha=1;const x0=W*0.46,x1=W*0.54;c.strokeStyle='#262B33';c.lineWidth=2;c.beginPath();c.moveTo(x0,cy);c.lineTo(x1,cy);c.stroke();
 c.fillStyle='#6B7280';c.beginPath();c.arc(x0+(x1-x0)*K.xf,cy,3.5,0,7);c.fill();
 c.textAlign='center';c.fillStyle='#4B5563';c.font='11px system-ui';
 c.fillText(ell(c,K.dj?(K.next?'NEXT · '+K.next:''):'AI DJ IS OFF',W*0.9),W/2,H-6)}
decksUi();setInterval(loadDecks,1500);requestAnimationFrame(drawDecks);
load();loadDj();setInterval(load,4000);
// every 5 s (every 2 s for a while after you tap something), unless you're typing a search
let tick=0;setInterval(()=>{tick++;const i=document.getElementById('sq');if((i&&document.activeElement===i)||sq)return;
 if(Date.now()<fastUntil||tick%5==0)loadDj()},1000);
</script></body></html>"""
}

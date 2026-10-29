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
 * Sound remote for your phone: open http://<TV's address>:8765 on the home Wi-Fi (or add it to the phone's home
 * screen). Volume -/+ and mute press the TV's own volume keys (so the home theatre follows, as with the remote);
 * the rest are the launcher's sound settings: output (TV speakers / home theatre), presets, the Custom equalizer,
 * night mode, volume levelling and bass boost. Started with the accessibility helper; only reachable on the home
 * network.
 */
internal object PhoneRemote {
    private const val TAG = "TvRemote"
    const val PORT = 8765
    @Volatile private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())

    fun start(ctx: Context) {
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
    }

    private const val MANIFEST = """{"name":"Bizzfy TV sound","short_name":"TV sound","start_url":"/","display":"standalone","background_color":"#0D1015","theme_color":"#0D1015"}"""

    private val PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="theme-color" content="#0D1015"><meta name="apple-mobile-web-app-capable" content="yes">
<link rel="manifest" href="/manifest.json"><title>TV sound</title>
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
.vol button{font-size:30px;padding:18px 0}
.band{display:flex;align-items:center;gap:10px;margin:8px 0}
.band span{width:64px;color:var(--dim);font-size:14px}.band b{width:56px;text-align:center}
.band button{flex:0 0 52px;padding:10px 0;font-size:20px}
#dj{color:var(--dim);font-size:13px;margin:-6px 0 12px}
</style></head><body>
<h1>BIZZFY TV · SOUND</h1><div id="dj"></div>
<div class="card vol"><div class="lbl">Volume</div><div class="row">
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
async function go(a,o){await fetch('/api/do?a='+a+'&'+q(o));setTimeout(load,350)}
function b(label,on,fn){const x=document.createElement('button');x.textContent=label;if(on)x.className='on';x.onclick=fn;return x}
function fill(id,items){const e=document.getElementById(id);e.innerHTML='';items.forEach(i=>e.appendChild(i))}
async function load(){try{S=await (await fetch('/api/state')).json()}catch(e){return}
document.getElementById('dj').textContent=S.dj?('AI DJ · '+S.dj):'';
fill('out',[b('TV speakers',S.output=='tv',()=>go('output',{to:'tv'})),b('Home theatre',S.output=='arc',()=>go('output',{to:'arc'}))]);
fill('presets',S.presets.map((n,i)=>b(n,i==S.preset,()=>go('preset',{i}))));
const eq=document.getElementById('eq');eq.innerHTML='';
S.bands.forEach((n,i)=>{const r=document.createElement('div');r.className='band';const v=S.custom[i];
r.innerHTML='<span>'+n+'</span>';const m=b('−',0,()=>go('eq',{i,v:Math.max(-12,v-1)}));const val=document.createElement('b');val.textContent=(v>0?'+':'')+v+' dB';
const p=b('+',0,()=>go('eq',{i,v:Math.min(12,v+1)}));r.append(m,val,p);eq.appendChild(r)});
fill('dyn',[b('Night mode',S.night,()=>go('night',{on:S.night?0:1})),b('Levelling',S.level,()=>go('level',{on:S.level?0:1}))]);
fill('bass',S.bassNames.map((n,i)=>b(n,i==S.bass,()=>go('bass',{i}))))}
load();setInterval(load,4000);
</script></body></html>"""
}

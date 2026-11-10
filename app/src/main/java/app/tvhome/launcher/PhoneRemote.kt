package app.tvhome.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone remote: open http://<TV's address>:8765 on the home Wi-Fi (or add it to the phone's home screen), so the
 * TV is never controlled blindly. The page (assets/remote.html) shows a live picture of the TV screen with the remote's
 * keys (they go through the accessibility helper, so Menu opens the launcher's Menu as on the remote), what's
 * playing with its controls, the volume (the level the home theatre reports) with -/+ and mute, the AI DJ's decks
 * and everything in Menu > AI DJ, the sound settings, and the apps to open. Started with the accessibility helper;
 * only reachable on the home network.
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
            override fun onReceive(c: Context, i: Intent) {
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                val stream = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (i.hasExtra("android.media.EXTRA_STREAM_VOLUME_MUTED")) muted = i.getBooleanExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", false)
                Log.i(TAG, "volume broadcast ${i.action} stream=$stream value=$v extras=${i.extras?.keySet()}")
                if (v >= 0 && (stream == 3 || stream == -1)) { volume = v; if (i.action == "android.media.VOLUME_CHANGED_ACTION" && v > 0) muted = false }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction("android.media.VOLUME_CHANGED_ACTION"); addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        }
        app.registerReceiver(r, f)
    }

    fun start(ctx: Context) {
        listenForVolume(ctx.applicationContext)
        Party.init(ctx)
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

    private fun json(o: Any) = "application/json" to o.toString().toByteArray()

    /**
     * The AI DJ's mix as a live stream (GET /live.aac) for listening on the phone, at home or from anywhere over
     * Tailscale: the engine hands over its finished output (voice drops included) as PCM on 127.0.0.1:8766; it's
     * encoded here to 128 kbps AAC (MediaCodec) and sent as ADTS frames, which phones play like an internet radio.
     */
    private fun streamLive(c: Socket) {
        c.soTimeout = 0
        val out = c.getOutputStream()
        val pcm = MixTap.subscribe()
        if (!MixTap.waitConnected(3000)) {
            MixTap.unsubscribe(pcm)
            val msg = "The AI DJ isn't playing".toByteArray()
            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(msg); return
        }
        out.write("HTTP/1.1 200 OK\r\nContent-Type: audio/aac\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        val fmt = android.media.MediaFormat.createAudioFormat(android.media.MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
            setInteger(android.media.MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(android.media.MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        Log.i(TAG, "live stream: listener connected")
        val info = android.media.MediaCodec.BufferInfo()
        var pts = 0L
        try {
            while (true) {
                val buf = MixTap.take(pcm, 30_000) ?: break
                var off = 0
                while (off < buf.size) {
                    val i = enc.dequeueInputBuffer(20_000)
                    if (i < 0) continue
                    val ib = enc.getInputBuffer(i)!!
                    ib.clear()
                    val len = minOf(ib.remaining() / 4 * 4, buf.size - off)
                    ib.put(buf, off, len)
                    enc.queueInputBuffer(i, 0, len, pts, 0)
                    pts += len / 4 * 1_000_000L / 48000
                    off += len
                }
                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    if (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val ob = enc.getOutputBuffer(o)!!
                        val frame = ByteArray(info.size)
                        ob.position(info.offset); ob.get(frame)
                        out.write(adts(frame.size)); out.write(frame)
                    }
                    enc.releaseOutputBuffer(o, false)
                }
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { enc.stop(); enc.release() } catch (_: Exception) {}
            MixTap.unsubscribe(pcm)
            Log.i(TAG, "live stream: listener gone")
        }
    }

    /** The 7-byte ADTS header in front of each AAC frame (AAC LC, 48 kHz, stereo). */
    private fun adts(len: Int): ByteArray {
        val full = len + 7
        return byteArrayOf(0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (3 shl 2)).toByte(), ((2 shl 6) or (full shr 11)).toByte(),
            ((full shr 3) and 0xFF).toByte(), (((full and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte())
    }

    private fun handle(app: Context, c: Socket) {
        c.soTimeout = 15000
        val r = BufferedReader(InputStreamReader(c.getInputStream()))
        val first = r.readLine() ?: return
        while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
        val target = first.split(" ").getOrNull(1) ?: "/"
        val path = target.substringBefore("?")
        if (path == "/live.aac") return streamLive(c)
        // the same mix as HLS, for iPhones (LiveHls): the playlist and its ~2 s pieces
        if (path == "/live.m3u8" || (path.startsWith("/seg") && path.endsWith(".aac"))) {
            val data = if (path == "/live.m3u8") LiveHls.playlist()?.toByteArray()
                else path.removePrefix("/seg").removeSuffix(".aac").toLongOrNull()?.let { LiveHls.segment(it) }
            val type = if (path == "/live.m3u8") "application/vnd.apple.mpegurl" else "audio/aac"
            val head = if (data != null) "200 OK" else "404 Not Found"
            val body = data ?: ByteArray(0)
            val out = c.getOutputStream()
            out.write("HTTP/1.1 $head\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body); out.flush()
            return
        }
        // a saved mixtape or its tracklist (MixRecorder), streamed from storage (a mix is 100+ MB)
        if (path.startsWith("/mix/")) {
            val f = MixRecorder.file(app, java.net.URLDecoder.decode(path.removePrefix("/mix/"), "UTF-8"))
            val out = c.getOutputStream()
            if (f == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
            c.soTimeout = 0
            val type = if (f.name.endsWith(".txt")) "text/plain; charset=utf-8" else "audio/mp4"
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${f.length()}\r\n" +
                "Content-Disposition: attachment; filename=\"${f.name}\"\r\nConnection: close\r\n\r\n").toByteArray())
            f.inputStream().use { it.copyTo(out, 65536) }
            out.flush()
            return
        }
        val q = target.substringAfter("?", "").split("&").filter { it.contains("=") }
            .associate { it.substringBefore("=") to java.net.URLDecoder.decode(it.substringAfter("="), "UTF-8") }
        val ok = JSONObject().put("ok", true)
        val (type, body) = when (path) {
            "/api/state" -> json(state(app))
            "/api/do" -> { act(app, q); json(ok) }
            "/api/dj" -> json(djState(app))
            "/api/dj/do" -> { djAct(app, q); json(ok) }
            "/api/cmd" -> json(q["t"]?.trim()?.takeIf { it.isNotEmpty() }?.let { TvCommand.run(app, it.take(300)) } ?: JSONObject().put("reply", "Say something first"))
            "/api/search" -> json(search(app, q["q"] ?: ""))
            "/api/riddims" -> json(JSONObject().put("riddims", JSONArray(DjRiddim.search(app, q["q"] ?: ""))))
            "/api/decks" -> json(decks())
            "/api/now" -> json(now(app))
            "/api/apps" -> json(apps(app))
            // party requests (Party): the guests' page and its calls
            "/party" -> "text/html; charset=utf-8" to app.assets.open("party.html").use { it.readBytes() }
            "/api/party" -> json(Party.state(q["g"] ?: ""))
            "/api/party/req" -> json(JSONObject().put("msg", q["u"]?.takeIf { it.startsWith("spotify:track:") }?.let {
                Party.request(DjSet.Track(it, q["t"] ?: "", q["ar"] ?: ""), q["by"] ?: "", q["g"] ?: "")
            } ?: "Not a song"))
            "/api/party/vote" -> json(JSONObject().put("msg", Party.vote(q["u"] ?: "", q["g"] ?: "")))
            "/api/screen.jpg" -> "image/jpeg" to screen(app)
            "/api/icon" -> "image/png" to icon(app, q["p"] ?: "")
            "/manifest.json" -> json(JSONObject().put("name", "Bizzfy TV remote").put("short_name", "TV remote").put("start_url", "/")
                .put("display", "standalone").put("background_color", "#090B0F").put("theme_color", "#090B0F"))
            else -> "text/html; charset=utf-8" to app.assets.open("remote.html").use { it.readBytes() }
        }
        val out = c.getOutputStream()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    /** Runs on the main thread (sound settings show toasts on the TV) and waits for it, up to 3 s. */
    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        main.post { try { block() } finally { done.countDown() } }
        done.await(3, TimeUnit.SECONDS)
    }

    private val keys = mapOf(
        "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT,
        "right" to KeyEvent.KEYCODE_DPAD_RIGHT, "ok" to KeyEvent.KEYCODE_DPAD_CENTER, "back" to KeyEvent.KEYCODE_BACK,
        "home" to KeyEvent.KEYCODE_HOME, "menu" to KeyEvent.KEYCODE_MENU, "source" to KeyEvent.KEYCODE_TV_INPUT,
        "red" to KeyEvent.KEYCODE_PROG_RED, "green" to KeyEvent.KEYCODE_PROG_GREEN
    )

    private fun act(app: Context, q: Map<String, String>) {
        val i = q["i"]?.toIntOrNull() ?: 0
        when (q["a"]) {
            "volup" -> TvSystem.pressKeys(app, List(i.coerceIn(1, 10)) { "KEYCODE_VOLUME_UP" })
            "voldown" -> TvSystem.pressKeys(app, List(i.coerceIn(1, 10)) { "KEYCODE_VOLUME_DOWN" })
            "mute" -> TvSystem.pressKeys(app, listOf("KEYCODE_VOLUME_MUTE"))
            "key" -> keys[q["k"]]?.let { InputSwitchService.remoteKey(app, it) }
            "media" -> TvSystem.mediaKey(app, q["k"] ?: "playpause")
            "launch" -> q["p"]?.let { TvSystem.resumeOrLaunch(app, it) }
            "sleep" -> TvSystem.goToSleep(app)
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
            .put("volume", volume).put("muted", muted)
    }

    // ---------------- screen, now playing, apps ----------------

    @Volatile private var shot: ByteArray = ByteArray(0)
    @Volatile private var shotAt = 0L

    /** The TV screen as a small JPEG (taken at most every 1.5 s, whoever asks). Video in some apps may show black. */
    @Synchronized
    private fun screen(app: Context): ByteArray {
        // a capture costs the TV's processor, which a DJ set needs for the sound: every 8 s then, else 1.5 s
        if (System.currentTimeMillis() - shotAt < (if (DjSet.running) 8000 else 1500) && shot.isNotEmpty()) return shot
        val f = File(app.cacheDir, "screen.raw")
        val uid = app.applicationInfo.uid
        // raw pixels (no PNG compression, the slow part): a small header (width, height, format...) then RGBA
        TvSystem.rootShell(app, "screencap ${f.absolutePath} && chown $uid:$uid ${f.absolutePath} && chmod 600 ${f.absolutePath} && restorecon ${f.absolutePath}")
        val raw = try { f.readBytes() } catch (_: Exception) { return shot } finally { f.delete() }   // 8 MB: not kept
        val hb = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val rw = hb.getInt(0); val rh = hb.getInt(4)
        val hdr = raw.size - rw * rh * 4
        if (rw <= 0 || rh <= 0 || hdr !in 12..16) return shot
        val bmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, hdr, rw * rh * 4))
        val w = 720; val h = bmp.height * w / bmp.width
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 70, out)
        bmp.recycle(); small.recycle()
        shot = out.toByteArray(); shotAt = System.currentTimeMillis()
        return shot
    }

    private fun label(app: Context, pkg: String): String = try {
        app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun now(app: Context): JSONObject {
        val np = MusicWatcher.latest
        return JSONObject().put("app", InputSwitchService.topApp?.let { label(app, it) } ?: "")
            .put("title", np?.title ?: "").put("artist", np?.artist ?: "").put("playing", np?.playing == true)
            .put("player", np?.pkg?.let { label(app, it) } ?: "")
    }

    private fun apps(app: Context): JSONArray {
        val pm = app.packageManager
        val seen = HashSet<String>()
        val list = (pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0) +
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0))
            .map { it.activityInfo.packageName }.filter { it != app.packageName && seen.add(it) }
        return JSONArray(list.map { JSONObject().put("p", it).put("n", label(app, it)) }.sortedBy { it.getString("n").lowercase() })
    }

    private val icons = HashMap<String, ByteArray>()

    private fun icon(app: Context, pkg: String): ByteArray = icons.getOrPut(pkg) {
        try {
            val d = app.packageManager.getApplicationIcon(pkg)
            val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val c = Canvas(b); d.setBounds(0, 0, 96, 96); d.draw(c)
            ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } catch (_: Exception) { ByteArray(0) }
    }

    /** The two decks as the DJ screensaver draws them (DjScreenView), for the phone's Decks panel. */
    private fun decks(): JSONObject {
        val now = android.os.SystemClock.uptimeMillis()
        fun deck(t: String?, a: String?, bpm: Double?, pos: Long, dur: Long, playing: Boolean, gain: Float, beatBpm: Double = 0.0, downbeatAt: Long = 0L, riddim: String? = null, outAt: Long = 0L) = JSONObject()
            .put("t", t ?: "").put("a", a ?: "").put("rd", riddim ?: "").put("bpm", bpm ?: 0.0).put("pos", pos).put("dur", dur).put("outAt", outAt)
            .put("playing", playing).put("gain", gain.toDouble())
            .put("beatBpm", beatBpm).put("downIn", if (downbeatAt > 0) downbeatAt - now else 0)
        val o = JSONObject().put("dj", DjSet.running).put("next", DjSet.next?.title ?: "")
        if (DjSet.running) {
            val (a, b, xf) = DjSet.decksForScreen()
            o.put("decks", JSONArray(listOf(a, b).map { deck(it.title, it.artist, it.bpm, it.progressMs, it.durationMs, it.playing, it.gain, it.beatBpm, it.downbeatAt, it.riddim, it.outAtMs) }))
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
        DjSource.warm(app)
        return JSONObject()
            .put("running", DjSet.running).put("status", DjSet.status)
            .put("msg", if (System.currentTimeMillis() - DjSet.lastMessageAt < 90_000) DjSet.lastMessage else "")
            .put("now", DjSet.current?.let { track(it) }).put("next", DjSet.next?.let { track(it) })
            .put("last", DjSet.lastSong(app)?.let { track(it) })
            .put("genres", JSONArray(DjMusic.genres.map { (id, name) -> JSONObject().put("id", id).put("name", name).put("on", id in chosen) }))
            .put("auto", chosen.isEmpty())
            .put("riddimFull", DjSet.riddimFull(app))
            .put("recent", JSONArray(DjRecent.load(app).map { track(it) }))
            .put("voice", DjVoice.enabled(app)).put("voiceKey", DjVoice.hasKey(app)).put("voiceChars", DjVoice.charsThisMonth(app))
            .put("voiceOver", DjSet.voiceOverDb(app)).put("tvSpeakers", DjSet.tvSpeakers(app))
            .put("karaoke", Karaoke.on).put("party", Party.url() ?: "").put("follow", DjSet.followRequests(app))
            .put("morning", Morning.settings(app).put("next", Morning.next(app)))
            .put("rec", MixRecorder.recording).put("recSec", MixRecorder.seconds())
            .put("mixes", JSONArray(MixRecorder.list(app).map { (n, size) -> JSONObject().put("n", n).put("mb", size / 1_000_000.0) }))
            .put("songLen", DjSet.songLength(app)).put("storage", Housekeeping.freeLabel())
            .put("songLens", JSONArray(DjSet.SONG_LENGTHS.map { (v, label) -> JSONObject().put("id", v).put("name", label) }))
            .put("brainSet", DjBrain.configured(app)).put("brain", DjBrain.useBrain(app))
            .put("brainDown", DjBrain.unreachableAt > 0 && System.currentTimeMillis() - DjBrain.unreachableAt < 600_000)
    }

    /** Up to 20 songs from Spotify search. */
    private fun search(app: Context, query: String): JSONObject {
        val spotify = if (query.trim().length < 2) emptyList() else SpotifyApi.searchTracks(app, query.trim(), 20)
            .map { DjSet.Track(it.uri, it.title, it.artist) }
        return JSONObject().put("local", JSONArray()).put("spotify", JSONArray(spotify.map { track(it) }))
            .put("spotifyOk", SpotifyApi.lastSearchOk)
    }

    private fun djAct(app: Context, q: Map<String, String>) {
        when (q["a"]) {
            "mixnow" -> DjSet.mixNow()
            "skipnext" -> DjSet.skipNext()
            "stop" -> onMain { DjSet.stop() }
            "restart" -> onMain { DjSet.restart(app) }
            "kill" -> onMain { DjSet.killAll(app) }
            "song" -> if (!DjSet.running) {
                val t = DjSet.Track(q["u"] ?: return, q["t"] ?: "", q["ar"] ?: "")
                DjRecent.add(app, t)
                onMain { DjSet.startFrom(app, t, keepGenres = q["keep"] == "1") }
            }
            "genre" -> {
                val id = q["id"]?.toLongOrNull() ?: return
                val set = DjMusic.chosenGenres(app).toMutableSet()
                if (q["on"] == "1") set.add(id) else set.remove(id)
                DjMusic.setGenres(app, set)
            }
            "genreauto" -> DjMusic.setGenres(app, emptySet())
            "voice" -> DjVoice.setEnabled(app, q["on"] == "1")
            "speakers" -> DjSet.setTvSpeakers(app, q["on"] == "1")
            "riddimstart" -> if (!DjSet.running) q["n"]?.takeIf { it.isNotBlank() }?.let { n -> onMain { DjSet.startRiddim(app, n) } }
            "riddimfull" -> DjSet.setRiddimFull(app, q["on"] == "1")
            "genrestart" -> if (!DjSet.running) q["id"]?.toLongOrNull()?.let { id -> onMain { DjSet.startGenre(app, id) } }
            "songlen" -> q["v"]?.takeIf { v -> DjSet.SONG_LENGTHS.any { it.first == v } }?.let { DjSet.setSongLength(app, it) }
            "voiceover" -> q["db"]?.toDoubleOrNull()?.let { DjSet.setVoiceOverDb(app, it.coerceIn(-6.0, 12.0)) }
            "testdrop" -> DjSet.testDrop()
            "karaoke" -> Karaoke.set(app, q["on"] == "1")
            "follow" -> DjSet.setFollowRequests(app, q["on"] == "1")
            "morning" -> Morning.set(app, q)
            "morningtry" -> Thread { Morning.play(app) }.start()
            "partyclear" -> Party.clear()
            "rec" -> if (q["on"] == "1") MixRecorder.start(app) else MixRecorder.stop(app)
            "mixdel" -> q["n"]?.let { MixRecorder.delete(app, it) }
            // a note for the AI DJ ("that changeover clashed"), kept on the Space for every pick from now on
            "note" -> q["t"]?.trim()?.takeIf { it.isNotEmpty() }?.let { DjSet.sendNote(app, it.take(300)) }
            "analysis" -> if (DjBrain.configured(app)) DjBrain.setMode(app, q["to"] == "brain")
        }
    }
}

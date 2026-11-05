package app.tvhome.launcher

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar

/**
 * AI DJ voice drops, like a radio presenter: "That was 'Melanin' by Sauti Sol… coming up, Wyre with 'Khadija'…
 * it's 9:15… Bizzfy Entertainment." Spoken by ElevenLabs voices (your key: MusicCmdReceiver --es voiceKey <key>):
 * two radio voices for any genre and a Jamaican one that mostly takes reggae, dancehall and riddim runs (plain
 * English with only a touch of patois). Each drop is a few short pieces picked at random from many versions; every
 * piece is recorded once and kept (files/voice), so fixed lines, song and riddim names and times are free when they
 * come back. New recordings use the cheaper Flash model and stop near the free allowance (9,000 characters a month),
 * after which only saved pieces are used. DjSet decides when (about one mix in three, every new riddim run) and
 * dips the music about 10 % under the voice (DjEngine "duck"), so it never sounds like a silent gap.
 */
internal object DjVoice {
    private const val TAG = "TvDj"
    private const val MONTHLY_CHARS = 9_000
    // ElevenLabs' built-in voices (free plans may use them through the API; Voice Library voices need a paid plan):
    // Brian (deep American radio) and Daniel (British broadcaster). The Jamaican voice is optional: one you design in
    // ElevenLabs (Voice Design) is your own and works on the free plan. All changeable with
    // MusicCmdReceiver --es voiceIds "<radio1>,<radio2>[,<jamaican>]".
    private val DEFAULT_RADIO = listOf("nPczCjzI2devNBz1zQrb", "onwK4e9ZLuTAKqWW03F9")
    private var RADIO = DEFAULT_RADIO
    private var JAMAICAN: String? = null

    fun setVoices(ctx: Context, ids: String) {
        prefs(ctx).edit().putString("voices", ids.trim()).apply()
        loadVoices(ctx)
    }

    private fun loadVoices(ctx: Context) {
        val ids = prefs(ctx).getString("voices", null)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        RADIO = ids?.take(2)?.takeIf { it.isNotEmpty() } ?: DEFAULT_RADIO
        JAMAICAN = ids?.getOrNull(2)
    }
    private const val NAME = "Bizzfy Entertainment"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dj_voice", Context.MODE_PRIVATE)

    fun init(ctx: Context) = loadVoices(ctx)

    fun setKey(ctx: Context, key: String?) = prefs(ctx).edit().putString("key", key?.trim()?.ifEmpty { null }).apply()
    fun hasKey(ctx: Context) = !prefs(ctx).getString("key", null).isNullOrBlank()
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("on", true)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("on", on).apply()

    // ---------------- what to say ----------------

    // the name is only ever whispered, on its own (see whisper)
    private val openers = listOf(NAME)
    private val openersJa = listOf(NAME, "Big up everybody tuned in.", "Respect to everybody listening.")
    private val closers = listOf("Let's go.", "Turn it up.", "Enjoy this one.", "Keep it locked.", "", "")
    private val closersJa = listOf("Mek it run.", "Respect.", "Big up yourself.", "Hold tight.", "", "")

    /** A song as it is said: the title without "- 2014 Remaster" / "(feat. ...)", the first artist. */
    private fun say(t: DjSet.Track) = Pair(
        t.title.substringBefore(" - ").substringBefore(" (").trim(),
        t.artist.split(", ", " & ", " feat").first().trim()
    )

    private fun timeLine(): String {
        val c = Calendar.getInstance()
        val h = c.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        val m = c.get(Calendar.MINUTE)
        val t = if (m == 0) "$h o'clock" else "$h:${"%02d".format(m)}"
        return listOf("It's $t.", "$t on the clock.", "Time check, $t.").random()
    }

    /**
     * The pieces of one drop, in order. prev: the song going out (null at the start), next: the one coming in,
     * riddim: set when a riddim run starts, reggae: the music is reggae / dancehall (the Jamaican voice may take it).
     */
    fun script(prev: DjSet.Track?, next: DjSet.Track, riddim: String?, reggae: Boolean, intro: Boolean = false, shout: String? = null): Pair<String, List<String>> {
        val ja0 = JAMAICAN
        val voice = if (reggae && ja0 != null && Math.random() < 0.6) ja0 else RADIO.random()
        val ja = voice == JAMAICAN && Math.random() < 0.5            // even then, plain English half the time
        val parts = ArrayList<String>()
        if (intro) parts.add(NAME)
        else if (Math.random() < 0.3) parts.add((if (ja) openersJa else openers).random())
        val (nt, na) = say(next)
        prev?.takeIf { Math.random() < 0.5 }?.let { p -> val (pt, pa) = say(p); parts.add(listOf("That was $pt by $pa.", "That's $pa, $pt.").random()) }
        if (riddim != null) parts.add(listOf("We're on the $riddim now.", "$riddim, all the way.", "The $riddim, one more time.").random())
        parts.add(listOf("Coming up, $na with $nt.", "Here's $na, $nt.", "This one is $nt, from $na.", "$na, $nt.").random())
        // a party request: who asked for it (Party)
        if (shout != null) parts.add(if (shout == "a guest") listOf("A request from the floor.", "This one was requested.").random()
            else listOf("This one's for $shout.", "Requested by $shout.", "Big up $shout, this is your request.", "$shout asked for this one.").random())
        if (Math.random() < 0.3) parts.add(timeLine())
        (if (ja) closersJa else closers).random().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        return voice to parts
    }

    // ---------------- recording (cached) ----------------

    private fun dir(ctx: Context) = File(ctx.filesDir, "voice").apply { mkdirs() }

    private fun fileFor(ctx: Context, voice: String, text: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest("$voice|$text|v2".toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir(ctx), "$h.mp3")
    }

    private fun monthKey(): String = Calendar.getInstance().let { "chars_${it.get(Calendar.YEAR)}_${it.get(Calendar.MONTH)}" }

    /** A recorded piece (from the cache, or ElevenLabs if the month's allowance allows); null if not available. */
    private fun clip(ctx: Context, voice: String, text: String): File? {
        val f = fileFor(ctx, voice, text)
        if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f }   // used: kept by Housekeeping
        val key = prefs(ctx).getString("key", null) ?: return null
        val used = prefs(ctx).getInt(monthKey(), 0)
        if (used + text.length > MONTHLY_CHARS) { Log.i(TAG, "voice: monthly allowance reached, saved pieces only"); return null }
        return try {
            val c = URL("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=mp3_44100_128").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 20000
            c.setRequestProperty("xi-api-key", key)
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "audio/mpeg")
            // spoken as written, except the brand: "Bizzfy" is said Biz-fye
            val spoken = text.replace("Bizzfy", "Biz-fye")
            val body = JSONObject().put("text", spoken).put("model_id", "eleven_flash_v2_5")
                .put("voice_settings", JSONObject().put("stability", 0.45).put("similarity_boost", 0.8).put("style", 0.35))
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) {
                Log.w(TAG, "voice: HTTP ${c.responseCode} ${c.errorStream?.bufferedReader()?.readText()?.take(200)}")
                return null
            }
            val tmp = File(f.path + ".part")
            c.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            tmp.renameTo(f)
            prefs(ctx).edit().putInt(monthKey(), used + text.length).apply()
            f
        } catch (e: Exception) {
            Log.w(TAG, "voice: $e"); null
        }
    }

    /**
     * The same line from the free voice on the brain service (Kokoro, no monthly limit), for when ElevenLabs can't:
     * Daniel's lines in a British voice, the others in a deep American one. Kept like the rest.
     */
    private fun free(ctx: Context, voice: String, text: String): File? {
        val kv = if (voice == "onwK4e9ZLuTAKqWW03F9") "bm_george" else "am_michael"
        val f = fileFor(ctx, "kokoro:$kv", text)
        if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f }
        if (!DjBrain.configured(ctx)) return null
        val mp3 = DjBrain.speak(ctx, text.replace("Bizzfy", "Biz-fye"), kv) ?: return null
        val tmp = File(f.path + ".part")
        tmp.writeBytes(mp3)
        tmp.renameTo(f)
        Log.i(TAG, "voice: free voice ($kv) for \"$text\"")
        return f
    }

    /** The whispered name, for a whisper on its own mid-song. Worker thread. */
    fun whisperFile(ctx: Context): File? = whisper(ctx)

    /** A line about the song playing, said mid-song: the voice and its one piece. */
    fun nowPlaying(t: DjSet.Track): Pair<String, List<String>> {
        val (nt, na) = say(t)
        return RADIO.random() to listOf(listOf("You're listening to $nt by $na.", "This is $na, $nt.", "$na with $nt, right now.").random())
    }

    /** A fact about the song playing (DjBrain.fact), said mid-song: the voice and its pieces. */
    fun factDrop(t: DjSet.Track, line: String): Pair<String, List<String>> {
        val (nt, na) = say(t)
        val lead = listOf("", "", "Did you know?", "Here's one for you.", "Quick one.").random()
        val tail = if (Math.random() < 0.5) listOf("This is $nt.", "$na, $nt.", "That's $nt, playing now.").random() else ""
        return RADIO.random() to listOf(lead, line, tail).filter { it.isNotEmpty() }
    }

    /**
     * A fact's pieces: each fact is said once, so they're kept off ElevenLabs once a third of its month is used (the
     * names and fixed lines it records are kept and come back free); the free voice then says the whole drop.
     */
    fun prepareFact(ctx: Context, voice: String, parts: List<String>): List<File> {
        if (charsThisMonth(ctx) + parts.sumOf { it.length } <= MONTHLY_CHARS / 3) return prepare(ctx, voice, parts)
        val fr = parts.map { free(ctx, voice, it) }
        return if (fr.all { it != null }) fr.filterNotNull() else emptyList()
    }

    /** "Bizzfy Entertainment" whispered by a woman (the Space's whisper voice), recorded once and kept. */
    private fun whisper(ctx: Context): File? {
        val f = fileFor(ctx, "whisper", NAME)
        if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f }
        if (!DjBrain.configured(ctx)) return null
        val mp3 = DjBrain.speak(ctx, NAME.replace("Bizzfy", "Biz-fye"), "whisper") ?: return null
        val tmp = File(f.path + ".part")
        tmp.writeBytes(mp3)
        tmp.renameTo(f)
        return f
    }

    /**
     * Record (or find) every piece of a drop. All from ElevenLabs if it can give them all; otherwise all from the free
     * voice (one voice per drop, never mixed); failing that, whatever pieces there are. Worker thread.
     */
    fun prepare(ctx: Context, voice: String, parts: List<String>): List<File> {
        if (NAME in parts) return listOfNotNull(whisper(ctx)) + prepare(ctx, voice, parts - NAME)
        val el = parts.map { clip(ctx, voice, it) }
        if (el.all { it != null }) return el.filterNotNull()
        val fr = parts.map { free(ctx, voice, it) }
        return if (fr.all { it != null }) fr.filterNotNull() else el.filterNotNull()
    }

    fun charsThisMonth(ctx: Context) = prefs(ctx).getInt(monthKey(), 0)

    /** Test: each voice says one line, one after another (adb: MusicCmdReceiver --es voiceTest 1). */
    fun test(ctx: Context) {
        val app = ctx.applicationContext
        loadVoices(app)
        Thread {
            val lines = RADIO.map { it to "This is $NAME." } + listOfNotNull(JAMAICAN?.let { it to "$NAME, inna di mix." })
            val files = lines.flatMap { (v, t) -> prepare(app, v, listOf(t)).also { Log.i(TAG, "voice test $v: ${if (it.isEmpty()) "failed" else "ok"}") } }
            android.os.Handler(android.os.Looper.getMainLooper()).post { play(files) {} }
        }.start()
    }

    /** Log the voices this account can use (adb: MusicCmdReceiver --es voiceList 1); library voices need a paid plan. */
    fun list(ctx: Context) {
        val key = prefs(ctx).getString("key", null) ?: return
        Thread {
            try {
                val c = URL("https://api.elevenlabs.io/v1/voices").openConnection() as HttpURLConnection
                c.setRequestProperty("xi-api-key", key)
                val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("voices")
                for (i in 0 until arr.length()) {
                    val v = arr.getJSONObject(i)
                    Log.i(TAG, "voice ${v.optString("voice_id")} ${v.optString("category")} ${v.optString("name")} ${v.optJSONObject("labels")}")
                }
            } catch (e: Exception) { Log.w(TAG, "voice list: $e") }
        }.start()
    }

    // ---------------- playing ----------------

    /** Play the pieces one after another; between them gapMs() (e.g. until the next beat); done() at the end (main thread). */
    fun play(files: List<File>, gapMs: () -> Long = { 180 }, done: () -> Unit) {
        if (files.isEmpty()) { done(); return }
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(files.first().path)
            mp.setOnCompletionListener {
                it.release()
                if (files.size > 1) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ play(files.drop(1), gapMs, done) }, gapMs())
                else done()
            }
            mp.setOnErrorListener { p, _, _ -> p.release(); play(files.drop(1), gapMs, done); true }
            mp.prepare()
            // speech comes out quieter than finished, mastered music: lift it ~18 dB (the enhancer limits peaks) so it
            // stands clear of the songs
            try { android.media.audiofx.LoudnessEnhancer(mp.audioSessionId).apply { setTargetGain(1800); enabled = true } } catch (_: Exception) {}
            mp.start()
        } catch (e: Exception) {
            Log.w(TAG, "voice play: $e"); mp.release(); play(files.drop(1), gapMs, done)
        }
    }
}

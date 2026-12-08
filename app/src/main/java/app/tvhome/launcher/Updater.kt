package app.tvhome.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * "Update launcher" in the menu: fetches the newest successful CI build of Bettbizz/tvhome from GitHub Actions and
 * installs it on top of this one, without the PC. The repo is private, so it needs a GitHub token that can read it
 * (a fine-grained, read-only token for this one repo is enough); you add it once, from the menu or with
 * adb shell am broadcast -n app.tvhome.launcher/.MusicCmdReceiver --es updateToken <token>.
 * Installing needs no prompt because the launcher is a system app with INSTALL_PACKAGES.
 * Each build's versionCode is its CI run number, which is how a newer build is recognised.
 */
internal object Updater {
    private const val REPO = "Bettbizz/tvhome"
    private const val PREF_TOKEN = "update_token"
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)

    fun hasToken(ctx: Context) = !prefs(ctx).getString(PREF_TOKEN, null).isNullOrBlank()

    fun setToken(ctx: Context, token: String?) =
        prefs(ctx).edit().putString(PREF_TOKEN, token?.trim()?.ifEmpty { null }).apply()

    fun installedBuild(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
            if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()
        }

    /** Looks for a newer build on main without installing it; calls back on the main thread with its number. */
    fun checkLatest(ctx: Context, found: (Long) -> Unit) {
        val app = ctx.applicationContext
        val token = prefs(app).getString(PREF_TOKEN, null)
        if (token.isNullOrBlank()) return
        Thread {
            try {
                val runs = JSONObject(get("https://api.github.com/repos/$REPO/actions/runs?branch=main&status=success&per_page=1", token))
                    .getJSONArray("workflow_runs")
                if (runs.length() == 0) return@Thread
                val number = runs.getJSONObject(0).getLong("run_number")
                if (number > installedBuild(app)) main.post { found(number) }
            } catch (e: Exception) {
                Log.w("TvHome", "update check: $e")
            }
        }.start()
    }

    /** Checks for a newer build and installs it; status gets short messages for a toast (main thread). */
    fun update(ctx: Context, status: (String) -> Unit) {
        val app = ctx.applicationContext
        val token = prefs(app).getString(PREF_TOKEN, null)
        if (token.isNullOrBlank()) {
            status("Add a GitHub token first"); return
        }
        fun say(s: String) = main.post { status(s) }
        Thread {
            try {
                val runs = JSONObject(get("https://api.github.com/repos/$REPO/actions/runs?branch=main&status=success&per_page=1", token))
                    .getJSONArray("workflow_runs")
                if (runs.length() == 0) {
                    say("No builds found"); return@Thread
                }
                val run = runs.getJSONObject(0)
                val number = run.getLong("run_number")
                if (number <= installedBuild(app)) {
                    say("Already up to date (build ${installedBuild(app)})"); return@Thread
                }
                val artifacts = JSONObject(get(run.getString("artifacts_url"), token)).getJSONArray("artifacts")
                val art = (0 until artifacts.length()).map { artifacts.getJSONObject(it) }.firstOrNull { it.getString("name") == "tvhome-apk" }
                if (art == null || art.optBoolean("expired")) {
                    say("Build $number has no APK"); return@Thread
                }
                say("Downloading build $number…")
                install(app, art.getString("archive_download_url"), token, number)
            } catch (e: Exception) {
                Log.w("TvHome", "update: $e")
                say(if (e is java.io.FileNotFoundException || e.message?.contains("401") == true) "GitHub refused the token" else "Update failed: ${e.message}")
            }
        }.start()
    }

    private fun open(url: String, token: String?): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 60000
            instanceFollowRedirects = false
            if (token != null) {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
        }

    private fun get(url: String, token: String): String {
        val c = open(url, token)
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** The artifact zip redirects to signed storage, which must be fetched without the GitHub token. */
    private fun install(app: Context, zipUrl: String, token: String, number: Long) {
        var c = open(zipUrl, token)
        if (c.responseCode in 300..399) c = open(c.getHeaderField("Location"), null)
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            ZipInputStream(c.inputStream).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && !entry.name.endsWith(".apk")) entry = zip.nextEntry
                if (entry == null) throw java.io.IOException("no APK in the build")
                session.openWrite("base.apk", 0, -1).use { out -> zip.copyTo(out); session.fsync(out) }
            }
            prefs(app).edit().putLong("update_to", number).commit()
            val pi = PendingIntent.getBroadcast(
                app, 0, Intent(app, UpdateStatusReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            )
            // The launcher process is replaced when this finishes; UpdateStatusReceiver / BootReceiver take over
            session.commit(pi.intentSender)
        }
    }

    /** After the new copy starts (MY_PACKAGE_REPLACED): reconnect the helpers and say which build is now running. */
    fun afterUpdate(ctx: Context) {
        SelfRepair.run(ctx, rebind = true)
        val p = prefs(ctx)
        if (p.contains("update_to")) {
            p.edit().remove("update_to").apply()
            Toast.makeText(ctx, "Launcher updated to build ${installedBuild(ctx)}", Toast.LENGTH_LONG).show()
        }
    }
}

/** Result of an install started by Updater; only failures reach here (success replaces this process first). */
class UpdateStatusReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (val s = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let {
                    ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                Log.w("TvHome", "update install $s: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                Toast.makeText(ctx, "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: s}", Toast.LENGTH_LONG).show()
            }
        }
    }
}

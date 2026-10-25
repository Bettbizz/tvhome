package app.tvhome.launcher

import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * "Watch + Listen": music from one app while another app's video plays silently.
 * The video app is muted and kept from taking audio focus (which would pause the music); the music app keeps its
 * normal focus (Spotify refuses to play without it). The firmware force-closes Spotify and other music apps when
 * Home is pressed while they are on screen, so the user moves on to the video from our Menu card, never via Home.
 */
internal object WatchListen {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tvhome", Context.MODE_PRIVATE)

    fun isActive(ctx: Context): Boolean = prefs(ctx).getBoolean("wl_active", false)
    fun musicPkg(ctx: Context): String? = prefs(ctx).getString("wl_music", null)
    fun videoPkg(ctx: Context): String? = prefs(ctx).getString("wl_video", null)

    fun start(ctx: Context, music: String, video: String) {
        prefs(ctx).edit().putBoolean("wl_active", true).putString("wl_music", music).putString("wl_video", video).apply()
        TvSystem.setAppMuted(ctx, music, false)
        TvSystem.setAppFocusBlocked(ctx, music, false)
        TvSystem.setAppMuted(ctx, video, true)
        TvSystem.setAppFocusBlocked(ctx, video, true)
        TvSystem.launchApp(ctx, music)
        Toast.makeText(
            ctx,
            "Start your music, then press MENU and choose Watch ${appLabel(ctx, video)}. Don't press HOME in the music app: the TV closes it.",
            Toast.LENGTH_LONG
        ).show()
    }

    fun watchNow(ctx: Context) {
        videoPkg(ctx)?.let { TvSystem.launchApp(ctx, it) }
    }

    fun stop(ctx: Context) {
        val video = videoPkg(ctx)
        prefs(ctx).edit().putBoolean("wl_active", false).apply()
        if (video != null) {
            TvSystem.setAppMuted(ctx, video, false)
            TvSystem.setAppFocusBlocked(ctx, video, false)
        }
    }

    fun appLabel(ctx: Context, pkg: String?): String {
        if (pkg == null) return "?"
        return try {
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }
}

/** Actions shared by the Menu card on the home screen and over other apps. */
internal object TvMenus {
    /** The firmware's hotkey overlays: 2001 source list, 2000 picture mode, 2003 sound mode, 223 sleep timer. */
    fun showTvHotkey(ctx: Context, keyCode: Int) {
        try {
            ctx.startService(
                Intent().setClassName("com.hikeen.tvsettings", "com.hikeen.tvsettings.menu.HotkeyService")
                    .putExtra("keyevent_keycode", keyCode)
                    .putExtra("keyevent_keystate", 1)
            )
        } catch (t: Throwable) {
            Toast.makeText(ctx, "Could not open that TV setting: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** The TV's full Picture / Sound / Lock / Settings menu (it can only open at its top level). */
    fun openTvMenu(ctx: Context) =
        TvSystem.startActivity(ctx, "com.hikeen.tvsettings/.menu.SettingsActivity", "--ei keyevent_keycode 82")

    fun openAllSettings(ctx: Context) =
        TvSystem.startActivity(ctx, "com.android.tv.settings/.MainSettings")

    /**
     * The Menu card. topPkg = the app on screen (null on the home screen), which adds "Mute this app".
     * Details that need the TV (sound output, mute state) are filled in on the card once read.
     */
    fun showMenu(ctx: Context, panel: OverlayPanel, topPkg: String?, ui: (() -> Unit) -> Unit) {
        val items = ArrayList<OverlayPanel.Item>()
        var outputIndex = -1
        var muteIndex = -1

        if (WatchListen.isActive(ctx)) {
            val video = WatchListen.videoPkg(ctx)
            if (topPkg != video) {
                items.add(OverlayPanel.Item("▶", "Watch ${WatchListen.appLabel(ctx, video)}", "Video muted, your music keeps playing") {
                    WatchListen.watchNow(ctx)
                })
            }
            items.add(OverlayPanel.Item("■", "Stop Watch + Listen", "${WatchListen.appLabel(ctx, video)} gets its sound back") {
                WatchListen.stop(ctx)
                Toast.makeText(ctx, "Watch + Listen stopped", Toast.LENGTH_SHORT).show()
            })
        }
        items.add(OverlayPanel.Item("◐", "Picture mode", "Standard, vivid, soft…") { showTvHotkey(ctx, 2000) })
        items.add(OverlayPanel.Item("♪", "Sound mode", "Standard, music, movie…") { showTvHotkey(ctx, 2003) })
        outputIndex = items.size
        items.add(OverlayPanel.Item("🔊", "Sound output", "…") { toggleSoundOutput(ctx, ui) })
        if (topPkg != null) {
            muteIndex = items.size
            val label = WatchListen.appLabel(ctx, topPkg)
            items.add(OverlayPanel.Item("🔇", "Mute $label", "Only this app goes silent") {
                TvSystem.isAppMuted(ctx, topPkg) { muted ->
                    val mute = muted != true
                    TvSystem.setAppMuted(ctx, topPkg, mute) {
                        ui { Toast.makeText(ctx, if (mute) "$label muted" else "$label unmuted", Toast.LENGTH_SHORT).show() }
                    }
                }
            })
        }
        items.add(OverlayPanel.Item("☾", "Sleep timer") { showTvHotkey(ctx, 223) })
        items.add(OverlayPanel.Item("☰", "Picture & sound settings", "Brightness, contrast, balance…") { openTvMenu(ctx) })
        items.add(OverlayPanel.Item("⚙", "All settings", "Network, apps, system") { openAllSettings(ctx) })

        panel.show("menu", "Menu", items)

        TvSystem.soundOnHomeTheatre(ctx) { ht ->
            ui {
                if (panel.isShowingKind("menu")) {
                    panel.setDetail(outputIndex, when (ht) { true -> "Home theatre"; false -> "TV speakers"; else -> null })
                }
            }
        }
        if (topPkg != null && muteIndex >= 0) {
            TvSystem.isAppMuted(ctx, topPkg) { muted ->
                ui {
                    if (panel.isShowingKind("menu") && muted == true) {
                        panel.setDetail(muteIndex, "Muted now. Press OK to unmute")
                    }
                }
            }
        }
    }

    private fun toggleSoundOutput(ctx: Context, ui: (() -> Unit) -> Unit) {
        TvSystem.soundOnHomeTheatre(ctx) { ht ->
            val toHomeTheatre = ht != true
            TvSystem.setSoundOnHomeTheatre(ctx, toHomeTheatre) { htOn ->
                ui {
                    val msg = when {
                        !toHomeTheatre -> "Sound: TV speakers"
                        htOn -> "Sound: home theatre"
                        else -> "Home theatre is off. Sound will move to it when it is switched on."
                    }
                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

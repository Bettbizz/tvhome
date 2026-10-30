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
        var musicIndex = -1
        // Sub-cards come back here with Back
        val back = { showMenu(ctx, panel, topPkg, ui) }

        val wl = WatchListen.isActive(ctx)
        val playingPkg = MusicWatcher.latest?.pkg
        // On a music app (e.g. Spotify opened first): a safe way back to Home. The real Home button makes the firmware
        // stop Spotify; this brings the launcher to the front instead (moveTaskToFront), so the music keeps playing.
        if (topPkg != null && MusicApps.isMusic(ctx, topPkg)) {
            items.add(OverlayPanel.Item("⌂", "Go to Home", "Keep ${WatchListen.appLabel(ctx, topPkg)} playing — the Home button would stop it") {
                InputSwitchService.goHome()
            })
        }
        // The music row: during Watch + Listen, or whenever a music app plays in the background of another app
        if (wl || (playingPkg != null && playingPkg != topPkg)) {
            val music = if (wl) WatchListen.musicPkg(ctx) else playingPkg
            val musicLabel = WatchListen.appLabel(ctx, music)
            // Control the music without leaving the video: Left/Right = previous/next, OK = pause/play
            musicIndex = items.size
            items.add(OverlayPanel.Item("♫", "$musicLabel music", "Reading…",
                onAdjust = { delta ->
                    TvSystem.mediaKey(ctx, if (delta < 0) "previous" else "next") {
                        // Show the new track once the music app has switched
                        Thread.sleep(1500)
                        refreshMusicRow(ctx, panel, musicIndex, ui)
                        MusicWatcher.refreshSoon(0)
                    }
                    if (delta < 0) "⏮  Previous song…" else "⏭  Next song…"
                },
                onClick = {
                    TvSystem.mediaKey(ctx, "play-pause") {
                        Thread.sleep(700)
                        refreshMusicRow(ctx, panel, musicIndex, ui)
                        MusicWatcher.refreshSoon(0)
                    }
                }))
            // Shuffle toggle (works in the background, no Spotify window)
            items.add(OverlayPanel.Item("🔀", "Shuffle", if (MusicSessions.isShuffling(ctx)) "On · OK to turn off" else "Off · OK to turn on") {
                val on = !MusicSessions.isShuffling(ctx)
                MusicSessions.setShuffle(ctx, on)
                ui { Toast.makeText(ctx, if (on) "Shuffle on" else "Shuffle off", Toast.LENGTH_SHORT).show() }
            })
            if (wl && topPkg != music) {
                items.add(OverlayPanel.Item("♪", "Change music in $musicLabel", "Pick a playlist; come back with Menu > Watch, not Home") {
                    music?.let { TvSystem.launchApp(ctx, it) }
                })
            }
        }
        if (Playlists.ids(ctx).isNotEmpty()) {
            items.add(OverlayPanel.Item("☰", "Playlists", "Your Spotify playlists and their songs") {
                showPlaylists(ctx, panel, topPkg, ui, back)
            })
        }
        if (Playlists.ids(ctx).isNotEmpty() || DjSet.running) {
            items.add(OverlayPanel.Item("🎧", "AI DJ", if (DjSet.running) DjSet.status.ifEmpty { "Playing a DJ set" } else "Mixes your playlists like a DJ") {
                showDj(ctx, panel, topPkg, ui, back)
            })
        }
        if (wl) {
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
        items.add(OverlayPanel.Item("◐", "Picture", "Mode, brightness, contrast…") { showPictureCard(ctx, panel, ui, back) })
        items.add(OverlayPanel.Item("♪", "Sound", "${SoundPresets.names[SoundPresets.current(ctx)]} · speakers and home theatre") { showSoundCard(ctx, panel, ui, back) })
        // Per-app picture/sound profile: save the current settings for this app, applied automatically next time
        if (topPkg != null && topPkg !in setOf("app.tvhome.launcher", "com.hisilicon.tvui")) {
            val label = WatchListen.appLabel(ctx, topPkg)
            if (Profiles.has(ctx, topPkg)) {
                items.add(OverlayPanel.Item("★", "Auto picture/sound: on", "For $label · OK to forget") {
                    Profiles.clear(ctx, topPkg)
                    ui { Toast.makeText(ctx, "$label profile cleared", Toast.LENGTH_SHORT).show() }
                })
            } else {
                items.add(OverlayPanel.Item("☆", "Save picture/sound for $label", "Apply these settings automatically here") {
                    Profiles.saveCurrent(ctx, topPkg) { ok ->
                        ui { Toast.makeText(ctx, if (ok) "Saved for $label" else "Couldn't read TV settings", Toast.LENGTH_SHORT).show() }
                    }
                })
            }
        }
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
        items.add(OverlayPanel.Item("☾", "Sleep timer", SleepTimer.describe()) { showSleepCard(ctx, panel, back) })
        // Also reachable from music apps, where holding Home makes the firmware close the app
        items.add(OverlayPanel.Item("❐", "Recent apps", "Switch apps or clear them all") { showRecents(ctx, panel, back) })
        items.add(OverlayPanel.Item("⚙", "All settings", "Network, apps, system") { openAllSettings(ctx) })

        panel.show("menu", "Menu", items)
        if (musicIndex >= 0) refreshMusicRow(ctx, panel, musicIndex, ui)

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

    private fun refreshMusicRow(ctx: Context, panel: OverlayPanel, index: Int, ui: (() -> Unit) -> Unit) {
        TvSystem.nowPlaying(ctx) { np ->
            ui {
                if (!panel.isShowingKind("menu")) return@ui
                val song = listOfNotNull(np?.title, np?.artist).joinToString(" · ")
                panel.setDetail(index, when {
                    np == null -> "Nothing playing. Press OK to play"
                    song.isEmpty() -> if (np.playing) "◀ ▶ previous / next · OK pause" else "Paused. Press OK to play"
                    np.playing -> "▶ $song   ◀ ▶ skip"
                    else -> "❚❚ $song   OK to play"
                })
            }
        }
    }

    /** AI DJ: start a set from the playlists, or control the one playing (see DjSet). */
    fun showDj(ctx: Context, panel: OverlayPanel, topPkg: String?, ui: (() -> Unit) -> Unit, back: (() -> Unit)? = null) {
        val self = { showDj(ctx, panel, topPkg, ui, back) }
        val items = ArrayList<OverlayPanel.Item>()
        if (DjSet.running) {
            items.add(OverlayPanel.Item("♪", DjSet.current?.title ?: "Starting…", "Now playing · ${DjSet.current?.artist ?: ""}"))
            items.add(OverlayPanel.Item("→", DjSet.next?.title ?: "Choosing…", "Next up · ${DjSet.next?.artist ?: ""}"))
            items.add(OverlayPanel.Item("⇄", "Mix now", "Go into the next song at the next bar") { DjSet.mixNow(); panel.hide() })
            items.add(OverlayPanel.Item("↻", "Different next song", "Pick another one to mix into") { DjSet.skipNext(); ui { self() } })
            items.add(OverlayPanel.Item("■", "Stop DJ", "Spotify carries on as normal") { DjSet.stop(); panel.hide() })
            items.add(OverlayPanel.Item("↺", "Restart AI DJ", "Both decks and the engine start afresh from this song") { DjSet.restart(ctx); panel.hide() })
            items.add(OverlayPanel.Item("♫", "Genres", DjMusic.genresLabel(ctx)) { showDjGenres(ctx, panel, ui, self) })
            items.add(voiceItem(ctx, self))
            items.add(dropLevelItem(ctx, panel, ui, self))
            items.add(analysisItem(ctx, self))
        } else {
            DjSet.lastSong(ctx)?.let { last ->
                items.add(OverlayPanel.Item("↺", "Restart AI DJ", "From ${last.title} · both decks start afresh") { DjSet.restart(ctx); panel.hide() })
            }
            val ids = Playlists.ids(ctx)
            fun startWith(name: String, which: List<String>) {
                // make sure every chosen playlist's song list is loaded, then start
                var waiting = which.count { Playlists.cached(ctx, it) == null }
                val go = {
                    val tracks = DjSet.tracksFrom(ctx, which)
                    if (tracks.size < 2) Toast.makeText(ctx, "That playlist needs at least two songs", Toast.LENGTH_SHORT).show()
                    else DjSet.start(ctx, name, tracks, topPkg ?: ctx.packageName)
                }
                if (waiting == 0) go() else which.filter { Playlists.cached(ctx, it) == null }.forEach { id ->
                    Playlists.load(ctx, id) { ui { if (--waiting == 0) go() } }
                }
                panel.hide()
            }
            items.add(OverlayPanel.Item("♫", "Genres", DjMusic.genresLabel(ctx)) { showDjGenres(ctx, panel, ui, self) })
            items.add(voiceItem(ctx, self))
            items.add(analysisItem(ctx, self))
            items.add(OverlayPanel.Item("🔎", "Start from a song…", "Pick one from your playlists or search Spotify") {
                panel.hide()
                ctx.startActivity(android.content.Intent(ctx, DjSearchActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            })
            if (ids.size > 1) items.add(OverlayPanel.Item("🎧", "All playlists", "One set from all your playlists") { startWith("all playlists", ids) })
            ids.forEach { id ->
                val pl = Playlists.cached(ctx, id)
                items.add(OverlayPanel.Item("♫", pl?.name ?: "Playlist", pl?.let { "${it.songs.size} songs · start a DJ set" } ?: "Start a DJ set") {
                    startWith(pl?.name ?: "your playlist", listOf(id))
                })
            }
        }
        panel.show("dj", "AI DJ", items, back = back)
    }

    /** Where songs are analysed: the Hugging Face service (the TV only mixes) or the TV itself. */
    private fun analysisItem(ctx: Context, self: () -> Unit) = OverlayPanel.Item("☁", "Analysis", DjBrain.modeLabel(ctx)) {
        if (DjBrain.configured(ctx)) DjBrain.setMode(ctx, !DjBrain.useBrain(ctx))
        self()
    }

    /** Voice drops on / off (Bizzfy Entertainment between songs, about one mix in three). */
    /** How loud the voice drops sit above the music: − / + in 1 dB steps (Back keeps it), with a test drop. */
    private fun dropLevelItem(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit) = OverlayPanel.Item(
        "🔉", "Drop level", "%+.0f dB above the music".format(DjSet.voiceOverDb(ctx))
    ) { showDropLevel(ctx, panel, ui, back) }

    fun showDropLevel(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit, focus: Int = 0) {
        val now = DjSet.voiceOverDb(ctx)
        val again = { f: Int -> showDropLevel(ctx, panel, ui, back, f) }
        val items = listOf(
            OverlayPanel.Item("🔉", "%+.0f dB above the music".format(now), "Louder or quieter from the next drop"),
            OverlayPanel.Item("−", "Quieter (−1 dB)", "") { DjSet.setVoiceOverDb(ctx, (now - 1).coerceAtLeast(-6.0)); again(1) },
            OverlayPanel.Item("+", "Louder (+1 dB)", "") { DjSet.setVoiceOverDb(ctx, (now + 1).coerceAtMost(12.0)); again(2) },
            OverlayPanel.Item("▶", "Test drop", if (DjSet.running) "A short drop over the music now" else "Start the AI DJ first") { DjSet.testDrop() }
        )
        panel.show("djdrop", "Drop level", items, selectedIndex = focus, back = back)
    }

    private fun voiceItem(ctx: Context, self: () -> Unit) = OverlayPanel.Item(
        "🎙", "Voice drops",
        when { !DjVoice.hasKey(ctx) -> "Needs the ElevenLabs key"; DjVoice.enabled(ctx) -> "On · Bizzfy Entertainment between songs"; else -> "Off" }
    ) { DjVoice.setEnabled(ctx, !DjVoice.enabled(ctx)); self() }

    /** Which genres DJ sets play: Auto (stay in the genre that's playing) or the ones you tick. Takes effect at once. */
    fun showDjGenres(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit, focus: Int = 0) {
        val chosen = DjMusic.chosenGenres(ctx).toMutableSet()
        val items = ArrayList<OverlayPanel.Item>()
        items.add(OverlayPanel.Item("A", "Auto", if (chosen.isEmpty()) "● Stays in the genre that's playing" else "Stay in the genre that's playing") {
            DjMusic.setGenres(ctx, emptySet()); showDjGenres(ctx, panel, ui, back, 0)
        })
        DjMusic.genres.forEachIndexed { i, (id, name) ->
            items.add(OverlayPanel.Item(if (id in chosen) "●" else "○", name, if (id in chosen) "Playing · OK to leave out" else "OK to add") {
                if (!chosen.remove(id)) chosen.add(id)
                DjMusic.setGenres(ctx, chosen); showDjGenres(ctx, panel, ui, back, i + 1)
            })
        }
        panel.show("djgenres", "AI DJ genres", items, selectedIndex = focus, back = back)
    }

    /** Favourite playlists; OK opens one's song list. topPkg: the app to come back to after Spotify starts a song. */
    fun showPlaylists(
        ctx: Context, panel: OverlayPanel, topPkg: String?, ui: (() -> Unit) -> Unit, back: (() -> Unit)? = null
    ) {
        val self = { showPlaylists(ctx, panel, topPkg, ui, back) }
        val ids = Playlists.ids(ctx)
        val items = ArrayList<OverlayPanel.Item>()
        // Shuffle across all playlists: pick a random one and shuffle-play it (Spotify can't mix playlists itself)
        if (ids.size > 1) {
            items.add(OverlayPanel.Item("🔀", "Shuffle all playlists", "Random songs from all of them") {
                val id = ids.random()
                SpotifyPlay.playShuffled(ctx, "spotify:playlist:$id", topPkg)
                Toast.makeText(ctx, "Shuffling ${Playlists.cached(ctx, id)?.name ?: "your music"}", Toast.LENGTH_SHORT).show()
            })
        }
        val base = items.size
        ids.forEach { id ->
            val pl = Playlists.cached(ctx, id)
            items.add(OverlayPanel.Item("♫", pl?.name ?: "Playlist", pl?.let { "${it.songs.size} songs · ◀ ▶ shuffle" } ?: "Loading…",
                onAdjust = { _ ->
                    SpotifyPlay.playShuffled(ctx, "spotify:playlist:$id", topPkg)
                    Toast.makeText(ctx, "Shuffling ${Playlists.cached(ctx, id)?.name ?: "playlist"}", Toast.LENGTH_SHORT).show()
                    null
                },
                onClick = { showSongs(ctx, panel, id, topPkg, ui, self) }))
        }
        if (items.isEmpty()) items.add(OverlayPanel.Item("–", "No playlists yet"))
        panel.show("playlists", "Playlists", items, back = back)
        // Fill in names and song counts for playlists not fetched yet
        for ((i, id) in ids.withIndex()) {
            if (Playlists.cached(ctx, id) != null) continue
            Playlists.load(ctx, id) { pl ->
                ui {
                    if (panel.isShowingKind("playlists")) {
                        panel.setDetail(base + i, pl?.let { "${it.name} · ${it.songs.size} songs · ◀ ▶ shuffle" } ?: "Couldn't load. Check the internet")
                    }
                }
            }
        }
    }

    /** A playlist's songs in small rows: Play all first, then each song (OK plays it in Spotify). */
    fun showSongs(
        ctx: Context, panel: OverlayPanel, id: String, topPkg: String?, ui: (() -> Unit) -> Unit, back: () -> Unit
    ) {
        fun render(pl: Playlists.Playlist) {
            val current = MusicWatcher.latest?.title
            val items = ArrayList<OverlayPanel.Item>()
            items.add(OverlayPanel.Item("▶", "Play ${pl.name}", "${pl.songs.size} songs · in order") {
                MusicSessions.setShuffle(ctx, false)
                SpotifyPlay.play(ctx, "spotify:playlist:${pl.id}", topPkg)
            })
            items.add(OverlayPanel.Item("🔀", "Shuffle ${pl.name}", "Random order") {
                SpotifyPlay.playShuffled(ctx, "spotify:playlist:${pl.id}", topPkg)
            })
            var playingIndex = 0
            pl.songs.forEachIndexed { i, s ->
                val now = current != null && s.title == current
                if (now) playingIndex = items.size
                items.add(OverlayPanel.Item(if (now) "♪" else "${i + 1}", s.title, s.artist) {
                    SpotifyPlay.play(ctx, s.uri, topPkg)
                })
            }
            panel.show("songs", pl.name, items, selectedIndex = playingIndex, back = back, compact = true)
        }
        val cached = Playlists.cached(ctx, id)
        if (cached != null) render(cached) else panel.show("songs", "Playlist", listOf(OverlayPanel.Item("…", "Loading songs…")), back = back)
        // Refresh from Spotify (songs get added); redraw only if the list changed
        Playlists.load(ctx, id) { pl ->
            ui {
                if (pl != null && panel.isShowingKind("songs") &&
                    (cached == null || cached.songs.map { it.uri } != pl.songs.map { it.uri })) render(pl)
            }
        }
    }

    /**
     * Recent apps (from the accessibility helper's record): OK opens an app, ◀/▶ closes just that one, Clear all
     * closes them all. Opening uses the launcher's own start, which leaves the other apps running.
     */
    fun showRecents(ctx: Context, panel: OverlayPanel, back: (() -> Unit)? = null) {
        val self = { showRecents(ctx, panel, back) }
        val recent = try { RecentApps.entries(ctx).map { it.first } } catch (_: Exception) { emptyList() }
        val items = recent.take(7).map { pkg ->
            val label = WatchListen.appLabel(ctx, pkg)
            OverlayPanel.Item(
                label.take(2).uppercase(), label, "OK open · ◀ ▶ close",
                onAdjust = { _ ->
                    TvSystem.closeApps(ctx, listOf(pkg))
                    RecentApps.remove(ctx, pkg)
                    Toast.makeText(ctx, "$label closed", Toast.LENGTH_SHORT).show()
                    // Redraw without this app, after the current key press is handled
                    android.os.Handler(android.os.Looper.getMainLooper()).post { self() }
                    null
                },
                onClick = { TvSystem.launchApp(ctx, pkg) }
            )
        }.toMutableList()
        if (items.isEmpty()) {
            items.add(OverlayPanel.Item("–", "No recent apps"))
        } else {
            items.add(OverlayPanel.Item("✕", "Clear all", "Close all ${recent.size} apps") {
                TvSystem.closeApps(ctx, recent)
                RecentApps.clear(ctx)
                Toast.makeText(ctx, "Recent apps cleared", Toast.LENGTH_SHORT).show()
            })
        }
        panel.show("recents", "Recent apps", items, back = back)
    }

    // ---------- Picture and sound cards (values read and set through TvCtl) ----------

    private val pictureModes = listOf("Standard", "Dynamic", "Soft", "User")
    private val pictureLabels = listOf("Brightness", "Contrast", "Colour", "Sharpness", "Backlight")

    private fun slider(v: Int) = "◀  $v  ▶"

    /** Read the TV's picture/sound state, then fill a card once it answers (the first time takes ~20 s). */
    private fun withTvState(ctx: Context, panel: OverlayPanel, kind: String, ui: (() -> Unit) -> Unit, fill: (Map<String, String>) -> Unit) {
        TvSystem.tvCtl(ctx, "get") { answer ->
            ui {
                if (!panel.isShowingKind(kind)) return@ui
                val state = TvSystem.parseTvState(answer)
                if (state.isEmpty()) {
                    Toast.makeText(ctx, "Couldn't read the TV's settings", Toast.LENGTH_SHORT).show()
                } else {
                    fill(state)
                }
            }
        }
    }

    /** Pick-one rows: the current one is marked and highlighted once the TV answers. */
    private fun showModeCard(
        ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, kind: String, title: String,
        modes: List<String>, stateKey: String, command: String, extra: List<OverlayPanel.Item>, back: () -> Unit
    ) {
        val items = modes.mapIndexed { i, name ->
            OverlayPanel.Item(name.take(2).uppercase(), name, if (i == 0) "Reading…" else null) {
                TvSystem.tvCtl(ctx, command, i.toString()) { answer ->
                    ui {
                        val ok = answer?.startsWith("ok") == true
                        Toast.makeText(ctx, if (ok) "$title: $name" else "Couldn't change $title", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } + extra
        panel.show(kind, title, items, back = back)
        withTvState(ctx, panel, kind, ui) { state ->
            panel.setDetail(0, null)
            val current = state[stateKey]?.toIntOrNull() ?: return@withTvState
            if (current in modes.indices) {
                panel.setDetail(current, "● Current")
                panel.select(current)
            }
        }
    }

    fun showPictureCard(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit) {
        val self = { showPictureCard(ctx, panel, ui, back) }
        showModeCard(
            ctx, panel, ui, "picture", "Picture mode", pictureModes, "picture", "picture",
            listOf(OverlayPanel.Item("⚙", "Adjust picture", "Brightness, contrast, colour…") { showPictureSettingsCard(ctx, panel, ui, self) }),
            back
        )
    }

    /** The same presets as the red button (speakers and home theatre); Custom is edited on the Equalizer card. */
    fun showSoundCard(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit, focus: Int? = null) {
        val self = { showSoundCard(ctx, panel, ui, back) }
        // Toggles redraw the card with the cursor left on the row that was changed
        val stay = { row: Int -> showSoundCard(ctx, panel, ui, back, row) }
        val current = SoundPresets.current(ctx)
        val items = SoundPresets.names.mapIndexed { i, name ->
            OverlayPanel.Item(name.take(2).uppercase(), name, if (i == current) "● Current" else null) {
                if (i == SoundPresets.CUSTOM) showEqualizerCard(ctx, panel, ui, self)
                else SoundPresets.select(ctx, i, toast = true)
            }
        } + OverlayPanel.Item("≋", "Equalizer", "Make your own (Custom)") { showEqualizerCard(ctx, panel, ui, self) } +
            OverlayPanel.Item("☾", "Night mode", if (SoundPresets.nightMode(ctx)) "On · loud scenes quieter, speech clearer" else "Off") {
                SoundPresets.toggleNight(ctx, toast = false); stay(SoundPresets.names.size + 1)
            } +
            OverlayPanel.Item("≡", "Volume levelling", if (SoundPresets.levelling(ctx)) "On · adverts and channels even out" else "Off") {
                SoundPresets.toggleLevelling(ctx); stay(SoundPresets.names.size + 2)
            } +
            OverlayPanel.Item("B", "Bass boost", SoundPresets.bassNames[SoundPresets.bassLevel(ctx)]) {
                SoundPresets.cycleBass(ctx); stay(SoundPresets.names.size + 3)
            }
        panel.show("sound", "Sound", items, selectedIndex = focus ?: current, back = back)
    }

    /** Rows adjusted with Left / Right in steps of 5 (0-100); each change is sent at once. */
    private fun showSliderCard(
        ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, kind: String, title: String,
        labels: List<String>, read: (Map<String, String>) -> List<Int>?, send: (Int, Int) -> Unit,
        extra: (IntArray) -> List<OverlayPanel.Item>, back: () -> Unit
    ) {
        val values = IntArray(labels.size) { -1 }
        val items = labels.mapIndexed { i, label ->
            // Equalizer bands are numbered 1-5; picture settings use their first letters
            val icon = if (label.first().isDigit()) (i + 1).toString() else label.take(2).uppercase()
            OverlayPanel.Item(icon, label, "Reading…", onAdjust = { delta ->
                if (values[i] < 0) null else {
                    values[i] = (values[i] + delta * 5).coerceIn(0, 100)
                    send(i, values[i])
                    slider(values[i])
                }
            })
        } + extra(values)
        panel.show(kind, title, items, back = back)
        withTvState(ctx, panel, kind, ui) { state ->
            val v = read(state) ?: return@withTvState
            v.forEachIndexed { i, x ->
                if (i < values.size) {
                    values[i] = x
                    panel.setDetail(i, slider(x))
                }
            }
        }
    }

    fun showPictureSettingsCard(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit) {
        showSliderCard(
            ctx, panel, ui, "picture_settings", "Adjust picture", pictureLabels,
            read = { s -> TvCtl.pictureSettings.map { s[it]?.toIntOrNull() ?: return@showSliderCard null } },
            send = { i, v -> TvSystem.tvCtl(ctx, "pic", TvCtl.pictureSettings[i], v.toString()) },
            extra = { listOf(OverlayPanel.Item("☰", "More TV picture & sound options", "The TV's own menu") { openTvMenu(ctx) }) },
            back = back
        )
    }

    /** Custom preset: Left / Right moves a band 1 dB (-12 to +12); each change is heard at once. */
    fun showEqualizerCard(ctx: Context, panel: OverlayPanel, ui: (() -> Unit) -> Unit, back: () -> Unit) {
        fun db(mB: Int) = "◀  ${if (mB > 0) "+" else ""}${mB / 100} dB  ▶"
        val levels = SoundPresets.customLevels(ctx)
        val items = SoundPresets.bandLabels.mapIndexed { i, label ->
            OverlayPanel.Item((i + 1).toString(), label, db(levels[i]), onAdjust = { delta ->
                levels[i] = (levels[i] + delta * 100).coerceIn(-1200, 1200)
                SoundPresets.setCustomBand(ctx, i, levels[i])
                db(levels[i])
            })
        } + OverlayPanel.Item("↺", "Reset to flat", "All bands to 0 dB") {
            SoundPresets.resetCustom(ctx)
            showEqualizerCard(ctx, panel, ui, back)
        }
        panel.show("equalizer", "Equalizer (Custom)", items, back = back)
    }

    fun showSleepCard(ctx: Context, panel: OverlayPanel, back: () -> Unit) {
        val choices = listOf(0, 15, 30, 45, 60, 90, 120)
        val items = choices.map { m ->
            OverlayPanel.Item(if (m == 0) "✕" else m.toString(), if (m == 0) "Off" else "$m minutes") {
                SleepTimer.set(ctx, m)
                Toast.makeText(ctx, if (m == 0) "Sleep timer off" else "The TV will sleep in $m minutes", Toast.LENGTH_SHORT).show()
            }
        }
        panel.show("sleep", "Sleep timer", items, back = back)
        SleepTimer.minutesLeft()?.let { left ->
            val i = choices.indexOfFirst { it >= left }.takeIf { it > 0 } ?: 0
            panel.setDetail(i, "● $left min left")
            panel.select(i)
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

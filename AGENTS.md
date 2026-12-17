# Bizzfy TV: project handover

Drop this file in the repo root. opencode reads AGENTS.md automatically.

## What this is
A custom Google-TV-style Android TV launcher for the owner's home TV, plus an opening logo (boot/launch animation) and an AI DJ feature.

- App name: **Bizzfy TV** (formerly "TV Home")
- Package: `app.tvhome.launcher` (unchanged by the rebrand)
- Repo: `Bettbizz/tvhome`
- Build: GitHub Actions (no local Android toolchain assumed)

## Home styles (all in the one HOME activity)
`home_style` in `SharedPreferences` "tvhome": `aurora` (default), `classic`, `orbit`.
Switch from Menu / the logo button → *Home style*. Orbit is the dial design rebuilt from
`docs/designs/orbit.html`; see `docs/orbit-handover.md` for its wiring and remote-key map.
There is no separate "Glow" home style in the code; Aurora and Classic are the other two.

## Streaming app: Bizflix (Aurora + Orbit)
`app.bizflix.tv` is the TV's streaming app. Aurora and Orbit are wired to it: trending tiles open the exact
title (`DetailsActivity` extras), Continue sees Bizflix's Continue Watching, Live 24/7 opens
`Channels247Activity`, live channels tune straight in (`PlayerActivity` + `queryOverride` = `PROVIDER:index`),
sports opens `SportsActivity`, search opens Bizflix search. Its screens are not exported, so they start with
`su 0 am start` through the launcher's adb shell (`BizflixContent.kt`). Brody's TV and MovieBox are fallbacks;
Classic keeps MovieBox.

## Target device
- Vitron Android 12 TV
- Address on home network: `192.168.3.9:5555`
- Controlled over ADB from a Windows PC using PowerShell
- Install/test flow: build APK in Actions, download, `adb connect 192.168.3.9:5555`, `adb install -r <apk>`

## Apps the launcher must handle
- MovieBox (`com.community.mbox.tv`)
- YouCine / PlayFy
- TizenTube (used as the main YouTube)
- Spotify

## Launcher layout and decisions
- Rows include Trending and Your apps.
- **Favorites row** goes between Trending and Your apps. It is filled by long-pressing an app.
- **Recently installed apps (open issue):** newly downloaded apps currently show up only in the apps section under Settings. They must also appear in the "More" section of the apps row at the bottom of the launcher, and they must be addable to the Favorites row (long-press). Likely fix: make the launcher's app list query all launchable apps (including Android TV leanback launcher entries and normal launcher entries), refresh it on package install/remove broadcasts, and make sure the Favorites long-press works on every item in "More".
- **Trending source change (Brody's TV):** the Trending row currently pulls from MovieBox. Switch the source to **Brody's TV**. Behaviour required: selecting a movie in Trending must open **that specific movie's page inside Brody's TV**, not the Brody's TV home screen. This is exactly how it works today when the TV app is set to MovieBox (selecting a trending title opens that title's page in MovieBox). Reproduce the same for Brody's TV.
  - Package name and deep-link scheme for Brody's TV are unknown. Find them on the TV: `adb shell pm list packages | findstr -i brody`, then `adb shell dumpsys package <pkg>` and inspect the activities' intent filters (scheme/host/path, extras) for a movie-detail intent. Test with `adb shell am start -a android.intent.action.VIEW -d "<uri>" <pkg>`.
  - Study how the existing MovieBox deep link is built in the launcher code and mirror that structure (a per-provider adapter: fetch trending list, build detail intent).
  - Keep the "TV app" setting so the user can still switch between MovieBox and Brody's TV.
  - If Brody's TV has no detail deep link, report that to the owner with the evidence before using a fallback (e.g. open the app plus search for the title).
- **Brody's TV 24/7 channels on the home screen:** Brody's TV has many 24/7 channels. They should appear on the homepage among the top rows without making the launcher feel crowded. Options being considered (owner to choose, default is A + B):
  - A. One compact "Live 24/7" row directly under the hero/Trending, showing only 8 to 10 channel tiles (small, wide thumbnails) with a "See all" tile at the end that opens the full channel list.
  - B. Smart ordering: the row shows the owner's most-watched and last-watched channels first, so the many channels collapse to what they actually use.
  - C. Category chips (Movies, Series, Kids, Sports, Music, Cartoons) as a single focusable strip, with the row below changing as the chip focus moves.
  - D. A "Live now" hero tile in the hero area that cycles through a few channels, with a dedicated Live screen reached from one tile.
  - E. Favorites for channels: the same long-press to favorite behaviour as apps, so the owner pins the few channels they love into the row.
  - Rule: at most one extra row on the home screen. Everything else lives behind "See all".
  - Each channel tile should deep link straight into that channel playing, same approach as the movie deep links.
- **UI redesign (pending owner choice):** the owner wants the home UI redone to be minimalistic but still premium. Ten visual options were shown in a design artifact called "Bizzfy TV Home Options"; the owner will say which one to build (see the owner's choice appended below once made).
- Style: the owner loves premium, fun UI. Keep visuals polished, minimal and refined, not stock.

## Trending source: switch from MovieBox to Brody's TV (new task)
- Trending currently comes from MovieBox. Switch it to Brody's TV.
- Required behaviour: selecting a tile opens **that exact movie's page** inside Brody's TV, never its home page. This is how MovieBox already behaves from the launcher.
- Brody's TV has no public docs for deep links. Find the entry points on the TV itself:
  1. Package name: `adb shell pm list packages | findstr -i brody`
  2. Intent filters: `adb shell dumpsys package <package> | findstr -i -A3 "scheme host path Activity"`
  3. Try candidate links: `adb shell am start -a android.intent.action.VIEW -d "<scheme>://<host>/..." <package>`
  4. Also check exported activities and extras (`adb shell cmd package resolve-activity --brief <package>`) in case it takes a movie ID as an intent extra instead of a URL.
  5. Watch `adb logcat` while opening a movie by hand in Brody's TV to see what ID and activity it uses.
- Reuse the same approach the launcher uses for MovieBox (`com.community.mbox.tv`): build an explicit intent for the exact movie.
- Open question: where does the launcher get Brody's TV's movie list and IDs from (the app's own API, or a feed)? Work this out from the app's network calls first. If no ID-based deep link exists, report it clearly instead of faking it with the home page.
- Fallback if deep links are impossible: tell the owner before building anything that scrapes or automates the app's UI.

## 24/7 channels on the home screen (new task)
Goal: show Brody's TV 24/7 channels on home without making it feel crowded. There are many channels, so never show them all on home.
Recommended pattern:
- One compact "Live 24/7" row of 5 to 6 category tiles (Action, Comedy, Kids, Sitcoms, Sports, then "All channels"), not individual channels.
- Selecting a tile opens a full-screen channel grid for that category. Selecting a channel tunes straight in (same deep-link approach as movies).
- Remember the last 3 channels watched and show them first in the row.
- Optional: favorite channels, using the same long-press as apps.
- Do not auto-play or animate previews on home.
See the design canvas "Bizzfy TV Home Options" for how this looks in each of the 10 layouts.

## UI redesign
The owner asked for a minimalist but still premium look and is choosing from 10 options on the design canvas. Wait for their pick before restyling. Keep the premium, fun feel they like. Large text (at least 16sp equivalent on a TV), clear focus rings, D-pad friendly.

## Opening logo
Status: **not built yet** (verified against the tree on 2026-12-15). There is no splash screen, no
launch animation and no boot asset anywhere: `res/` holds only `drawable/ic_launcher.xml`,
`drawable-nodpi/profile_logo.png` (the round Bizzfy logo used by the profile button),
`values/strings.xml`, `values/styles.xml`, `xml/input_switch_service.xml`; `assets/` holds only
`party.html` and `remote.html`; `Theme.TvHome` (styles.xml) sets `windowBackground` to plain black, so
at cold start the screen is black until `MainActivity.onCreate` finishes building the layout.
`TvHomeApp.onCreate` only starts helper keepers (SelfRepair, ARC keeper, MusicWatcher,
TailscaleKeeper, WifiKeeper) — nothing that draws a logo. So today "opening logo" means "black
screen for a moment".

Two ways to build it (owner to pick):
- **A. In-app launch animation (default, deliverable from this APK).** A full-screen animated Bizzfy
  logo drawn over `MainActivity` on cold start, fading/cutting to the home UI after ~2 s. Self-contained,
  no root, no firmware file, ships with the normal Actions build. Watch out: the launcher is
  `launchMode=singleTask` and stays resident, so the animation must play **only on a real cold start**
  (process start), not on every `onResume` from another app, or switching inputs will feel slow.
- **B. Real firmware boot animation (`/system/media/bootanimation.zip`).** The TV is rooted (`su 0` is
  already used by `TvCtl`/`DjEngine`), so a `bootanimation.zip` (part0/*.png + `desc.txt`) can be
  pushed to `/system/media` and the firmware's bootanim service restarted. Shows from power-on rather
  than from launcher start, but it is device-specific, replaces the stock animation, and has to be
  re-applied after a firmware update — keep the file + the exact `adb` commands in `docs/` if built.

Whichever is chosen, keep the artwork out of git if it is large; a few PNGs are fine.

## AI DJ
Status: **built and wired** (Menu → AI DJ). It is much more than "voice between songs": it picks the
songs and mixes them live on two decks, with optional spoken drops.

What it does
- **Two real decks, one TV.** Deck A is the normal Spotify TV app; deck B is a second copy of Spotify
  in a hidden Android user (`DjDeck`, user 10, second Spotify account). `DjEngine` is launched as root
  through `app_process` (`su 0 sh -c 'CLASSPATH=<apk> exec app_process ... DjEngine <uidA> <uidB>'`,
  `DjSet.kt`) and owns an audio policy that takes both Spotifys off the mix and replays them through its
  own `AudioTrack`, so it can beatmatch and crossfade the two, with sound presets/ARC still applied.
- **Song picking** (`DjMusic`, `DjSource`, `DjStyle`, `DjRiddim`): no playlists — a set grows from the
  song you start with and the artists related to it. Tempo (beatmatch), energy (a set that builds and
  breathes), genre/style and era all come from **Deezer's** public catalogue (Spotify no longer gives
  new apps tempo/energy/related artists); style tags come from **MusicBrainz**. Reggae/dancehall songs
  on a riddim are juggled 3–5 songs deep (`DjRiddim`). Emotional "energy" is measured on the TV from
  Deezer's 30 s preview (`DjEnergy`), chorus positions from time-synced **LRCLIB** lyrics (`DjLyrics`).
- **Changeovers**: each song gets its own random changeover point (about a minute in to three quarters
  through); 10 s before it the next song starts silently on the free deck, is beatmatched, then blended
  (long/quick, some with a bass swap).
- **Voice drops** (`DjVoice`): radio-presenter lines ("That was … coming up … it's 9:15. Bizzfy
  Entertainment.") via **ElevenLabs**, two neutral voices + one Jamaican-leaning voice for reggae/
  dancehall/riddim. Pieces are recorded once and cached in `files/voice`; new lines use the cheaper
  Flash model and stop near the free monthly allowance, after which only cached pieces play. About one
  mix in three gets a drop.
- **Screensaver face "DJ decks"** (`DjScreenView`, option 4): one analog dial per deck, thick hand =
  progress through the song, thin coloured hand = one sweep per bar; song, artist, BPM and time left.
- **Start from one song**: `DjSearchActivity` (recents, last 20, `dj_recent`) + the phone remote.

Off-TV "brain" (`brain/`, a free Hugging Face Space, Gradio app): `aidj.py`/`app.py`/`beats.py`/
`songpool.py`/`riddims.py`/`facts.py`/`morning.py` do the heavy analysis (tempo, key, energy, genre,
choruses, riddim songs) so the 1 GB TV only mixes; results are written into the same prefs the TV's own
analysis uses (`dj_music`, `dj_energy`, `dj_key`, `dj_lyrics`) and anything the brain can't answer is
worked out on the TV (`DjBrain.kt`).

Keys / services (never commit them — the `MusicCmdReceiver` broadcast sets them at runtime)
- `am broadcast -n app.tvhome.launcher/.MusicCmdReceiver --es voiceKey <ElevenLabs API key>` (or `""` to clear)
- `am broadcast -n app.tvhome.launcher/.MusicCmdReceiver --es brainUrl https://<space>.hf.space --es brainKey <key>`
- `--es djTest spotify:track:<id> [--ei djCue <ms>]` runs the two-song transition test (`DjTest.kt`).
- Services used: Spotify Connect (two accounts), Deezer, MusicBrainz, LRCLIB, ElevenLabs, the HF Space brain.

To check state: DJ lines are logged under tag `TvDj`
(`adb logcat -d -t 300 -s TvDj`), and both Spotify accounts show up as Connect devices. The
launcher's own settings live in `/data/data/app.tvhome.launcher/shared_prefs/tvhome.xml`
(`dj_music`, `dj_energy`, `dj_key`, `dj_lyrics`, `dj_style`, `dj_recent`, `dj_riddim_cache`). Keys are
never committed and never baked into the APK.

## Working rules from the owner
- Owner is technical (networking, ISP). Skip basic explanations, give exact commands.
- Windows + PowerShell for anything run on their PC.
- Always give a way to test on the TV (the exact adb commands).

## Keep tool output small (context budget)
Never dump raw `adb logcat` or a full Gradle build log into the conversation; they are huge and blow up
the context window. Always filter before showing output:
- `adb logcat` — errors and package-specific lines only:
  - Errors/warnings: `adb logcat *:E` (add `*:W` when needed)
  - One app: `adb logcat --pid=$(adb shell pidof -s app.tvhome.launcher)`
  - Tagged lines: `adb logcat -s <TAG>`
  - Bounded + grepped: `adb logcat -d -t 500 | Select-String -Pattern "app.tvhome.launcher|AndroidRuntime|FATAL"`
  - Prefer a bounded snapshot (`-d -t <n>`) over following the live stream.
- Gradle — error/failure lines only:
  - `.\gradlew assembleDebug --console=plain 2>&1 | Select-String -Pattern "error:|e: |FAILURE|What went wrong|Execution failed"`
  - Add `-q` for quiet output; never paste the whole log or download/progress spam.
- If a filter hides the cause, narrow it (add a tag or raise the line count) instead of printing everything.

## Next steps
1. ~~Read the repo to confirm what is actually implemented for the launcher, logo and DJ.~~ **Done.**
2. ~~Update the TO FILL IN sections above with real status.~~ **Done** (Opening logo / AI DJ above).
3. **Favorites row + recently installed apps.** The code is already there in all three home styles
   (details in "Recently installed apps" above): Classic/Aurora have a Favorites row + "More apps"
   panel, Orbit has `onAppLongPress`, and the app list is rebuilt on package broadcasts. What is left is
   to **verify on the TV** that a freshly installed app appears in "More" and is favouritable; if it
   does not, the suspect is `targetSdk = 31` package visibility, and the fix is to add
   `<uses-permission android:name="android.permission.QUERY_ALL_PACKAGES"/>` (launchers are an allowed
   use, and this app is sideloaded, not on Play).
4. **Opening logo** — pick A or B (above); A is the default. **AI DJ** — already built (above); only
   tuning/verification is left, not a build.

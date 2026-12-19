# Launcher slimming plan (v1, 2026-12-19)

Contract with Bizflix: see `E:\bizflix-src\docs\rebuild-plan.md`.
Keep PiP mirror for Bizflix only. No root/adb/XML/accessibility scraping for Bizflix.

## Keep (unchanged or trimmed)

- `StreamRelay.kt`, PlayInfo receiver in `InputSwitchService.kt`, PiP card in
  `OrbitHomeView.kt` + `MainActivity.kt` (`refreshOrbitPip`, `returnToPip`, `dismissPip`,
  `SET_POSITION`).
- Minimal `InputSwitchService.kt`: Home/remote key filtering, window-state foreground
  detection, menu/recents/volume overlays, screensaver, music chip, profiles, recent apps.
  Remove: catalog node scanning, `Tapper` hooks, `BizflixContent.scanPlayer`, node clicking.
- AI DJ stack (`Dj*`, `MusicWatcher`, `MusicSessions`, `SpotifyApi`, `NowPlayingDream`,
  `DjScreenView`, `DjSearchActivity`, `Karaoke`, `Party`), `SoundPresets`, `Profiles`,
  `RecentApps`, `RemoteButtons` (drop MovieBox slot), `PhoneRemote`, `TvCtl`, `TvSystem`
  (trim Bizflix helpers only), `Updater`, `SelfRepair`, `Housekeeping`, `WifiKeeper`,
  `TailscaleKeeper`, boot/logo/screensaver bits.
- `OrbitHomeView.kt` — rows rebuilt from Bizflix provider (continue, trending, live 24/7,
  apps, favourites); no MovieBox/Brody rows.
- `MainActivity.kt` — Orbit host; hero/continue from provider; menu items for Bizflix
  contract; remove MovieBox/Brody/PlayFy/YouCine/ChannelsActivity code paths.

## Replace

- `BizflixContent.kt` → `BizflixContract.kt`: explicit intents to `RouterActivity` /
  `PlayerActivity`, `PLAY_INFO` receiver constants, provider query client.
- `MainActivity.kt` — PiP + provider rows kept; legacy branches deleted.
- `InputSwitchService.kt` — minimal accessibility service.
- `TvMenus.kt` — keep system/DJ/Bizflix items; drop MovieBox/PlayFy/YouCine.

## Delete

- `AppCatalog.kt`, `Tapper.kt` (accessibility scraping/auto-tap)
- `MovieBoxApi.kt`, `MovieBoxHistory.kt`, `BrodyContent.kt`, `ChannelsActivity.kt`
- `LiveScores.kt`, `Pins.kt`, `Reminders.kt` (PlayFy/MovieBox-only features)
- `ENTER_PIP` broadcast, `topIsBizflixPlaying` system-PiP branch
- `su 0 am start`, `su 0 cat bizflix_library.xml`, `am stack list` in the Bizflix path
- `AppCatalog`-driven rows and `scanPlayer` / node-tree walking in accessibility code

## Phases

1. Add `RouterActivity` + `LibraryProvider` in Bizflix (P2), keep old screens working.
2. Switch `BizflixContent` to intents + provider queries; remove root/XML; verify PiP on TV.
3. Delete scraping files and call sites; trim `InputSwitchService`; verify Home/PiP/menus.
4. Orbit-only cleanup (owner confirmed: drop Aurora and Classic; keep Orbit only).
5. Rebuild Bizflix home/detail/search on provider layer (separate repo plan).

## Status (2026-12-19)

- **P2/P3 done**: `BizflixContent.kt` uses only `RouterActivity` intents + `LibraryProvider`
  content queries + PiP broadcasts. No `su`, adb, XML file reads or accessibility scraping in
  the Bizflix path.
- **P4 done**: scraping files deleted; `InputSwitchService` trimmed to key/window/overlay
  functions; PiP receiver (`PLAY_INFO` / `left_*` prefs) kept.
- **P5 done**: Orbit-only. Removed Aurora/Classic branches, hero cycler, old rows, MovieBox/
  Brody/PlayFy/YouCine flows, pins, reminders, live scores. Settings shows Trending strip /
  Launcher updates / More only. Added `QUERY_ALL_PACKAGES` for newly installed apps on
  targetSdk 31.
- TV smoke test on Vitron (launcher `app-debug.apk`): Orbit home, Apps grid (26 apps),
  Settings, More panel and D-pad focus all verified; fixed settings row activation firing on
  key-down (opened a panel and immediately activated its first item).
- Pending: Bizflix contract/PiP/resume test with a CI-signed Bizflix APK; second TV.

## Verification

- Build both repos (CI or local `:app:compileDebugKotlin` / `:app:assembleDebug`).
- TV: install both; play a Bizflix title; Home → PiP card appears and plays; OK resumes;
  Back dismisses; SET_POSITION resumes at card position.
- `SELECT-STRING` launcher sources: no `su 0`, no `bizflix_library.xml`, no `AppCatalog`,
  no `MovieBox`, no `BrodyContent` outside removed files.
- Filtered logs only (`TvHome`, `app.tvhome.launcher`, `app.bizflix.tv`).

# Bizzfy Player

A native Android TV player. `app.tvhome.player`, ExoPlayer (Media3) hardware playback,
no WebView video decoding, no stream extraction.

It plays sources **you** give it:

- **IPTV playlist** — M3U/M3U8 URL, with an XMLTV guide for now/next, groups and favourites.
- **Anything that is a direct stream URL** — HLS, DASH, MP4 (pushed over adb or from a playlist).
- **A browser tab** — a plain WebView you point at a site. It does not sniff or extract streams.

Next phases (in this order): Jellyfin/Plex/Emby, SMB/USB library with TMDB artwork, and
free ad-supported channels.

## Build

GitHub Actions only, no local Android toolchain:

1. Actions → **Bizzfy Player APK** → *Run workflow* (or push anything under `player/`).
2. Download the `bizzfy-player-apk` artifact.

Locally:

```powershell
gh run list --workflow "Bizzfy Player APK" --limit 3
gh run download <run-id> -n bizzfy-player-apk
```

## Install and test on the TV

```powershell
adb connect 192.168.3.9:5555
adb install -r bizzfy-player.apk
adb shell am start -n app.tvhome.player/.MainActivity
adb logcat -s BizzfyPlayer BizzfyBrowser
```

### Configure without the remote

```powershell
adb shell am start -n app.tvhome.player/.MainActivity `
  --es playlist "http://your-provider/get.php?username=...&password=...&type=m3u_plus" `
  --es epg "http://your-provider/xmltv.php?username=...&password=..."
```

That saves the URLs on the TV and refreshes immediately. The same URLs can be typed in
Settings with the on-screen keyboard.

### Play one stream directly

```powershell
# HLS
adb shell am start -n app.tvhome.player/.MainActivity --es play "https://example.com/live/index.m3u8" --es name "Test channel" --ez live true
# a file, so resume works
adb shell am start -n app.tvhome.player/.MainActivity --es play "https://example.com/movie.mp4" --es name "Test movie" --ez live false
```

### Open the browser tab

```powershell
adb shell am start -n app.tvhome.player/.BrowserActivity --es url "https://www.google.com/tv"
```

## What to check on the TV

| Check | How |
|---|---|
| Playlist loads | Settings → Reload playlist → "N channels loaded" |
| Guide matches | Guide screen should show now/next; if empty, playlist `tvg-id` and XMLTV `channel id` differ |
| Hardware decode | Settings → "This TV" block lists HW/SW per codec |
| Live channel | Home or Live TV → OK → plays within a couple of seconds |
| Resume | Play a file, back out at ~2 min, Home shows "Continue watching" |
| Favourites | Hold OK on a channel, it appears in Home → Favourites |
| Remote in browser | MENU opens the address bar; D-pad moves between links |

## Remote mapping

| Screen | Keys |
|---|---|
| Home / Live / Guide | D-pad move, OK play, long OK favourite (channels) or forget (resume) |
| Settings | OK edits a field with the on-screen keyboard |
| Player | OK = controls, back = exit (position saved) |
| Browser | MENU = address bar, back = page back, then exit |

## Not in this build on purpose

- No scraping of film/TV sites, no stream extraction, no referer spoofing to beat a CDN.
- No automated logins to third-party services.

Those are the parts of the "all-in-one" apps that get a box blacklisted and a repo taken
down. Everything else (playlist, guide, resume, favourites, browser, hardware decoding)
is here and behaves the way a TV app should.

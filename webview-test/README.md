# WebView Test (separate app)

A throwaway Android TV app that loads one web page in a WebView to find out whether an
embed player is usable on the Vitron TV with a remote. It is a separate Gradle build from
the launcher: nothing here is compiled into `tvhome`, and `build.yml` ignores it.

Package `app.tvhome.webtest`, minSdk 24, targetSdk 34, compileSdk 34, AGP 8.2.2, Kotlin 1.9.22.

## What it does

- Loads `START_URL` (in `MainActivity.kt`) with JavaScript, DOM storage and autoplay enabled.
- Refuses pop-up windows, and blocks top-level navigation to any host outside `ALLOWED_HOSTS`.
- Handles fullscreen video; Back leaves fullscreen, then goes back in the page, then exits.
- Sends a desktop UA so the site serves a normal player layout instead of a mobile one.
- Allows mixed content and cleartext, because the ad/media sub-resources are plain http.
- Reports everything it sees, on logcat (tag `WebTest`) and in a corner overlay on screen:
  blocked navigations, refused pop-ups, keys the remote sends, every key that reaches the
  page, video `paused/readyState/currentTime/size/volume`, media errors.

## Build

Locally: open this folder in Android Studio (first sync generates the Gradle wrapper), then
Build -> Build APK. Or from CI: Actions -> "WebView test APK" -> Run workflow, download the
`webtest-apk` artifact.

## Install and test

```powershell
adb connect 192.168.3.9:5555
adb install -r "<path to>\webtest.apk"
adb logcat -c
adb logcat -s WebTest
```

Then open "WebView Test" from the TV app row and work through the checklist:

1. The page loads (overlay stays hidden, or shows `nav vidnest.fun`).
2. The play button can be reached and started with the remote.
3. Video plays with sound.
4. Fullscreen works and Back returns from it.
5. How many pop-ups or redirects got through (`blocked N`, `popup N` in the overlay).
6. Whether the page is usable at all with the remote.

`chrome://inspect` on the PC can attach DevTools to the WebView, since
`setWebContentsDebuggingEnabled(true)` is set.

To test another title, change `START_URL` and rebuild.

## Known unknowns

Nothing here has been confirmed on the TV yet. The open risks are whether the player starts
at all, whether the remote's OK/Enter reaches the play button (the focus-into-iframe and
auto-focus-first-control steps are guesses), fullscreen/Back behaviour, and whether the
Vitron's WebView decodes the streams smoothly.

## Scope

Single WebView only: no scraping, no stream extraction, no native playback. The sites are
unlicensed, so this stays a private test.

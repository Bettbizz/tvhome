# TV Home: a light iOS-style launcher for your Vitron TV

Rounded app tiles, a clock, D-pad focus highlight, long-press OK to pin apps to the front.
It is an extra app: your original launcher stays installed and can be restored at any time.

## 1. Build the APK on GitHub (free, about 4 minutes)
You need a GitHub account (you sign in yourself) and Git for Windows.

1. On github.com create a new empty repository named `tvhome` (private is fine).
2. In PowerShell, inside this folder:
   ```
   git init
   git add .
   git commit -m "TV Home launcher"
   git branch -M main
   git remote add origin https://github.com/YOUR-USERNAME/tvhome.git
   git push -u origin main
   ```
3. Open the repo's **Actions** tab. The "Build APK" run starts by itself. When it's green, open it and download **tvhome-apk** under Artifacts (a zip containing `tvhome.apk`).
   Optional: `git tag v1.0` then `git push origin v1.0` also publishes `tvhome.apk` as a release in your own repo.

If the run turns red, open it, copy the red error text, and paste it to me.

## 2. Put it on the TV (commands run from this folder)
```
$env:TV = "192.168.3.9:5555"
.\tvctl.ps1 backup                       # only if you have not backed up today
.\tv-launcher.ps1 install .\tvhome.apk   # install only; nothing changes yet
.\tv-launcher.ps1 preview                # look at it on the TV
.\tv-launcher.ps1 default                # happy? make it the Home screen
```

## 3. Undo
```
.\tv-launcher.ps1 restore                # original launcher is Home again
.\tvctl.ps1 undo                         # also removes TV Home (and undoes everything else)
```
Note: the vendor firmware may hard-wire the Home key. If pressing Home still shows the old launcher, TV Home is still reachable with `.\tv-launcher.ps1 preview`; tell me and we'll look.

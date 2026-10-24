# tv-launcher.ps1 - install / preview / activate / restore the TV Home launcher. Every step is reversible.
# Needs: $env:TV = "192.168.3.9:5555" and a backup made with tvctl.ps1 (so undo.txt exists).
# Usage:
#   .\tv-launcher.ps1 install .\tvhome.apk   # installs the app (does NOT make it default)
#   .\tv-launcher.ps1 preview                # opens it on the TV so you can look
#   .\tv-launcher.ps1 default                # makes it the Home screen (saves the original first)
#   .\tv-launcher.ps1 restore                # puts the original launcher back
param([Parameter(Position=0)][string]$Cmd = "help", [Parameter(Position=1)][string]$Arg)

$BK  = if ($env:TV_BACKUP_DIR) { $env:TV_BACKUP_DIR } else { Join-Path $HOME "tv-backup" }
$PKG = "app.tvhome.launcher"
$ACT = "$PKG/.MainActivity"
if (-not $env:TV) { Write-Host '$env:TV is not set. Run: $env:TV = "192.168.3.9:5555"' -ForegroundColor Red; exit 1 }
$S = @("-s", $env:TV)

function Say($m) { Write-Host "[$(Get-Date -Format HH:mm:ss)] $m" -ForegroundColor Cyan }
function Latest {
  $f = Join-Path $BK "latest"
  if (-not (Test-Path $f)) { Write-Host "No backup yet. Run: .\tvctl.ps1 backup" -ForegroundColor Red; exit 1 }
  (Get-Content $f -Raw).Trim()
}
function AddUndo($line) { Add-Content -Path (Join-Path (Latest) "undo.txt") -Value $line }
function CurrentHome {
  $out = & adb @S shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>$null
  $last = ($out | Where-Object { $_ -match '/' } | Select-Object -Last 1)
  if ($last) { "$last".Trim() }
}

switch ($Cmd) {
  "install" {
    if (-not $Arg -or -not (Test-Path $Arg)) { Write-Host "usage: .\tv-launcher.ps1 install path\to\tvhome.apk"; exit 1 }
    Latest | Out-Null
    Say "adb install -r $Arg"
    & adb @S install -r $Arg
    AddUndo "pm uninstall $PKG"
  }
  "preview" {
    Say "adb shell am start -n $ACT"
    & adb @S shell am start -n $ACT
  }
  "default" {
    Latest | Out-Null
    $cur = CurrentHome
    if (-not $cur) {
      Write-Host "Could not read the current Home app. Run this and paste me the output:" -ForegroundColor Yellow
      Write-Host "  adb -s $env:TV shell cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
      exit 1
    }
    if ($cur -like "$PKG/*") { Write-Host "TV Home is already the default."; exit 0 }
    Set-Content (Join-Path $BK "original_home.txt") $cur
    AddUndo "cmd package set-home-activity $cur"
    Say "original Home saved: $cur"
    Say "adb shell cmd package set-home-activity $ACT"
    & adb @S shell cmd package set-home-activity $ACT
    Say "adb shell input keyevent KEYCODE_HOME"
    & adb @S shell input keyevent KEYCODE_HOME
  }
  "restore" {
    $f = Join-Path $BK "original_home.txt"
    if (-not (Test-Path $f)) { Write-Host "No saved original Home found at $f" -ForegroundColor Red; exit 1 }
    $orig = (Get-Content $f -Raw).Trim()
    Say "adb shell cmd package set-home-activity $orig"
    & adb @S shell cmd package set-home-activity $orig
    & adb @S shell input keyevent KEYCODE_HOME
  }
  default {
    Write-Host "install <apk> | preview | default | restore"
  }
}

# Starts (or restarts) AudioDrop microphone injection on a USB/wireless-ADB connected phone.
#
#   .\tools\inject.ps1                      # target apps from the phone UI
#   .\tools\inject.ps1 -Package com.tencent.mm
#   .\tools\inject.ps1 -Uid 10234
#   .\tools\inject.ps1 -Pair 192.168.1.23:37123 123456 -Connect 192.168.1.23:37000
#   .\tools\inject.ps1 -Log                 # also dump the phone-side log
#
# Wireless: on the phone open Developer options → Wireless debugging (same Wi-Fi), use "Pair device
# with pairing code" once with -Pair, then -Connect (the Wireless debugging port, not the pairing port). After that a plain
# -Connect is enough, no cable at all.
#
# The injection command is the one the Injection page shows. It must run against the *already running*
# app, because InjectRuntime (and the PCM stream tapped by AudioPlayer) is a plain static: hence
# `--no-restart`. The app is started here if it is not running yet.

param(
    [string]$Uid = "",
    [string]$Package = "",
    [string]$Pair = "",
    [string]$PairCode = "",
    [string]$Connect = "",
    [switch]$Log
)

$ErrorActionPreference = 'Stop'
$pkg = 'io.github.mkckr0.audio_share_app'

function Find-Adb {
    $local = Join-Path $PSScriptRoot '..\.toolchain\android-sdk\platform-tools\adb.exe'
    if (Test-Path $local) { return (Resolve-Path $local).Path }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "adb not found. Expected .toolchain\android-sdk\platform-tools\adb.exe or adb in PATH."
}

$adb = Find-Adb

if ($Pair -and $PairCode) {
    Write-Host "pairing $Pair"
    & $adb pair $Pair $PairCode
}
if ($Connect) {
    Write-Host "connecting $Connect"
    & $adb connect $Connect
}

$devices = & $adb devices | Select-String 'device$'
if (-not $devices) {
    Write-Host "No ADB device. Enable USB debugging (or wireless debugging) and reconnect." -ForegroundColor Red
    exit 1
}

if ($Package) {
    $line = & $adb shell cmd package list packages -U 2>$null | Select-String -SimpleMatch "package:$Package "
    if (-not $line) {
        Write-Host "Package $Package is not installed on the phone." -ForegroundColor Red
        exit 1
    }
    $Uid = ($line.Line -replace '.*uid:(\d+).*', '$1').Trim()
    Write-Host "package $Package -> uid $Uid"
}

$pid0 = (& $adb shell pidof $pkg 2>$null | Out-String).Trim()
if (-not $pid0) {
    Write-Host "AudioDrop is not running; starting it (injection needs the app process alive)."
    & $adb shell am start -n "$pkg/.ui.MainActivity" | Out-Null
    Start-Sleep -Seconds 5
    $pid0 = (& $adb shell pidof $pkg 2>$null | Out-String).Trim()
    if (-not $pid0) { Write-Host "Could not start AudioDrop." -ForegroundColor Red; exit 1 }
}
Write-Host "AudioDrop pid $pid0"

$cmd = "am instrument -w --no-restart "
if ($Uid) { $cmd += "-e uid $Uid " }
$cmd += "$pkg/$pkg.inject.InjectInstrumentation"

Write-Host "> adb shell $cmd" -ForegroundColor DarkGray
$out = & $adb shell $cmd.Split(' ') 2>&1
$out | Select-Object -First 20

Write-Host ""
if ($Log) {
    & $adb logcat -d -s ADInject:V Injector:V InjectRuntime:V 2>&1 | Select-Object -Last 30
} else {
    Write-Host "Watch the 注入 page on the phone for 已生效 / 已送入. Stop with its 停止注入 button." -ForegroundColor Green
}

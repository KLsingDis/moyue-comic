#requires -Version 5.1
<#
  On-device debugging helper (USB / adb).

  Why this exists: e-ink quality problems ("still not right") can only be judged
  on the actual panel. Sitting next to a real device we can grab the framebuffer,
  crop a text region and blow it up, so "blurry" becomes a measurable thing
  instead of a feeling.

  Usage:
    .\scripts\dev-adb.ps1 -Action info
    .\scripts\dev-adb.ps1 -Action install            # 装 debug 包 com.moyue.comic.debug
    .\scripts\dev-adb.ps1 -Action install -Release   # 装正式包 com.moyue.comic
    .\scripts\dev-adb.ps1 -Action shot  -Name page1
    .\scripts\dev-adb.ps1 -Action crop  -Name page1 -X 100 -Y 200 -W 300 -H 200 -Zoom 4
    .\scripts\dev-adb.ps1 -Action stats
    .\scripts\dev-adb.ps1 -Action log             # our app's log only
    .\scripts\dev-adb.ps1 -Action prefs           # dump current quality settings
    .\scripts\dev-adb.ps1 -Action set -Key render_sharpen -Value strong
    .\scripts\dev-adb.ps1 -Action pull  -Remote /sdcard/book.cbz

  Debug 包是 com.moyue.comic.debug：debug.keystore 签的包和正式证书不同，
  同包名会让正式包再也覆盖安装不上（「签名不一致」）。两者现在可以共存。
  prefs / set 依赖 run-as，只对 debug 包可用。

  Output goes to build/dev/ so it is easy to look at and easy to delete.
#>
param(
  [Parameter(Mandatory = $true)]
  [ValidateSet('info', 'install', 'shot', 'crop', 'stats', 'log', 'prefs', 'set', 'pull', 'clear', 'restart', 'uiauto')]
  [string]$Action,

  [string]$Name = 'shot',
  [int]$X = 0,
  [int]$Y = 0,
  [int]$W = 0,
  [int]$H = 0,
  [double]$Zoom = 4,
  [string]$Key = '',
  [string]$Value = '',
  [string]$Remote = '',
  [int]$Lines = 200,
  [switch]$Release
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $Root 'build\dev'
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }

function Find-Adb {
  $candidates = New-Object System.Collections.Generic.List[string]
  foreach ($root in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
    if ($root) { $candidates.Add((Join-Path $root 'platform-tools\adb.exe')) }
  }
  $candidates.Add('C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk\platform-tools\adb.exe')
  foreach ($c in $candidates) {
    if ($c -and (Test-Path $c)) { return $c }
  }
  throw 'adb.exe not found. Set ANDROID_HOME or pass the SDK path.'
}

$Adb = Find-Adb
$PkgRelease = 'com.moyue.comic'
$PkgDebug = 'com.moyue.comic.debug'
$Pkg = if ($Release) { $PkgRelease } else { $PkgDebug }

# run-as 只对 debuggable 包有效，正式包改不了 shared_prefs
if ($Release -and ($Action -eq 'prefs' -or $Action -eq 'set')) {
  throw '-Action prefs/set 需要 run-as，只对 debug 包可用；去掉 -Release，或改用调试包。'
}

function AdbRun([string[]]$Args) {
  $out = & $Adb @Args 2>&1
  return $out
}

function Require-Device {
  $null = & $Adb start-server 2>&1
  $list = & $Adb devices 2>&1 | Select-String -Pattern '\s+device$'
  if (-not $list) {
    throw 'No device in "device" state. Check: USB cable, USB debugging toggle, and the RSA auth dialog on the device.'
  }
}

function Get-Screenshot([string]$path) {
  # Never pipe screencap through PowerShell: binary data gets mangled by the
  # text pipeline (CRLF translation eats bytes). Write on the device, then pull.
  $remote = '/sdcard/moyue_shot.png'
  & $Adb shell screencap -p $remote | Out-Null
  if (Test-Path $path) { Remove-Item $path -Force }
  $pulled = & $Adb pull $remote $path 2>&1
  if (-not (Test-Path $path)) { throw "screencap failed: $pulled" }
  & $Adb shell rm $remote | Out-Null
  return $path
}

switch ($Action) {

  'info' {
    Require-Device
    "== device =="
    (& $Adb devices -l) -join "`n"
    "== props =="
    foreach ($p in @('ro.product.model', 'ro.product.brand', 'ro.build.version.release', 'ro.build.version.sdk', 'ro.serialno')) {
      '{0} = {1}' -f $p, ((& $Adb shell getprop $p) -join '').Trim()
    }
    "== wm size / density =="
    (& $Adb shell wm size) -join "`n"
    (& $Adb shell wm density) -join "`n"
    "== app installed =="
    foreach ($p in @($PkgRelease, $PkgDebug)) {
      $v = & $Adb shell dumpsys package $p 2>&1 | Select-String -Pattern 'versionName|versionCode'
      if ($v) {
        "$p : " + (($v | ForEach-Object { $_.ToString().Trim() }) -join ' / ')
      } else {
        "$p : NOT INSTALLED"
      }
    }
  }

  'install' {
    Require-Device
    $variant = if ($Release) { 'release' } else { 'debug' }
    $apk = Join-Path $Root "app\build\outputs\apk\$variant\app-$variant.apk"
    if (-not (Test-Path $apk)) { throw "APK missing: $apk (run assembleDebug or assembleRelease first)" }
    $r = AdbRun @('install', '-r', '-d', $apk)
    ($r | ForEach-Object { $_.ToString() }) -join "`n"
    "installed $Pkg from $apk"
  }

  'shot' {
    Require-Device
    $path = Join-Path $OutDir "$Name.png"
    Get-Screenshot $path | Out-Null
    "saved $path"
  }

  'crop' {
    # Crop + nearest-neighbour zoom. Nearest neighbour on purpose: any smoothing
    # here would hide the very pixel steps we are trying to judge.
    $src = Join-Path $OutDir "$Name.png"
    if (-not (Test-Path $src)) { throw "missing $src (run -Action shot first)" }
    Add-Type -AssemblyName System.Drawing
    $img = [System.Drawing.Image]::FromFile($src)
    try {
      if ($W -le 0) { $W = $img.Width - $X }
      if ($H -le 0) { $H = $img.Height - $Y }
      $W = [Math]::Min($W, $img.Width - $X)
      $H = [Math]::Min($H, $img.Height - $Y)
      $dw = [int]($W * $Zoom); $dh = [int]($H * $Zoom)
      $dst = New-Object System.Drawing.Bitmap $dw, $dh
      $g = [System.Drawing.Graphics]::FromImage($dst)
      $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
      $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::Half
      $g.DrawImage($img, (New-Object System.Drawing.Rectangle 0, 0, $dw, $dh), (New-Object System.Drawing.Rectangle $X, $Y, $W, $H), [System.Drawing.GraphicsUnit]::Pixel)
      $g.Dispose()
      $outPath = Join-Path $OutDir ("{0}_crop_{1}x{2}_{3}x.png" -f $Name, $X, $Y, $Zoom)
      $dst.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
      $dst.Dispose()
      "saved $outPath  (src ${W}x${H} zoom x$Zoom -> ${dw}x${dh})"
    }
    finally { $img.Dispose() }
  }

  'stats' {
    Require-Device
    # The in-app diagnostics panel is rendered from ReaderStats; the same numbers
    # are also written to logcat on every render, which is what we read here.
    $r = & $Adb logcat -d -s MoyueComic:I MoyuePage:I 2>&1
    ($r | Select-Object -Last $Lines | ForEach-Object { $_.ToString() }) -join "`n"
  }

  'log' {
    Require-Device
    $r = & $Adb logcat -d 2>&1 | Select-String -Pattern 'moyue|AndroidRuntime|OutOfMemory|FATAL' -CaseSensitive:$false
    ($r | Select-Object -Last $Lines | ForEach-Object { $_.ToString() }) -join "`n"
  }

  'prefs' {
    Require-Device
    (& $Adb shell run-as $Pkg cat /data/data/$Pkg/shared_prefs/moyue_prefs.xml) -join "`n"
  }

  'set' {
    Require-Device
    if (-not $Key) { throw '-Key required (e.g. render_sharpen)' }
    # Editing shared_prefs while the app is alive gets overwritten on the next
    # flush, so stop the app first. Values are written as XML strings.
    & $Adb shell am force-stop $Pkg | Out-Null
    $xml = (& $Adb shell run-as $Pkg cat /data/data/$Pkg/shared_prefs/moyue_prefs.xml) -join "`n"
    $escaped = [System.Security.SecurityElement]::Escape($Value)
    if ($xml -match "name=`"$([regex]::Escape($Key))`"") {
      $xml = [regex]::Replace($xml, "name=`"$([regex]::Escape($Key))`">[^<]*<", "name=`"$Key`">$escaped<")
    }
    elseif ($xml -match '</map>') {
      $xml = $xml -replace '</map>', "    <string name=`"$Key`">$escaped</string>`n</map>"
    }
    $tmpLocal = Join-Path $OutDir 'prefs_new.xml'
    # UTF8 without BOM; SharedPreferences rejects a BOM.
    [System.IO.File]::WriteAllText($tmpLocal, $xml, (New-Object System.Text.UTF8Encoding $false))
    & $Adb push $tmpLocal /data/local/tmp/moyue_prefs.xml | Out-Null
    & $Adb shell "run-as $Pkg cp /data/local/tmp/moyue_prefs.xml /data/data/$Pkg/shared_prefs/moyue_prefs.xml" | Out-Null
    "set $Key = $Value"
    "restart the app to pick it up: .\scripts\dev-adb.ps1 -Action restart"
  }

  'pull' {
    Require-Device
    if (-not $Remote) { throw '-Remote required (device path)' }
    $local = Join-Path $OutDir (Split-Path -Leaf $Remote)
    (& $Adb pull $Remote $local) -join "`n"
    "saved $local"
  }

  'restart' {
    Require-Device
    & $Adb shell am force-stop $Pkg | Out-Null
    $launch = & $Adb shell monkey -p $Pkg -c android.intent.category.LAUNCHER 1 2>&1
    "restarted $Pkg"
  }

  'uiauto' {
    Require-Device
    # Text dump of what is on screen: useful for driving the app blind
    # (e.g. confirming the settings chips are where we think).
    & $Adb shell uiautomator dump /sdcard/ui.xml | Out-Null
    $xml = (& $Adb shell cat /sdcard/ui.xml) -join ''
    $xml
  }

  'clear' {
    Require-Device
    & $Adb logcat -c | Out-Null
    'logcat cleared'
  }
}

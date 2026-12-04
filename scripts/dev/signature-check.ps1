#requires -Version 5.1
<#
  签名自检：看一个 APK / 设备上已装的包用的是哪张证书，判断能不能覆盖安装。

  为什么需要它：debug 变体用 SDK 的 debug.keystore 签名，正式包用 moyue-release.keystore。
  以前两者共用 com.moyue.comic，用 adb 装过调试包之后，正式包再装就是
  INSTALL_FAILED_UPDATE_INCOMPATIBLE（「签名不一致」），而界面上看不出差别。
  1.4.2 起 debug 包名改成 com.moyue.comic.debug，两边可以共存；这个脚本负责
  在装不上时用一条命令给出结论，而不是靠猜。

  用法：
    # 只看本地 APK 是谁签的
    .\scripts\dev\signature-check.ps1 -Apk app\build\outputs\apk\release\app-release.apk

    # 看设备上 com.moyue.comic / .debug 各自装了什么版本、什么证书
    .\scripts\dev\signature-check.ps1

    # 新包和设备上的正式包对比，直接给出「能否覆盖安装」
    .\scripts\dev\signature-check.ps1 -Apk app\build\outputs\apk\release\app-release.apk -Device

  只读：不装、不删、不改设备上的任何东西。
#>
param(
  [string]$Apk = '',
  [string[]]$Package = @('com.moyue.comic', 'com.moyue.comic.debug'),
  [switch]$Device,
  [string]$Adb = '',
  [string]$ExpectedCert = 'd9ba889495d9d40ae9572a4e1455b9c24b789c9ae1aa26b8b3ac8324d2581ff7'
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$TmpDir = Join-Path $Root 'build\dev\signature-check'
if (-not (Test-Path $TmpDir)) { New-Item -ItemType Directory -Path $TmpDir -Force | Out-Null }

function Find-Adb {
  if ($Adb) { return $Adb }
  $roots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, [Environment]::GetEnvironmentVariable('MOYUE_ANDROID_SDK', 'User'))
  foreach ($r in $roots) {
    if (-not $r) { continue }
    $p = Join-Path $r 'platform-tools\adb.exe'
    if (Test-Path $p) { return $p }
  }
  $fallback = 'C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk\platform-tools\adb.exe'
  if (Test-Path $fallback) { return $fallback }
  throw '找不到 adb。请用 -Adb 指定路径，或设置 ANDROID_HOME。'
}

function Find-ApkSigner {
  $roots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, [Environment]::GetEnvironmentVariable('MOYUE_ANDROID_SDK', 'User'))
  foreach ($r in $roots) {
    if (-not $r) { continue }
    $bt = Join-Path $r 'build-tools'
    if (-not (Test-Path $bt)) { continue }
    $candidates = Get-ChildItem $bt -Directory | Sort-Object Name -Descending
    foreach ($c in $candidates) {
      $p = Join-Path $c.FullName 'apksigner.bat'
      if (Test-Path $p) { return $p }
    }
  }
  $fallback = 'C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk\build-tools\34.0.0\apksigner.bat'
  if (Test-Path $fallback) { return $fallback }
  throw '找不到 apksigner。请设置 ANDROID_HOME（含 build-tools）。'
}

function Ensure-Java {
  if ($env:JAVA_HOME -or (Get-Command java -ErrorAction SilentlyContinue)) { return }
  $roots = @([Environment]::GetEnvironmentVariable('MOYUE_JAVA_HOME', 'User'),
              'C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\jdk17')
  foreach ($r in $roots) {
    if ($r -and (Test-Path (Join-Path $r 'bin\java.exe'))) {
      $env:JAVA_HOME = $r
      $env:PATH = "$r\bin;$env:PATH"
      return
    }
  }
}

# 返回 @{ Ok; Cert; Dn; Schemes }
function Read-ApkCert([string]$path) {
  $out = & $script:ApkSigner verify --verbose --print-certs $path 2>&1 | Out-String
  $cert = ([regex]::Match($out, 'SHA-256 digest:\s*([0-9a-fA-F]+)')).Groups[1].Value.ToLower()
  $dn = ([regex]::Match($out, 'certificate DN:\s*(.+)')).Groups[1].Value.Trim()
  if (-not $cert) { return @{ Ok = $false; Cert = ''; Dn = ''; Raw = $out.Trim() } }
  $schemes = @()
  if ($out -match 'v2 scheme \(APK Signature Scheme v2\): true') { $schemes += 'v2' }
  if ($out -match 'v3 scheme \(APK Signature Scheme v3\): true') { $schemes += 'v3' }
  return @{ Ok = $true; Cert = $cert; Dn = $dn; Schemes = ($schemes -join '+') }
}

function Cert-Kind([string]$cert, [string]$dn) {
  if ($cert -and $cert -eq $script:ExpectedCert) { return '正式签名（与历史发布一致）' }
  if ($dn -match 'CN=Android Debug') { return 'debug 签名（debug.keystore，adb 装的调试包）' }
  if (-not $cert) { return '无签名 / 读取失败' }
  return '未知证书（非本项目发布密钥）'
}

function Short-Cert([string]$c) {
  if (-not $c) { return '(none)' }
  if ($c.Length -le 16) { return $c }
  return $c.Substring(0, 8) + '…' + $c.Substring($c.Length - 8)
}

Ensure-Java
$script:ApkSigner = Find-ApkSigner
$script:ExpectedCert = $ExpectedCert.ToLower()

$rows = New-Object System.Collections.Generic.List[object]

if ($Apk) {
  if (-not (Test-Path $Apk)) { throw "APK not found: $Apk" }
  $c = Read-ApkCert (Resolve-Path $Apk).Path
  $len = (Get-Item $Apk).Length
  $rows.Add([pscustomobject]@{
      Source = 'APK'
      Name = Split-Path -Leaf $Apk
      Version = ''
      Cert = $c.Cert
      Kind = (Cert-Kind $c.Cert $c.Dn)
      Info = "$([math]::Round($len / 1MB, 2)) MB, $($c.Schemes)"
    })
}

$needDevice = $Device -or (-not $Apk)
if ($needDevice) {
  $adb = Find-Adb
  $null = & $adb start-server 2>&1
  $devices = & $adb devices 2>&1 | Select-String -Pattern '\s+device$'
  if (-not $devices) { throw '没有处于 device 状态的设备。检查 USB、USB 调试开关和设备上的 RSA 授权弹窗。' }

  foreach ($pkg in $Package) {
    $pathLine = (& $adb shell pm path $pkg 2>&1 | Out-String).Trim()
    if ($pathLine -notmatch '^package:') {
      $rows.Add([pscustomobject]@{
          Source = '设备'; Name = $pkg; Version = ''; Cert = ''
          Kind = '未安装'; Info = ''
        })
      continue
    }
    $remote = ($pathLine -split "`n" | Select-Object -First 1).Trim() -replace '^package:', ''
    $local = Join-Path $TmpDir ("{0}.base.apk" -f $pkg)
    if (Test-Path $local) { Remove-Item $local -Force }
    $null = & $adb pull $remote $local 2>&1
    $ver = ((& $adb shell dumpsys package $pkg 2>&1 | Select-String -Pattern 'versionName=') | Select-Object -First 1).ToString()
    if ($ver -match 'versionName=(\S+)') { $ver = $Matches[1] } else { $ver = '' }
    if (Test-Path $local) {
      $c = Read-ApkCert $local
      $rows.Add([pscustomobject]@{
          Source = '设备'; Name = $pkg; Version = $ver; Cert = $c.Cert
          Kind = (Cert-Kind $c.Cert $c.Dn); Info = $remote
        })
    } else {
      $rows.Add([pscustomobject]@{
          Source = '设备'; Name = $pkg; Version = $ver; Cert = ''
          Kind = '已安装，但拉取 APK 失败（无法读证书）'; Info = $remote
        })
    }
  }
}

""
"证书自检  （正式证书期望值 $($ExpectedCert.Substring(0,8))…$($ExpectedCert.Substring($ExpectedCert.Length-8))）"
""
foreach ($r in $rows) {
  $verText = if ($r.Version) { "v$($r.Version)  " } else { '' }
  "[{0}] {1}  {2}{3}" -f $r.Source, $r.Name, $verText, $r.Kind
  if ($r.Cert) { "        证书 $($r.Cert)" } elseif ($r.Info) { "        $($r.Info)" }
  if ($r.Info -and $r.Cert) { "        $($r.Info)" }
}

# 新包 vs 设备上的正式包：给出能否覆盖安装
$localApk = $rows | Where-Object { $_.Source -eq 'APK' } | Select-Object -First 1
$installed = $rows | Where-Object { $_.Source -eq '设备' -and $_.Name -eq 'com.moyue.comic' } | Select-Object -First 1
if ($localApk -and $installed -and $installed.Cert) {
  $shortInstalled = Short-Cert $installed.Cert
  $shortLocal = Short-Cert $localApk.Cert
  ""
  if ($localApk.Cert -eq $installed.Cert) {
    "结论：可以直接覆盖安装（证书一致）。"
  } else {
    "结论：装不上，会报 INSTALL_FAILED_UPDATE_INCOMPATIBLE（签名不一致）。"
    "      设备上 $shortInstalled  ≠  新包 $shortLocal"
    if ($installed.Kind -like 'debug 签名*') {
      "      设备上那个是 adb 装的 debug 包（界面和正式包一样，看不出来）。"
      "      想换回正式包只能先卸载 com.moyue.comic —— 会清掉应用内的阅读进度、书签、按书裁边；"
      "      漫画文件本身在存储卡上，不受影响。"
      "      以后调试用 .\scripts\dev-adb.ps1 -Action install，装的是 com.moyue.comic.debug，不会再撞正式包。"
    } else {
      "      设备上的包不是本项目发布密钥签的（可能来自其他渠道或被二次签名）。"
      "      核对来源后卸载重装；若确认是误装，先备份需要的进度。"
    }
  }
}

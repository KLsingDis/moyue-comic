<#
.SYNOPSIS
    Gate: reader immersive fullscreen + fixed horizontal tap zones.

.DESCRIPTION
    Four blocks, all must pass (exit 0):
      1. static invariants (code shape, string key, docs, test files)
      2. scripts\gate.ps1 -SkipTests (secrets, PS BOM, i18n, geometry)
      3. testReleaseUnitTest: failures=0, errors=0, skipped=4, total >= 180
      4. connectedDebugAndroidTest: >=3 cases, failures=0, errors=0, skipped=0
         (needs a real device attached; -SkipDevice is for local iteration only)

    The skip floor (4) is RealArchiveTest without sample archives. Anything
    above 4 means tests were disabled to make the run green.

.PARAMETER SkipDevice
    Skip block 4. Never use it for acceptance.

.PARAMETER SkipUnitTests
    Skip block 3. Never use it for acceptance.

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts\dev\reader-gate.ps1
#>
[CmdletBinding()]
param(
    [switch]$SkipDevice,
    [switch]$SkipUnitTests
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
Set-Location $root

$MIN_UNIT_TESTS = 180
$EXPECTED_SKIPPED = 4
$MIN_DEVICE_TESTS = 3

$failures = New-Object System.Collections.ArrayList

function Fail([string]$msg) {
    [void]$failures.Add($msg)
    Write-Host ("FAIL  " + $msg)
}

function Ok([string]$msg) {
    Write-Host ("OK    " + $msg)
}

function Read-Text([string]$path) {
    return Get-Content -LiteralPath $path -Encoding UTF8 -Raw
}

function Count-Tests([string]$dir) {
    $r = [pscustomobject]@{ Tests = 0; Failures = 0; Errors = 0; Skipped = 0; Files = 0 }
    if (-not (Test-Path $dir)) { return $r }
    $files = @(Get-ChildItem -LiteralPath $dir -Recurse -Filter *.xml -ErrorAction SilentlyContinue)
    foreach ($f in $files) {
        try {
            [xml]$doc = Get-Content -LiteralPath $f.FullName -Encoding UTF8 -Raw
        } catch {
            continue
        }
        $nodes = @($doc.SelectNodes('//testsuite'))
        if ($nodes.Count -eq 0) { continue }
        $r.Files++
        foreach ($n in $nodes) {
            $r.Tests += [int]$n.GetAttribute('tests')
            $r.Failures += [int]$n.GetAttribute('failures')
            $r.Errors += [int]$n.GetAttribute('errors')
            $r.Skipped += [int]$n.GetAttribute('skipped')
        }
    }
    return $r
}

function Invoke-Gradle([string[]]$tasks) {
    if (-not $env:JAVA_HOME -and $env:MOYUE_JAVA_HOME) { $env:JAVA_HOME = $env:MOYUE_JAVA_HOME }
    if (-not $env:ANDROID_HOME -and $env:MOYUE_ANDROID_SDK) {
        $env:ANDROID_HOME = $env:MOYUE_ANDROID_SDK
        $env:ANDROID_SDK_ROOT = $env:MOYUE_ANDROID_SDK
    }
    if ($env:JAVA_HOME) { $env:PATH = "$env:JAVA_HOME\bin;$env:PATH" }
    # 必须先把子进程输出接到宿主：函数里直接跑原生命令时，stdout 会随函数返回值
    # 一起被调用方捕获，$rc 变成「输出数组 + 退出码」，`$rc -ne 0` 恒真。
    # 判据（tests/failures/errors/skipped 阈值）一个字都没动。
    $output = & .\gradlew.bat --no-daemon --max-workers=1 --console=plain `
        "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=384m -XX:+UseSerialGC" `
        "-Dkotlin.compiler.execution.strategy=in-process" @tasks
    $output | Write-Host
    return $LASTEXITCODE
}

Write-Host "=== [1/4] static invariants ==="
$readerPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\ReaderActivity.kt'
$zonesPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\ReaderTapZones.kt'
$zonesTestPath = Join-Path $root 'app\src\test\java\com\moyue\comic\ReaderTapZonesTest.kt'
$deviceTestPath = Join-Path $root 'app\src\androidTest\java\com\moyue\comic\ReaderImmersiveTest.kt'
$gradlePath = Join-Path $root 'app\build.gradle.kts'
$docPath = Join-Path $root 'docs\v1.5.0-模块设计与架构文档.md'

if (-not (Test-Path $readerPath)) {
    Write-Host "reader-gate: ReaderActivity.kt not found"
    exit 2
}
$reader = Read-Text $readerPath

if ($reader.Contains('WindowCompat.setDecorFitsSystemWindows')) {
    Ok 'ReaderActivity disables decor-fitting (edge to edge)'
} else {
    Fail 'ReaderActivity is missing WindowCompat.setDecorFitsSystemWindows'
}
if ($reader -match 'hide\(\s*WindowInsetsCompat\.Type\.systemBars\(\)\s*\)') {
    Ok 'ReaderActivity hides systemBars'
} else {
    Fail 'ReaderActivity never calls hide(WindowInsetsCompat.Type.systemBars())'
}
if ($reader -match 'zonesVertical') {
    Fail 'ReaderActivity still rotates zones (zonesVertical found); zones must stay horizontal'
} else {
    Ok 'tap zones are never rotated'
}
if ($reader -match 'zones\.orientation\s*=\s*LinearLayout\.VERTICAL') {
    Fail 'tap zones are set to VERTICAL somewhere'
}
if ($reader.Contains('ReaderTapZones')) {
    Ok 'ReaderActivity delegates zone math to ReaderTapZones'
} else {
    Fail 'ReaderActivity does not reference ReaderTapZones'
}
foreach ($tag in @('reader_page_indicator', 'reader_seg_next')) {
    if ($reader.Contains($tag)) {
        Ok ("tag present: " + $tag)
    } else {
        Fail ("missing observable tag in ReaderActivity: " + $tag)
    }
}

foreach ($p in @($zonesPath, $zonesTestPath, $deviceTestPath)) {
    if (Test-Path $p) {
        Ok ("file present: " + (Split-Path -Leaf $p))
    } else {
        Fail ("missing file: " + $p)
    }
}

if ((Read-Text $gradlePath).Contains('testInstrumentationRunner')) {
    Ok 'instrumentation runner declared'
} else {
    Fail 'app/build.gradle.kts has no testInstrumentationRunner'
}

$localeDirs = @(Get-ChildItem -LiteralPath (Join-Path $root 'app\src\main\res') -Directory -Filter 'values*' |
    Where-Object { Test-Path (Join-Path $_.FullName 'strings.xml') })
if ($localeDirs.Count -lt 5) {
    Fail ("expected 5 locale strings.xml, found " + $localeDirs.Count)
} else {
    $stringsOk = $true
    foreach ($d in $localeDirs) {
        $s = Read-Text (Join-Path $d.FullName 'strings.xml')
        if ($s -notmatch 'name="reader_seg_next"') {
            Fail ("reader_seg_next missing in " + $d.Name)
            $stringsOk = $false
        } elseif ($s -notmatch 'name="reader_seg_prev"') {
            Fail ("reader_seg_prev missing in " + $d.Name)
            $stringsOk = $false
        }
    }
    if ($stringsOk) {
        Ok ("reader segment strings present in " + $localeDirs.Count + " locales")
    }
}

if ((Test-Path $docPath) -and (Read-Text $docPath).Contains('ReaderTapZones')) {
    Ok 'v1.5.0 design doc mentions ReaderTapZones'
} else {
    Fail 'docs\v1.5.0-模块设计与架构文档.md does not describe ReaderTapZones'
}

Write-Host "=== [2/4] scripts\gate.ps1 -SkipTests ==="
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'scripts\gate.ps1') -SkipTests
if ($LASTEXITCODE -ne 0) {
    Fail ("scripts\gate.ps1 -SkipTests exit " + $LASTEXITCODE)
} else {
    Ok 'repository gate passed'
}

if (-not $SkipUnitTests) {
    Write-Host "=== [3/4] testReleaseUnitTest ==="
    $unitDir = Join-Path $root 'app\build\test-results\testReleaseUnitTest'
    if (Test-Path $unitDir) { Remove-Item -LiteralPath $unitDir -Recurse -Force }
    $rc = Invoke-Gradle @('testReleaseUnitTest')
    if ($rc -ne 0) {
        Fail ("gradlew testReleaseUnitTest exit " + $rc)
    } else {
        $u = Count-Tests $unitDir
        Write-Host ("      unit: tests=" + $u.Tests + " failures=" + $u.Failures + " errors=" + $u.Errors + " skipped=" + $u.Skipped + " files=" + $u.Files)
        if ($u.Failures -ne 0 -or $u.Errors -ne 0) {
            Fail 'unit tests have failures/errors'
        }
        if ($u.Tests -lt $MIN_UNIT_TESTS) {
            Fail ("unit test count " + $u.Tests + " < " + $MIN_UNIT_TESTS + " (deleting tests to go green?)")
        }
        if ($u.Skipped -ne $EXPECTED_SKIPPED) {
            Fail ("unit skipped " + $u.Skipped + " != " + $EXPECTED_SKIPPED + " (only RealArchiveTest may skip)")
        }
        if ($u.Failures -eq 0 -and $u.Errors -eq 0 -and $u.Tests -ge $MIN_UNIT_TESTS -and $u.Skipped -eq $EXPECTED_SKIPPED) {
            Ok ("unit suite green: " + $u.Tests + " tests")
        }
    }
} else {
    Write-Host "=== [3/4] testReleaseUnitTest SKIPPED (local only) ==="
}

if (-not $SkipDevice) {
    Write-Host "=== [4/4] connectedDebugAndroidTest ==="
    $adb = Join-Path $env:LOCALAPPDATA 'Temp\opencode\android-build\sdk\platform-tools\adb.exe'
    if ($env:MOYUE_ANDROID_SDK) { $adb = Join-Path $env:MOYUE_ANDROID_SDK 'platform-tools\adb.exe' }
    if (-not (Test-Path $adb)) { $adb = 'adb' }
    # adb 的 stderr（daemon 启动提示、server 版本告警）在 EAP=Stop 下会被当成
    # 终止性 NativeCommandError，脚本直接崩掉且不输出原因。这里只放宽这一条命令。
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $devLines = @(& $adb devices 2>$null | Where-Object { $_ -match '\sdevice$' })
    $ErrorActionPreference = $prevEap
    if ($devLines.Count -eq 0) {
        Fail 'no connected device: instrumentation test cannot run (acceptance needs a real device)'
    } else {
        Write-Host ("      device: " + ($devLines -join ', '))
        $outDirs = @(
            (Join-Path $root 'app\build\outputs\androidTest-results\connected'),
            (Join-Path $root 'app\build\test-results\connectedDebugAndroidTest')
        )
        foreach ($d in $outDirs) {
            if (Test-Path $d) { Remove-Item -LiteralPath $d -Recurse -Force }
        }
        $rc = Invoke-Gradle @('connectedDebugAndroidTest')
        if ($rc -ne 0) {
            Fail ("gradlew connectedDebugAndroidTest exit " + $rc)
        }
        $d = [pscustomobject]@{ Tests = 0; Failures = 0; Errors = 0; Skipped = 0; Files = 0 }
        foreach ($dir in $outDirs) {
            $one = Count-Tests $dir
            $d.Tests += $one.Tests
            $d.Failures += $one.Failures
            $d.Errors += $one.Errors
            $d.Skipped += $one.Skipped
            $d.Files += $one.Files
        }
        Write-Host ("      device: tests=" + $d.Tests + " failures=" + $d.Failures + " errors=" + $d.Errors + " skipped=" + $d.Skipped + " files=" + $d.Files)
        if ($d.Tests -lt $MIN_DEVICE_TESTS) {
            Fail ("device test count " + $d.Tests + " < " + $MIN_DEVICE_TESTS)
        }
        if ($d.Failures -ne 0 -or $d.Errors -ne 0) {
            Fail 'device tests have failures/errors'
        }
        if ($d.Skipped -ne 0) {
            Fail ("device tests skipped " + $d.Skipped + ", must be 0")
        }
        if ($d.Tests -ge $MIN_DEVICE_TESTS -and $d.Failures -eq 0 -and $d.Errors -eq 0 -and $d.Skipped -eq 0) {
            Ok ("device suite green: " + $d.Tests + " tests")
        }
    }
} else {
    Write-Host "=== [4/4] connectedDebugAndroidTest SKIPPED (local only) ==="
}

Write-Host ""
if ($failures.Count -gt 0) {
    Write-Host ("reader-gate: FAILED (" + $failures.Count + " issue(s))")
    foreach ($f in $failures) { Write-Host ("  - " + $f) }
    exit 1
}
Write-Host "reader-gate: PASS"
exit 0

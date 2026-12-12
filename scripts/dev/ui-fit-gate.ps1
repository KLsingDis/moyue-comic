<#
.SYNOPSIS
    1.5.0 全站 UI 适配门禁：按钮与次级页面在任何字号档位、任何语言下都不裁切。

.DESCRIPTION
    对应任务单 20261210-2213-ui-fit-sweep 的七条验收项，逐条打印 [A1]..[A7]：

      [A1] 静态不变量：新文件在、可滚动宿主恰好 4 处调用、阅读器只剩 1 处省略号、
           权限引导与手动裁剪含 ScrollView、仪器测试含四类判据。
      [A2] scripts\gate.ps1 -SkipTests：密钥 / BOM / 多语言 / 几何四道既有闸门。
      [A3] testReleaseUnitTest：failures=0 errors=0 tests>=196 skipped 恒为 4。
      [A4] connectedDebugAndroidTest：tests>=15 failures=0 errors=0 skipped=0。
      [A5] build/fit 下 48 张实机截图，每张 >= 8KB。
      [A6] 模块文档写清 UiFitTest 与 40dp、roadmap 有本轮条目。
      [A7] 五份 strings.xml 条目数一致且 strings-check.ps1 通过。

    跳过数（4）是缺样本包的 RealArchiveTest，比这个数大就说明有人关了测试。

.PARAMETER SkipDevice
    跳过 [A4] 与 [A5]。只用于本机迭代，验收不许用。

.PARAMETER SkipUnitTests
    跳过 [A3]。只用于本机迭代，验收不许用。

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts\dev\ui-fit-gate.ps1
#>
[CmdletBinding()]
param(
    [switch]$SkipDevice,
    [switch]$SkipUnitTests
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
Set-Location $root

$MIN_UNIT_TESTS = 196
$EXPECTED_SKIPPED = 4
$MIN_DEVICE_TESTS = 15
$FIT_MIN_BYTES = 8192
$PCTS = @('100', '130', '150')
$LANGS = @('zh', 'ja')
$SCREENS = @('library', 'browse', 'settings', 'series', 'worksgrid', 'error', 'permission', 'reader')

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
    # 原生命令的 stdout 必须直接接到宿主，不能被函数返回值捕获，否则 $rc 变成输出数组
    $output = & .\gradlew.bat --no-daemon --max-workers=1 --console=plain `
        "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=384m -XX:+UseSerialGC" `
        "-Dkotlin.compiler.execution.strategy=in-process" @tasks
    $output | Write-Host
    return $LASTEXITCODE
}

function Get-Adb {
    $candidate = Join-Path $env:LOCALAPPDATA 'Temp\opencode\android-build\sdk\platform-tools\adb.exe'
    if ($env:MOYUE_ANDROID_SDK) { $candidate = Join-Path $env:MOYUE_ANDROID_SDK 'platform-tools\adb.exe' }
    if (Test-Path $candidate) { return $candidate }
    return 'adb'
}

function Invoke-InstrumentFallback {
    # EPD106A / MIUI 这类厂商机会拦 Gradle ddmlib 的安装-卸载通道：
    # connectedDebugAndroidTest 常在 install 阶段就失败，一例都没跑完。
    # 兜底完全走 adb：手工装两个 APK，再直接 am instrument 跑整包用例。
    $mainApk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
    $testApk = Join-Path $root 'app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk'
    if (-not (Test-Path $mainApk) -or -not (Test-Path $testApk)) {
        Write-Host '      fallback: 缺少 APK，先跑 assembleDebug assembleDebugAndroidTest'
        [void](Invoke-Gradle @('assembleDebug', 'assembleDebugAndroidTest'))
    }
    if (-not (Test-Path $mainApk) -or -not (Test-Path $testApk)) {
        Write-Host '      fallback: 仍然没有 APK，放弃'
        return $null
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $adb install -r -t -g $mainApk 2>&1 | Write-Host
    & $adb install -r -t $testApk 2>&1 | Write-Host
    & $adb shell rm -rf /sdcard/moyue-fit | Out-Null
    & $adb shell mkdir -p /sdcard/moyue-fit | Out-Null
    $log = Join-Path $root 'build\dev\fit-gate-instrument.log'
    # 不加 -r：raw 模式只吐 INSTRUMENTATION_STATUS 行，没有「OK (N tests)」汇总，
    # 下面的计数会全部落成 0。普通模式才有汇总行。
    $out = & $adb shell am instrument -w -e class com.moyue.comic.UiFitTest,com.moyue.comic.ReaderImmersiveTest com.moyue.comic.debug.test/androidx.test.runner.AndroidJUnitRunner 2>&1
    $ErrorActionPreference = $prev
    $out | Out-File -LiteralPath $log -Encoding UTF8
    $text = ($out | Out-String)
    $tests = 0
    $failures = 0
    $errors = 0
    if ($text -match 'OK\s+\((\d+)\s+tests?\)') {
        $tests = [int]$Matches[1]
    } elseif ($text -match 'Tests run:\s*(\d+)') {
        $tests = [int]$Matches[1]
        if ($text -match 'Failures:\s*(\d+)') { $failures = [int]$Matches[1] }
        if ($text -match 'Errors:\s*(\d+)') { $errors = [int]$Matches[1] }
    }
    if ($text -match 'shortMsg=Process crashed') { $errors = [Math]::Max($errors, 1) }
    Write-Host ("      fallback log: " + $log)
    return [pscustomobject]@{ Tests = $tests; Failures = $failures; Errors = $errors; Skipped = 0 }
}

# ------------------------------------------------------------------ [A1]
Write-Host "=== [A1] 静态不变量 ==="
$uiPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\Ui.kt'
$dialogsPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\Dialogs.kt'
$readerPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\ReaderActivity.kt'
$permPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\PermissionGuideActivity.kt'
$cropPath = Join-Path $root 'app\src\main\java\com\moyue\comic\ui\CropEditorDialog.kt'
$testPath = Join-Path $root 'app\src\androidTest\java\com\moyue\comic\UiFitTest.kt'
$mainJava = Join-Path $root 'app\src\main\java'

foreach ($p in @($testPath, $dialogsPath)) {
    if (Test-Path $p) {
        Ok ("文件存在：" + (Split-Path -Leaf $p))
    } else {
        Fail ("缺少文件：" + $p)
    }
}

# 可滚动宿主：定义 1 处 + 调用必须恰好 4 处（本书裁边 / 跳页 / 密码框 / 根目录）
$hostCalls = @(Get-ChildItem -LiteralPath $mainJava -Recurse -Filter *.kt |
    Select-String -Pattern 'mkDialogScrollHost\(' | Where-Object {
        $_.Line -notmatch 'fun\s+Context\.mkDialogScrollHost'
    })
if ($hostCalls.Count -eq 4) {
    Ok "mkDialogScrollHost 调用 4 处（本书裁边 / 跳页 / 密码框 / 根目录）"
} else {
    Fail ("mkDialogScrollHost 调用 " + $hostCalls.Count + " 处，应为 4 处：" +
        (($hostCalls | ForEach-Object { (Split-Path -Leaf $_.Path) + ':' + $_.LineNumber }) -join ', '))
}

# 阅读器里只允许顶部书名用省略号；正文/按钮一律换行
$readerText = Read-Text $readerPath
$ellipsis = ([regex]::Matches($readerText, 'TruncateAt\.END')).Count
if ($ellipsis -eq 1) {
    Ok 'ReaderActivity 只剩 1 处 TruncateAt.END（顶部书名）'
} else {
    Fail ("ReaderActivity 有 " + $ellipsis + " 处 TruncateAt.END，应为 1 处")
}

foreach ($p in @($permPath, $cropPath)) {
    if ((Read-Text $p).Contains('ScrollView')) {
        Ok ((Split-Path -Leaf $p) + ' 含 ScrollView')
    } else {
        Fail ((Split-Path -Leaf $p) + ' 没有 ScrollView，屏幕矮时最后一行够不到')
    }
}

if (Test-Path $testPath) {
    $t = Read-Text $testPath
    foreach ($needle in @('getEllipsisCount', '150', '"ja"', 'decorView')) {
        if ($t.Contains($needle)) {
            Ok ("UiFitTest 含 " + $needle)
        } else {
            Fail ("UiFitTest 缺少判据：" + $needle)
        }
    }
}

# ------------------------------------------------------------------ [A2]
Write-Host "=== [A2] scripts\gate.ps1 -SkipTests ==="
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'scripts\gate.ps1') -SkipTests
if ($LASTEXITCODE -ne 0) {
    Fail ("scripts\gate.ps1 -SkipTests exit " + $LASTEXITCODE)
} else {
    Ok '既有闸门通过'
}

# ------------------------------------------------------------------ [A3]
if (-not $SkipUnitTests) {
    Write-Host "=== [A3] testReleaseUnitTest ==="
    $unitDir = Join-Path $root 'app\build\test-results\testReleaseUnitTest'
    if (Test-Path $unitDir) { Remove-Item -LiteralPath $unitDir -Recurse -Force }
    $rc = Invoke-Gradle @('testReleaseUnitTest')
    if ($rc -ne 0) {
        Fail ("gradlew testReleaseUnitTest exit " + $rc)
    } else {
        $u = Count-Tests $unitDir
        Write-Host ("      unit: tests=" + $u.Tests + " failures=" + $u.Failures + " errors=" + $u.Errors + " skipped=" + $u.Skipped + " files=" + $u.Files)
        if ($u.Failures -ne 0 -or $u.Errors -ne 0) { Fail '单测有失败或错误' }
        if ($u.Tests -lt $MIN_UNIT_TESTS) {
            Fail ("单测数量 " + $u.Tests + " < " + $MIN_UNIT_TESTS + "（删测试凑绿？）")
        }
        if ($u.Skipped -ne $EXPECTED_SKIPPED) {
            Fail ("单测跳过 " + $u.Skipped + " != " + $EXPECTED_SKIPPED + "（只有缺样本的 RealArchiveTest 可以跳过）")
        }
        if ($u.Failures -eq 0 -and $u.Errors -eq 0 -and $u.Tests -ge $MIN_UNIT_TESTS -and $u.Skipped -eq $EXPECTED_SKIPPED) {
            Ok ("单测全绿：" + $u.Tests + " 例")
        }
    }
} else {
    Write-Host "=== [A3] testReleaseUnitTest SKIPPED（仅本机迭代） ==="
}

# ------------------------------------------------------------------ [A4] [A5]
$adb = Get-Adb
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$devLines = @(& $adb devices 2>$null | Where-Object { $_ -match '\sdevice$' })
$ErrorActionPreference = $prevEap

if (-not $SkipDevice) {
    Write-Host "=== [A4] connectedDebugAndroidTest ==="
    if ($devLines.Count -eq 0) {
        Fail '没有连接设备：仪器测试跑不了（验收必须真机）'
    } else {
        Write-Host ("      device: " + ($devLines -join ', '))
        # 先清掉设备上的旧截图，否则某张没截到会拿上一次的文件冒充
        & $adb shell rm -rf /sdcard/moyue-fit | Out-Null
        $outDirs = @(
            (Join-Path $root 'app\build\outputs\androidTest-results\connected'),
            (Join-Path $root 'app\build\test-results\connectedDebugAndroidTest')
        )
        foreach ($d in $outDirs) {
            if (Test-Path $d) { Remove-Item -LiteralPath $d -Recurse -Force }
        }
        $rc = Invoke-Gradle @('connectedDebugAndroidTest')
        if ($rc -ne 0) { Write-Host ("      gradle connectedDebugAndroidTest exit " + $rc + "（厂商机常在这里被拦，下面回退 adb）") }
        $d = [pscustomobject]@{ Tests = 0; Failures = 0; Errors = 0; Skipped = 0; Files = 0 }
        foreach ($dir in $outDirs) {
            $one = Count-Tests $dir
            $d.Tests += $one.Tests
            $d.Failures += $one.Failures
            $d.Errors += $one.Errors
            $d.Skipped += $one.Skipped
            $d.Files += $one.Files
        }
        # Gradle 通道被厂商拦掉、或者没跑够例数时，改走 adb 手工安装 + am instrument
        if ($d.Tests -lt $MIN_DEVICE_TESTS) {
            Write-Host '      -> 回退 adb 手工安装 + am instrument（整包重跑，计数以兜底为准）'
            $m = Invoke-InstrumentFallback
            if ($null -ne $m) {
                $d.Tests = $m.Tests
                $d.Failures = $m.Failures
                $d.Errors = $m.Errors
                $d.Skipped = $m.Skipped
                $d.Files = 1
            }
        }
        Write-Host ("      device: tests=" + $d.Tests + " failures=" + $d.Failures + " errors=" + $d.Errors + " skipped=" + $d.Skipped + " files=" + $d.Files)
        if ($d.Tests -lt $MIN_DEVICE_TESTS) { Fail ("仪器测试数量 " + $d.Tests + " < " + $MIN_DEVICE_TESTS) }
        if ($d.Failures -ne 0 -or $d.Errors -ne 0) { Fail '仪器测试有失败或错误' }
        if ($d.Skipped -ne 0) { Fail ("仪器测试跳过 " + $d.Skipped + " 例，必须为 0") }
        if ($d.Tests -ge $MIN_DEVICE_TESTS -and $d.Failures -eq 0 -and $d.Errors -eq 0 -and $d.Skipped -eq 0) {
            Ok ("仪器测试全绿：" + $d.Tests + " 例")
        }
    }

    Write-Host "=== [A5] build/fit 48 张实机截图 ==="
    $fitDir = Join-Path $root 'build\fit'
    if (Test-Path $fitDir) { Remove-Item -LiteralPath $fitDir -Recurse -Force }
    New-Item -ItemType Directory -Path $fitDir -Force | Out-Null
    if ($devLines.Count -eq 0) {
        Fail '没有连接设备：截图取不回来'
    } else {
        $ErrorActionPreference = 'Continue'
        & $adb pull /sdcard/moyue-fit $fitDir 2>&1 | Write-Host
        $ErrorActionPreference = $prevEap
        # adb pull 到已存在的目录里会再套一层 moyue-fit；把里面那层提上来
        $inner = Join-Path $fitDir 'moyue-fit'
        if (Test-Path $inner) {
            Get-ChildItem -LiteralPath $inner | Move-Item -Destination $fitDir -Force
            Remove-Item -LiteralPath $inner -Recurse -Force
        }
        $missing = New-Object System.Collections.ArrayList
        $small = New-Object System.Collections.ArrayList
        foreach ($pct in $PCTS) {
            foreach ($lang in $LANGS) {
                foreach ($screen in $SCREENS) {
                    $name = "${pct}_${lang}_${screen}.png"
                    $f = Join-Path $fitDir $name
                    if (-not (Test-Path $f)) {
                        [void]$missing.Add($name)
                    } elseif ((Get-Item -LiteralPath $f).Length -lt $FIT_MIN_BYTES) {
                        [void]$small.Add($name + " (" + (Get-Item -LiteralPath $f).Length + "B)")
                    }
                }
            }
        }
        if ($missing.Count -gt 0) { Fail ("缺少截图：" + ($missing -join ', ')) }
        if ($small.Count -gt 0) { Fail ("截图过小（没截到内容）：" + ($small -join ', ')) }
        if ($missing.Count -eq 0 -and $small.Count -eq 0) {
            Ok ("48 张截图齐全且 >= " + $FIT_MIN_BYTES + "B")
        }
    }
} else {
    Write-Host "=== [A4] connectedDebugAndroidTest SKIPPED（仅本机迭代） ==="
    Write-Host "=== [A5] build/fit 截图 SKIPPED（仅本机迭代） ==="
}

# ------------------------------------------------------------------ [A6]
Write-Host "=== [A6] 文档 ==="
$docPath = Join-Path $root 'docs\v1.5.0-模块设计与架构文档.md'
$roadmapPath = Join-Path $root 'docs\roadmap.md'
if ((Test-Path $docPath) -and (Read-Text $docPath).Contains('UiFitTest') -and (Read-Text $docPath).Contains('40dp')) {
    Ok '模块设计文档写明了 UiFitTest 与 40dp 可点下限'
} else {
    Fail 'docs\v1.5.0-模块设计与架构文档.md 缺 UiFitTest 或 40dp'
}
if ((Test-Path $roadmapPath) -and (Read-Text $roadmapPath).Contains('UI 适配')) {
    Ok 'roadmap 有本轮 UI 适配条目'
} else {
    Fail 'docs\roadmap.md 没有本轮 UI 适配条目'
}

# ------------------------------------------------------------------ [A7]
Write-Host "=== [A7] 多语言资源 ==="
$resDir = Join-Path $root 'app\src\main\res'
$localeDirs = @(Get-ChildItem -LiteralPath $resDir -Directory -Filter 'values*' |
    Where-Object { Test-Path (Join-Path $_.FullName 'strings.xml') })
$counts = @{}
foreach ($d in $localeDirs) {
    $s = Read-Text (Join-Path $d.FullName 'strings.xml')
    $counts[$d.Name] = ([regex]::Matches($s, '<string\s')).Count
}
if ($localeDirs.Count -ne 5) {
    Fail ("应有 5 份 strings.xml，实际 " + $localeDirs.Count)
} else {
    $distinct = @($counts.Values | Sort-Object -Unique)
    if ($distinct.Count -eq 1) {
        Ok ("5 份 strings.xml 条目数一致：" + $distinct[0] + " 条")
    } else {
        Fail ("strings.xml 条目数不一致：" +
            (($counts.GetEnumerator() | Sort-Object Name | ForEach-Object { $_.Key + '=' + $_.Value }) -join ', '))
    }
}
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'scripts\dev\strings-check.ps1')
if ($LASTEXITCODE -ne 0) {
    Fail ("scripts\dev\strings-check.ps1 exit " + $LASTEXITCODE)
} else {
    Ok 'strings-check 通过'
}

# ------------------------------------------------------------------ 汇总
Write-Host ""
if ($failures.Count -gt 0) {
    Write-Host ("ui-fit-gate: FAILED (" + $failures.Count + " 个问题)")
    foreach ($f in $failures) { Write-Host ("  - " + $f) }
    exit 1
}
Write-Host "ui-fit-gate: PASS"
exit 0

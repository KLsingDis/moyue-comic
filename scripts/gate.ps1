param(
    [switch]$Release,
    [switch]$SkipTests
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

Write-Host "=== [1/5] 检查硬编码密钥与敏感凭据 ==="
$secretHits = & git grep -nE "(sk-|tp-|ghp_|AKIA)[A-Za-z0-9]{16,}" -- "app/" "scripts/" 2>$null
if ($LASTEXITCODE -eq 0 -and $secretHits) {
    Write-Error "发现疑似硬编码密钥：`n$secretHits"
    exit 1
}
Write-Host "密钥扫描通过。"

Write-Host "=== [2/5] 检查 PowerShell 脚本编码(BOM)与 5.1 语法 ==="
$psErrors = @()
Get-ChildItem -Path "scripts" -Recurse -Filter "*.ps1" | ForEach-Object {
    $bytes = [System.IO.File]::ReadAllBytes($_.FullName)
    if ($bytes.Length -lt 3 -or $bytes[0] -ne 0xEF -or $bytes[1] -ne 0xBB -or $bytes[2] -ne 0xBF) {
        $psErrors += "$($_.FullName): 缺少 UTF-8 BOM"
    }
    $tokens = $null; $err = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($_.FullName, [ref]$tokens, [ref]$err)
    if ($err) {
        $psErrors += "$($_.FullName): $($err[0].Message)"
    }
}
if ($psErrors.Count -gt 0) {
    $psErrors | Write-Error
    exit 1
}
Write-Host "PowerShell 脚本语法与 BOM 校验通过。"

Write-Host "=== [3/5] 校验五语言 strings.xml ==="
powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\dev\strings-check.ps1"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "=== [4/5] 校验几何脚本自测 ==="
powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\dev\geometry-check.ps1" -SelfTest
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if (-not $SkipTests) {
    Write-Host "=== [5/5] 执行全量单元测试 ==="
    if (-not $env:JAVA_HOME -and $env:MOYUE_JAVA_HOME) { $env:JAVA_HOME = $env:MOYUE_JAVA_HOME }
    if (-not $env:ANDROID_HOME -and $env:MOYUE_ANDROID_SDK) {
        $env:ANDROID_HOME = $env:MOYUE_ANDROID_SDK
        $env:ANDROID_SDK_ROOT = $env:MOYUE_ANDROID_SDK
    }
    if ($env:JAVA_HOME) { $env:PATH = "$env:JAVA_HOME\bin;$env:PATH" }

    $tasks = @("testReleaseUnitTest")
    if ($Release) { $tasks += "assembleRelease" }

    & .\gradlew.bat --no-daemon --max-workers=1 --console=plain `
        "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC" `
        "-Dkotlin.compiler.execution.strategy=in-process" @tasks
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    if ($Release) {
        $apk = "app\build\outputs\apk\release\app-release.apk"
        if (-not (Test-Path $apk)) {
            Write-Error "未找到正式发布包: $apk"
            exit 1
        }
        powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\dev\signature-check.ps1" -Apk $apk
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
}

Write-Host "=== 全部工程化门禁通过 ==="

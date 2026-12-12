[CmdletBinding()]
param(
    # 版本号显式传入，脚本不猜
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^\d+\.\d+\.\d+$')]
    [string]$VersionName,

    [Parameter(Mandatory = $true)]
    [ValidateRange(1, 2147483647)]
    [int]$VersionCode,

    # 发版说明 Markdown 文件路径；缺省时从 CHANGELOG.md 的对应版本段落摘取
    [string]$ReleaseNotesFile = "",

    # 只构建不发布（本地出包自测）
    [switch]$SkipPublish,

    # 只发布已构建的 APK，不重新构建
    [switch]$SkipBuild,

    # 跳过 git push（本地演练）
    [switch]$SkipPush
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $repoRoot

$tag = "v$VersionName"
$apk = Join-Path $repoRoot "app/build/outputs/apk/release/app-release.apk"
$gradleFile = Join-Path $repoRoot "app/build.gradle.kts"

# v1.2.1 / v1.3.0 / v1.3.1 全部由这张证书签发；换证书会导致老用户无法覆盖安装
$expectedCertSha256 = "d9ba889495d9d40ae9572a4e1455b9c24b789c9ae1aa26b8b3ac8324d2581ff7"

function Write-Step([string]$Text) {
    Write-Host ""
    Write-Host "==> $Text"
}

# ---------------------------------------------------------------------------
# 0. 环境：JDK / Android SDK
# ---------------------------------------------------------------------------

# 本机 PATH 里没有 java，优先用 MOYUE_JAVA_HOME（用户级环境变量，见 AGENTS.md）
if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $candidate = $env:MOYUE_JAVA_HOME
    if ([string]::IsNullOrWhiteSpace($candidate)) {
        $candidate = [Environment]::GetEnvironmentVariable("MOYUE_JAVA_HOME", "User")
    }
    if (-not [string]::IsNullOrWhiteSpace($candidate) -and (Test-Path $candidate)) {
        $env:JAVA_HOME = $candidate
        $env:PATH = "$candidate\bin;$env:PATH"
    }
}
if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME) -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin/java.exe"))) {
    throw "找不到 JDK 17。请设置 JAVA_HOME，或按 AGENTS.md「如何运行」配置 MOYUE_JAVA_HOME。"
}

# Android SDK：local.properties（Gradle 已在用）→ MOYUE_ANDROID_SDK → ANDROID_HOME → ANDROID_SDK_ROOT
if ([string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
    $localProps = Join-Path $repoRoot "local.properties"
    if (Test-Path $localProps) {
        $line = Select-String -LiteralPath $localProps -Pattern '^\s*sdk\.dir\s*=\s*(.+)$' | Select-Object -First 1
        if ($line) {
            $sdkDir = $line.Matches[0].Groups[1].Value.Trim()
            # properties 文件里 Windows 路径写作 C\:\\Users\\...，需要反转义
            $sdkDir = $sdkDir -replace '\\([:\\/])', '$1'
            if (Test-Path $sdkDir) { $env:ANDROID_HOME = $sdkDir }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
    $sdkCandidate = if ($env:MOYUE_ANDROID_SDK) { $env:MOYUE_ANDROID_SDK } else { [Environment]::GetEnvironmentVariable("MOYUE_ANDROID_SDK", "User") }
    if (-not [string]::IsNullOrWhiteSpace($sdkCandidate) -and (Test-Path $sdkCandidate)) {
        $env:ANDROID_HOME = $sdkCandidate
    }
}
if ([string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) { $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT }
if ([string]::IsNullOrWhiteSpace($env:ANDROID_HOME) -or -not (Test-Path $env:ANDROID_HOME)) {
    throw "找不到 Android SDK。请设置 ANDROID_HOME 或在 local.properties 写 sdk.dir。"
}
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

# ---------------------------------------------------------------------------
# 1. 口令与密钥：用户级环境变量 → 当前进程
# ---------------------------------------------------------------------------
# 口令只用环境变量传递，磁盘上除 keystore 本身外不留任何明文。
$secretNames = @("MOYUE_RELEASE_STORE_PASSWORD", "MOYUE_RELEASE_KEY_ALIAS", "MOYUE_RELEASE_KEY_PASSWORD", "MOYUE_RELEASE_KEYSTORE")
foreach ($name in $secretNames) {
    if (-not [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) { continue }
    $value = [Environment]::GetEnvironmentVariable($name, "User")
    if (-not [string]::IsNullOrWhiteSpace($value)) {
        Set-Item -Path "env:$name" -Value $value
    }
}

if ([string]::IsNullOrWhiteSpace($env:MOYUE_RELEASE_STORE_PASSWORD)) {
    throw "缺少 MOYUE_RELEASE_STORE_PASSWORD。请先运行 scripts\set-release-env.ps1（或参照 AGENTS.md「发版与签名」手动配置）。"
}

$keystorePath = if ($env:MOYUE_RELEASE_KEYSTORE) {
    $env:MOYUE_RELEASE_KEYSTORE
} else {
    Join-Path $env:USERPROFILE "keys/moyue-release.keystore"
}
if (-not (Test-Path $keystorePath)) {
    throw "找不到密钥文件：$keystorePath（严禁重新生成，备份位置见 AGENTS.md）"
}

# ---------------------------------------------------------------------------
# 2. 前置检查：分支、工作区、tag
# ---------------------------------------------------------------------------
Write-Step "检查发版前置条件"

$branch = (git rev-parse --abbrev-ref HEAD).Trim()
if ($branch -ne "main") { throw "当前分支是 $branch，发版必须从 main 进行。" }

if (git tag --list $tag) { throw "标签已存在：$tag（发版前先确认是否需要递增版本号）" }

if ((git status --porcelain)) {
    throw "工作区不干净。发版前请先提交（APK 会被构建，不会入库）。"
}

if (-not $SkipPush) {
    $env:GIT_TERMINAL_PROMPT = "0"
    # 只读检查远端可达，避免构建十分钟后在推送时才发现凭据失效
    git ls-remote --exit-code origin main *> $null
    if ($LASTEXITCODE -ne 0) { throw "无法访问 origin，请先确认 GitHub 凭据。" }
}

# ---------------------------------------------------------------------------
# 3. 版本号对齐（改动会立即提交，保持工作区干净）
# ---------------------------------------------------------------------------
Write-Step "对齐版本号 $VersionName ($VersionCode)"

$gradleText = [IO.File]::ReadAllText($gradleFile)
$codeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
$nameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
if (-not $codeMatch.Success) { throw "无法从 app/build.gradle.kts 读取 versionCode" }
if (-not $nameMatch.Success) { throw "无法从 app/build.gradle.kts 读取 versionName" }

$actualCode = [int]$codeMatch.Groups[1].Value
$actualName = $nameMatch.Groups[1].Value

if ($actualCode -ne $VersionCode -or $actualName -ne $VersionName) {
    $gradleText = [regex]::Replace($gradleText, 'versionCode\s*=\s*\d+', "versionCode = $VersionCode")
    $gradleText = [regex]::Replace($gradleText, 'versionName\s*=\s*"[^"]+"', "versionName = `"$VersionName`"")
    [IO.File]::WriteAllText($gradleFile, $gradleText, [Text.UTF8Encoding]::new($false))

    git add -- app/build.gradle.kts
    if ($LASTEXITCODE -ne 0) { throw "git add 失败" }
    git -c core.quotepath=false commit -m "chore: release $tag" -- app/build.gradle.kts
    if ($LASTEXITCODE -ne 0) { throw "提交版本号失败" }

    if (-not $SkipPush) {
        git push origin main
        if ($LASTEXITCODE -ne 0) { throw "推送 main 失败" }
    }
    Write-Host "已把 app/build.gradle.kts 改为 $VersionName ($VersionCode) 并提交"
} else {
    Write-Host "版本号已是 $VersionName ($VersionCode)，无需改动"
    # 迭代中已提前改好版本号时，上面的分支不会执行，main 也不会被推送。
    # 那样 tag 会指向一个远端不存在的提交（1.3.8 就踩过一次），
    # 所以这里补一次「本地领先就推」。
    if (-not $SkipPush) {
        $localHead = (git rev-parse HEAD).Trim()
        $remoteLine = (git ls-remote origin refs/heads/main)
        if ($LASTEXITCODE -ne 0) { throw "无法读取 origin/main" }
        $remoteHead = if ($remoteLine) { ($remoteLine -split "`t")[0].Trim() } else { "" }
        if ($localHead -ne $remoteHead) {
            git push origin main
            if ($LASTEXITCODE -ne 0) { throw "推送 main 失败" }
        }
    }
}

# ---------------------------------------------------------------------------
# 4. 构建
# ---------------------------------------------------------------------------
if (-not $SkipBuild) {
    Write-Step "运行单测并构建 Release"
    & (Join-Path $repoRoot "gradlew.bat") "--no-daemon" "--console=plain" "testReleaseUnitTest" "assembleRelease"
    if ($LASTEXITCODE -ne 0) { throw "构建失败（单测或打包）。检查上方输出，注意 --console=plain 下失败信息可能被 warning 淹没。" }
}

if (-not (Test-Path $apk)) { throw "找不到 Release APK：$apk" }

# ---------------------------------------------------------------------------
# 5. 签名校验：证书指纹必须与历史版本一致
# ---------------------------------------------------------------------------
Write-Step "校验证书指纹"

$apksigner = Join-Path $env:ANDROID_HOME "build-tools/34.0.0/apksigner.bat"
if (-not (Test-Path $apksigner)) { throw "找不到 apksigner：$apksigner（需要 build-tools;34.0.0）" }

$certDump = & $apksigner verify --print-certs $apk 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) { throw "APK 未签名或签名损坏：`n$certDump" }
$certMatch = [regex]::Match($certDump, 'SHA-256 digest:\s*([0-9a-fA-F]{64})')
if (-not $certMatch.Success) { throw "无法从 apksigner 输出解析证书指纹：`n$certDump" }
$certSha256 = $certMatch.Groups[1].Value.ToLowerInvariant()
if ($certSha256 -ne $expectedCertSha256) {
    throw "证书指纹不匹配！`n  期望：$expectedCertSha256`n  实际：$certSha256`n换证书会让老用户无法覆盖安装，已中止发布。"
}

# 包名必须正好是 com.moyue.comic。debug 变体带 .debug 后缀（debug.keystore 签名），
# 误发出去等于换了个新应用，老用户既收不到也装不上。
$aapt = Join-Path $env:ANDROID_HOME "build-tools/34.0.0/aapt.exe"
if (-not (Test-Path $aapt)) { throw "找不到 aapt：$aapt（需要 build-tools;34.0.0）" }
$badging = & $aapt dump badging $apk 2>&1 | Out-String
$pkgMatch = [regex]::Match($badging, "package: name='([^']+)'")
if (-not $pkgMatch.Success) { throw "无法从 aapt 输出解析包名：`n$badging" }
$appId = $pkgMatch.Groups[1].Value
if ($appId -ne "com.moyue.comic") {
    throw "包名不是 com.moyue.comic（实际：$appId），已中止发布——检查是否误用了 debug 变体。"
}

$apkSha256 = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$apkSizeMb = [math]::Round((Get-Item $apk).Length / 1MB, 2)
$assetName = "MoyueComic-$tag-release.apk"

Write-Host ""
Write-Host "APK      : $apk"
Write-Host "大小     : $apkSizeMb MB"
Write-Host "SHA-256  : $apkSha256"
Write-Host "证书     : $certSha256（与历史版本一致）"

if ($SkipPublish) {
    Write-Host ""
    Write-Host "已跳过发布（-SkipPublish）。"
    exit 0
}

# ---------------------------------------------------------------------------
# 6. 发布说明
# ---------------------------------------------------------------------------
if ([string]::IsNullOrWhiteSpace($ReleaseNotesFile)) {
    $changelogPath = Join-Path $repoRoot "CHANGELOG.md"
    $body = "# 墨阅漫画 Moyue Comic $tag"
    if (Test-Path $changelogPath) {
        $changelog = [IO.File]::ReadAllText($changelogPath)
        $pattern = "(?ms)^##\s*\[$([regex]::Escape($VersionName))\][^\n]*\n(.*?)(?=^##\s*\[|\z)"
        $m = [regex]::Match($changelog, $pattern)
        if ($m.Success -and $m.Groups[1].Value.Trim()) {
            $body += "`n`n" + $m.Groups[1].Value.Trim()
        }
    }
} else {
    if (-not (Test-Path $ReleaseNotesFile)) { throw "找不到发版说明文件：$ReleaseNotesFile" }
    $body = [IO.File]::ReadAllText($ReleaseNotesFile)
}
$body += "`n`n---`n`n**SHA-256**: ``$apkSha256``"

# ---------------------------------------------------------------------------
# 7. 打 tag、推送、创建 GitHub Release
# ---------------------------------------------------------------------------
Write-Step "创建标签 $tag 并发布"

# gh CLI 未安装，走 REST API；token 取自 git credential（gho_ 前缀）
# 注意：PS 5.1 把字符串管道喂给原生 git 时会丢协议行（`chcp 65001` 下必现），
# git 直接报 "refusing to work with credential missing protocol field"。
# 2026-12-12 发 v1.5.1 就栽在这里，改成「临时文件 + cmd 重定向」，绕开 PowerShell 管道编码。
$tmpIn = Join-Path ([IO.Path]::GetTempPath()) ("moyue-cred-" + [guid]::NewGuid().ToString("N") + ".in")
$tmpOut = [IO.Path]::ChangeExtension($tmpIn, ".out")
try {
    [IO.File]::WriteAllText($tmpIn, "protocol=https`nhost=github.com`n`n", (New-Object System.Text.UTF8Encoding($false)))
    $null = cmd /c "git credential fill < `"$tmpIn`" > `"$tmpOut`" 2>&1"
    $creds = if (Test-Path -LiteralPath $tmpOut) { Get-Content -LiteralPath $tmpOut } else { @() }
} finally {
    Remove-Item -LiteralPath $tmpIn, $tmpOut -Force -ErrorAction SilentlyContinue
}
$token = ($creds | Where-Object { $_ -match "^password=" }) -replace "^password=", ""
$token = "$token".Trim()
if ([string]::IsNullOrWhiteSpace($token)) { throw "无法从 git credential 取得 GitHub token（需要 github.com 的 HTTPS 凭据）" }

git tag $tag
if ($LASTEXITCODE -ne 0) { throw "创建标签失败" }

if (-not $SkipPush) {
    git push origin $tag
    if ($LASTEXITCODE -ne 0) { throw "推送标签失败" }
}

$headers = @{
    Authorization = "token $token"
    Accept        = "application/vnd.github+json"
    "User-Agent"  = "moyue-release"
}
$releaseBody = @{
    tag_name         = $tag
    target_commitish = "main"
    name             = "Moyue Comic $tag"
    draft            = $false
    prerelease       = $false
    body             = $body
} | ConvertTo-Json -Depth 5

$release = Invoke-RestMethod -Uri "https://api.github.com/repos/KLsingDis/moyue-comic/releases" -Method Post `
    -Headers $headers -Body ([Text.Encoding]::UTF8.GetBytes($releaseBody)) -ContentType "application/json; charset=utf-8"

$uploadUrl = ($release.upload_url -replace "\{.*\}", "") + "?name=$assetName"
$asset = Invoke-RestMethod -Uri $uploadUrl -Method Post -Headers @{
    Authorization  = "token $token"
    Accept         = "application/vnd.github+json"
    "User-Agent"   = "moyue-release"
    "Content-Type" = "application/vnd.android.package-archive"
} -InFile $apk

Write-Host ""
Write-Host "已发布：$($release.html_url)"
Write-Host "附件  ：$($asset.name)（$($asset.size) 字节）"

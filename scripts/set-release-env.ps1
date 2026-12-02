[CmdletBinding()]
param()

# 一次性把墨阅 Release 签名口令写入当前用户的用户级环境变量。
# 口令只在内存中读取，不落盘、不进仓库、不进命令行历史。
# 运行方式：powershell -File scripts\set-release-env.ps1

$ErrorActionPreference = "Stop"

function Read-Secret([string]$Prompt) {
    $secure = Read-Host -Prompt $Prompt -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}

Write-Host "配置墨阅漫画 Release 签名环境变量"
Write-Host "口令输入不回显；仅写入当前用户作用域（HKCU），不入库。"
Write-Host ""

$keystoreDefault = Join-Path $env:USERPROFILE "keys\moyue-release.keystore"
$keystore = Read-Host -Prompt "密钥文件路径 [$keystoreDefault]"
if ([string]::IsNullOrWhiteSpace($keystore)) { $keystore = $keystoreDefault }
if (-not (Test-Path $keystore)) { throw "密钥文件不存在：$keystore" }

$storePassword = Read-Secret "storePassword（keystore 密码）"
$keyAlias = Read-Host -Prompt "keyAlias [moyue]"
if ([string]::IsNullOrWhiteSpace($keyAlias)) { $keyAlias = "moyue" }
$keyPassword = Read-Secret "keyPassword（alias 的密钥密码）"

$values = [ordered]@{
    MOYUE_RELEASE_KEYSTORE        = (Resolve-Path $keystore).Path
    MOYUE_RELEASE_STORE_PASSWORD  = $storePassword
    MOYUE_RELEASE_KEY_ALIAS       = $keyAlias
    MOYUE_RELEASE_KEY_PASSWORD    = $keyPassword
}

foreach ($entry in $values.GetEnumerator()) {
    if ([string]::IsNullOrWhiteSpace($entry.Value)) {
        throw "$($entry.Key) 为空，未写入任何变量。"
    }
}

foreach ($entry in $values.GetEnumerator()) {
    [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, "User")
    Set-Item -Path "env:$($entry.Key)" -Value $entry.Value
    Write-Host "已设置 $($entry.Key)"
}

Write-Host ""
Write-Host "完成。新开的会话会继承这些变量；发版用："
Write-Host '  .\scripts\release.ps1 -VersionName 1.3.2 -VersionCode 7'

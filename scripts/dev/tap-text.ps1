<#
.SYNOPSIS
    按屏幕上的文字定位并点击/读取控件，避免记死坐标。

.DESCRIPTION
    墨水屏阅读器上做真机验收时，设置页的滚动位置每次都差十几像素，
    记死坐标会点空（点空还可能翻页、误触）。这里用 uiautomator dump
    找到文字节点，取 bounds 中心点击。

    注意：adb pull 的 XML 是 UTF-8，必须显式按 UTF-8 读，
    直接 `adb shell cat` 会被控制台 GBK 转码成乱码。

.PARAMETER Text
    目标文字（精确匹配优先，找不到时退化为「包含」匹配）。

.PARAMETER Wait
    点击后等待秒数。

.PARAMETER Dry
    只打印找到的坐标，不点击。

.EXAMPLE
    .\scripts\dev\tap-text.ps1 适应宽度
    .\scripts\dev\tap-text.ps1 标准 -Dry
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$Text,
    [int]$Wait = 1,
    [switch]$Dry,
    [string]$Adb
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$tmp = Join-Path $root 'build\dev\ui-dump'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

function Resolve-Adb {
    if ($Adb) { return $Adb }
    foreach ($envName in @('ANDROID_HOME', 'ANDROID_SDK_ROOT', 'MOYUE_ANDROID_SDK')) {
        $base = [Environment]::GetEnvironmentVariable($envName)
        if ($base) {
            $p = Join-Path $base 'platform-tools\adb.exe'
            if (Test-Path $p) { return $p }
        }
    }
    throw "找不到 adb。请用 -Adb 指定路径，或设置 ANDROID_HOME。"
}

$adb = Resolve-Adb
$remote = '/sdcard/moyue_ui.xml'
$local = Join-Path $tmp 'ui.xml'
& $adb shell uiautomator dump $remote | Out-Null
& $adb pull $remote $local | Out-Null
& $adb shell rm -f $remote | Out-Null

$xmlText = [IO.File]::ReadAllText($local, [Text.Encoding]::UTF8)
[xml]$doc = $xmlText
$nodes = $doc.SelectNodes('//node[@text]')

function Get-Bounds($node) {
    $b = $node.GetAttribute('bounds')   # [x1,y1][x2,y2]
    $m = [regex]::Match($b, '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')
    if (-not $m.Success) { return $null }
    $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
    $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
    $cx = [int](($x1 + $x2) / 2); $cy = [int](($y1 + $y2) / 2)
    return [int[]]@($cx, $cy, $x1, $y1, $x2, $y2)
}

$hit = $null
foreach ($n in $nodes) { if ($n.GetAttribute('text') -eq $Text) { $hit = $n; break } }
if (-not $hit) {
    foreach ($n in $nodes) { if ($n.GetAttribute('text') -like "*$Text*") { $hit = $n; break } }
}
if (-not $hit) {
    $all = ($nodes | ForEach-Object { $_.GetAttribute('text') }) -join ' | '
    Write-Host "找不到文字：$Text"
    Write-Host "当前屏幕文字：$all"
    exit 1
}

$b = Get-Bounds $hit
if (-not $b) { Write-Host "节点没有可用 bounds：$Text"; exit 1 }
$cx = [int]$b[0]; $cy = [int]$b[1]

Write-Host ("{0} -> ({1},{2}) bounds=[{3},{4}][{5},{6}]" -f $Text, $cx, $cy, $b[2], $b[3], $b[4], $b[5])
if ($Dry) { exit 0 }

& $adb shell input tap $cx $cy
if ($Wait -gt 0) { Start-Sleep -Seconds $Wait }
exit 0

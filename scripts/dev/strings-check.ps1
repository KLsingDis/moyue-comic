<#
.SYNOPSIS
    Gate: all locale strings.xml files must define the same string names,
    the same count, and the same printf placeholders per name.

.DESCRIPTION
    The project keeps five copies of strings.xml
    (values / values-zh / values-zh-rTW / values-zh-rHK / values-ja).
    A new string added to only one of them ships as a blank label in the
    other four locales; a dropped %1$d ships as a crash (IllegalFormatException)
    or a missing page number. Both have happened during UI iterations, so the
    rule needs an exit code instead of a checklist.

    Exit codes:
      0 = all locales consistent
      1 = mismatch (missing/extra string, count differs, placeholder differs)
      2 = setup error (resource dir not found)

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts\dev\strings-check.ps1
#>
[CmdletBinding()]
param(
    [string]$ResDir
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (-not $ResDir) { $ResDir = Join-Path $root 'app\src\main\res' }
if (-not (Test-Path $ResDir)) {
    Write-Host "strings-check: resource dir not found: $ResDir"
    exit 2
}

$files = Get-ChildItem -Path $ResDir -Directory -Filter 'values*' |
    ForEach-Object {
        $p = Join-Path $_.FullName 'strings.xml'
        if (Test-Path $p) {
            [pscustomobject]@{ Locale = $_.Name; Path = $p }
        }
    } | Sort-Object Locale

if ($files.Count -eq 0) {
    Write-Host "strings-check: no values*/strings.xml found under $ResDir"
    exit 2
}

$map = @{}
$order = @()
$dupes = @()

foreach ($f in $files) {
    [xml]$xml = Get-Content -LiteralPath $f.Path -Encoding UTF8 -Raw
    $entries = @{}
    $names = @()
    foreach ($node in $xml.SelectNodes('/resources/string')) {
        $name = $node.GetAttribute('name')
        if ($entries.ContainsKey($name)) { $dupes += "$($f.Locale):$name" }
        $entries[$name] = $node.InnerText
        $names += $name
    }
    $map[$f.Locale] = $entries
    $order += [pscustomobject]@{ Locale = $f.Locale; Count = $names.Count; Names = $names }
}

$failed = $false

# 1) duplicate names inside one file
if ($dupes.Count -gt 0) {
    Write-Host "FAIL duplicate string names:"
    $dupes | ForEach-Object { Write-Host "  $_" }
    $failed = $true
}

# 2) count parity
$counts = ($order | ForEach-Object { $_.Count } | Sort-Object -Unique)
if ($counts.Count -ne 1) {
    Write-Host "FAIL string count differs:"
    $order | ForEach-Object { Write-Host ("  {0}: {1}" -f $_.Locale, $_.Count) }
    $failed = $true
}

# 3) name parity against the reference locale (values)
$ref = $order | Where-Object { $_.Locale -eq 'values' } | Select-Object -First 1
if (-not $ref) { $ref = $order[0] }
$refNames = @($ref.Names)
foreach ($loc in $order) {
    if ($loc.Locale -eq $ref.Locale) { continue }
    $missing = $refNames | Where-Object { -not $map[$loc.Locale].ContainsKey($_) }
    $extra = @($loc.Names | Where-Object { -not $map[$ref.Locale].ContainsKey($_) })
    if ($missing) {
        Write-Host ("FAIL {0} missing {1}:" -f $loc.Locale, $missing.Count)
        $missing | ForEach-Object { Write-Host "  $_" }
        $failed = $true
    }
    if ($extra.Count -gt 0) {
        Write-Host ("FAIL {0} has {1} extra:" -f $loc.Locale, $extra.Count)
        $extra | ForEach-Object { Write-Host "  $_" }
        $failed = $true
    }
}

# 4) printf placeholder parity (e.g. %1$d, %2$s)
function Get-Placeholders([string]$text) {
    $set = @()
    foreach ($m in [regex]::Matches($text, '%(\d+)\$[sd]')) {
        $set += $m.Value
    }
    return (($set | Sort-Object -Unique) -join ',')
}

foreach ($name in $refNames) {
    if (-not $map[$ref.Locale].ContainsKey($name)) { continue }
    $expected = Get-Placeholders $map[$ref.Locale][$name]
    foreach ($loc in $order) {
        if ($loc.Locale -eq $ref.Locale) { continue }
        if (-not $map[$loc.Locale].ContainsKey($name)) { continue }
        $actual = Get-Placeholders $map[$loc.Locale][$name]
        if ($actual -ne $expected) {
            Write-Host ("FAIL placeholder mismatch {0} / {1}: expected [{2}] got [{3}]" -f $name, $loc.Locale, $expected, $actual)
            $failed = $true
        }
    }
}

if ($failed) {
    Write-Host "strings-check: FAILED"
    exit 1
}

Write-Host ("strings-check: OK ({0} locales, {1} strings each)" -f $order.Count, $counts[0])
exit 0

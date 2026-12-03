<#
.SYNOPSIS
    设备像素门禁：验证阅读页真的按 1:1 把位图画到屏幕上（1.3.7 密度放大 bug 的防复发闸门）。

.DESCRIPTION
    1.3.7 的根因不在解码、也不在裁边，而在最后一步绘制：
    `ImageView.setImageBitmap()` 把位图包成 BitmapDrawable，按
    `displayMetrics.densityDpi / bitmap.density` 再缩放一次。本机是 300/212 = 1.415，
    于是画面被放大 1.415 倍、右侧与底部被裁，任意倍率双线性重采样又把细线糊掉。

    这个脚本不看代码、只量屏幕：用固定几何样张（758×1424、每 100px 一条网格线、
    外圈 4px 边框），在「适应宽度 + 裁边关闭」下截屏，断言
      · 每条网格线的屏幕位置 = 100 × (屏宽 / 758)；
      · 右侧外框必须可见（1.415 倍时它会被推出屏幕）；
      · 横向网格间距同样按该比例；
    任何一条不满足 → exit 1。

    用法（需要设备 + 已安装 release 包 + 已打开几何样张）：
        .\scripts\dev\geometry-check.ps1 -Capture
        .\scripts\dev\geometry-check.ps1 -Shot build\dev\geometry-check\shot.png
        .\scripts\dev\geometry-check.ps1 -SelfTest

    -SelfTest 是本脚本的自检：现场生成「正确渲染」与「1.415 倍伪造 bug」两张图，
    正确图必须通过、伪造图必须失败；两者都符合预期才 exit 0。
    这样门禁本身不会退化成永远绿的空断言。

    前提（设备模式）：阅读器里打开 `zz_geometry.cbz`，设置页选「适应宽度」、
    裁边「关闭」（都是默认值）。样张可用 `-MakeSample` 生成并推送到设备。
#>
[CmdletBinding()]
param(
    # 从当前设备截屏后校验
    [switch]$Capture,
    # 校验已有截图
    [string]$Shot,
    # 自检：正确图必须过、1.415× 伪造图必须红
    [switch]$SelfTest,
    # 生成几何样张 zz_geometry.cbz 并推送到设备，然后退出
    [switch]$MakeSample,
    # 设备上样张的路径（-MakeSample / -Capture 使用）
    [string]$SampleRemote = "/sdcard/Download/漫画/zz_geometry.cbz",
    [string]$Adb
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$outDir = Join-Path $root 'build\dev\geometry-check'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# 样张几何常量：改样张必须同步这里
$PAGE_W = 758
$PAGE_H = 1424
$GRID_STEP = 100

function Resolve-Adb {
    if ($Adb) { return $Adb }
    foreach ($envName in @('ANDROID_HOME', 'ANDROID_SDK_ROOT', 'MOYUE_ANDROID_SDK')) {
        $base = [Environment]::GetEnvironmentVariable($envName)
        if ($base) {
            $p = Join-Path $base 'platform-tools\adb.exe'
            if (Test-Path $p) { return $p }
        }
    }
    $fallback = 'C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk\platform-tools\adb.exe'
    if (Test-Path $fallback) { return $fallback }
    throw "找不到 adb。请用 -Adb 指定路径，或设置 ANDROID_HOME。"
}

# ---------------- 像素分析（C#，避免 77 万像素在 PowerShell 里跑几十秒） ----------------
Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.Collections.Generic;
using System.Globalization;
using System.Text;

public static class GeoGate
{
    const int STEP = 100;      // 样张网格间距（源像素）
    const int PAGE_W = 758;    // 样张宽度（源像素）

    static int Luma(int p)
    {
        return (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 151 + (p & 0xFF) * 28) >> 8;
    }

    static int[] Load(string path, out int w, out int h)
    {
        using (var bmp = new Bitmap(path))
        {
            w = bmp.Width; h = bmp.Height;
            var rect = new Rectangle(0, 0, w, h);
            var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            try
            {
                var px = new int[w * h];
                for (int y = 0; y < h; y++)
                    System.Runtime.InteropServices.Marshal.Copy(
                        IntPtr.Add(data.Scan0, y * data.Stride), px, y * w, w);
                return px;
            }
            finally { bmp.UnlockBits(data); }
        }
    }

    static List<int> Groups(bool[] hit, int min, int max)
    {
        var centers = new List<int>();
        int start = -1;
        for (int i = min; i <= max; i++)
        {
            if (hit[i] && start < 0) start = i;
            else if (!hit[i] && start >= 0)
            {
                centers.Add((start + i - 1) / 2);
                start = -1;
            }
        }
        if (start >= 0) centers.Add((start + max) / 2);
        return centers;
    }

    /// <summary>返回 "PASS ..." 或 "FAIL ..."，分号分隔细节。</summary>
    public static string Analyze(string path)
    {
        int w, h;
        int[] px = Load(path, out w, out h);
        var sb = new StringBuilder();
        var fails = new List<string>();
        sb.AppendFormat(CultureInfo.InvariantCulture, "image={0}x{1}", w, h);

        // 1) 找页面顶框：第一行「超过 55% 宽度都是暗像素」。
        //    顶栏标题/返回 chip 达不到这个比例，页面外框一定能达到。
        int frameTop = -1;
        for (int y = 40; y < h; y++)
        {
            int n = 0;
            int row = y * w;
            for (int x = 0; x < w; x++) if (Luma(px[row + x]) < 110) n++;
            if (n > w * 0.55) { frameTop = y; break; }
        }
        if (frameTop < 0)
            return "FAIL 找不到页面顶框（样张没打开 / 图片区被遮挡）; " + sb;
        sb.AppendFormat(CultureInfo.InvariantCulture, "; frameTop={0}", frameTop);

        // 2) 期望比例：适应宽度下位图宽度 == 图片区宽度（截图含整个窗口，页面从 x=0 开始）
        double s = (double)w / PAGE_W;
        double step = STEP * s;
        double tol = Math.Max(2.0, Math.Round(2.0 * s));
        int originY = frameTop - 2;   // 样张外框中心在源 y=2

        // 3) 竖向：一列里超过 50% 图片高度是暗像素 → 网格线 / 外框
        int top = frameTop + 4;
        int imgH = h - top - 2;
        var colHit = new bool[w];
        for (int x = 0; x < w; x++)
        {
            int n = 0;
            for (int y = top; y < h - 2; y++) if (Luma(px[y * w + x]) < 110) n++;
            colHit[x] = n > imgH * 0.50;
        }
        var vCenters = Groups(colHit, 0, w - 1);
        var vText = new StringBuilder();
        foreach (int c in vCenters) vText.Append(c).Append(' ');
        sb.AppendFormat(CultureInfo.InvariantCulture, "; vCenters=[{0}] expectedStep={1:F1}", vText.ToString().Trim(), step);

        // 4) 仿射断言：每条期望竖线都要在 ±tol 内找到实测线
        int expectedV = 0, matchedV = 0;
        for (int i = 1; ; i++)
        {
            double ex = STEP * i * s;
            if (ex > w - 6) break;
            expectedV++;
            bool ok = false;
            foreach (int c in vCenters) if (Math.Abs(c - ex) <= tol) { ok = true; break; }
            if (ok) matchedV++;
            else fails.Add(string.Format(CultureInfo.InvariantCulture, "缺竖线 x≈{0:F0}", ex));
        }
        if (expectedV < 5) fails.Add("期望竖线太少，样张几何不对（应 ≥5 条）");
        if (matchedV != expectedV)
            fails.Add(string.Format(CultureInfo.InvariantCulture, "竖线只对上 {0}/{1}", matchedV, expectedV));

        // 5) 右外框必须可见：1.415 倍时它被推到屏幕外，这正是「右边少一截」
        double exRight = (PAGE_W - 3) * s;
        bool rightFrame = false;
        foreach (int c in vCenters) if (Math.Abs(c - exRight) <= tol + 1) { rightFrame = true; break; }
        if (!rightFrame)
        {
            int lo = Math.Max(0, (int)Math.Round(exRight) - 6);
            int hi = Math.Min(w - 1, (int)Math.Round(exRight) + 6);
            int best = 0;
            for (int x = lo; x <= hi; x++)
            {
                int n = 0;
                for (int y = top; y < h - 2; y++) if (Luma(px[y * w + x]) < 110) n++;
                if (n > best) best = n;
            }
            rightFrame = best > imgH * 0.45;
        }
        if (!rightFrame)
            fails.Add(string.Format(CultureInfo.InvariantCulture, "右外框不可见（期望 x≈{0:F0}）→ 画面右侧被裁", exRight));

        // 6) 横向：一行里超过 55% 宽度是暗像素 → 横线
        var rowHit = new bool[h];
        for (int y = top; y < h - 2; y++)
        {
            int n = 0;
            int row = y * w;
            for (int x = 4; x < w - 4; x++) if (Luma(px[row + x]) < 110) n++;
            rowHit[y] = n > (w - 8) * 0.55;
        }
        var hCenters = Groups(rowHit, top, h - 3);
        int expectedH = 0, matchedH = 0;
        for (int i = 1; ; i++)
        {
            double ey = originY + STEP * i * s;
            if (ey > h - 8) break;
            expectedH++;
            bool ok = false;
            foreach (int c in hCenters) if (Math.Abs(c - ey) <= tol) { ok = true; break; }
            if (ok) matchedH++;
            else fails.Add(string.Format(CultureInfo.InvariantCulture, "缺横线 y≈{0:F0}", ey));
        }
        if (expectedH < 5) fails.Add("期望横线太少，样张或图片区高度不对（应 ≥5 条）");
        if (matchedH != expectedH)
            fails.Add(string.Format(CultureInfo.InvariantCulture, "横线只对上 {0}/{1}", matchedH, expectedH));

        sb.AppendFormat(CultureInfo.InvariantCulture,
            "; vertical {0}/{1}, horizontal {2}/{3}, rightFrame={4}, scale={5:F4}",
            matchedV, expectedV, matchedH, expectedH, rightFrame, s);

        if (fails.Count == 0) return "PASS " + sb;
        return "FAIL " + string.Join("；", fails) + "; " + sb;
    }
}
'@

function Invoke-Analyze([string]$path) {
    return [GeoGate]::Analyze($path)
}

# ---------------- 样张生成 ----------------
function New-GridPage([string]$path) {
    Add-Type -AssemblyName System.Drawing
    $bmp = New-Object System.Drawing.Bitmap $PAGE_W, $PAGE_H
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::None
    $g.Clear([System.Drawing.Color]::White)
    $pen4 = New-Object System.Drawing.Pen ([System.Drawing.Color]::Black), 4
    $pen3 = New-Object System.Drawing.Pen ([System.Drawing.Color]::Black), 3
    $font = New-Object System.Drawing.Font ('Arial'), 22, ([System.Drawing.FontStyle]::Bold)
    $black = [System.Drawing.Brushes]::Black
    $g.DrawRectangle($pen4, 2, 2, $PAGE_W - 5, $PAGE_H - 5)
    $g.FillRectangle($black, 12, 12, 44, 44)
    for ($y = $GRID_STEP; $y -lt $PAGE_H; $y += $GRID_STEP) {
        $g.DrawLine($pen3, 0, $y, $PAGE_W, $y)
        $g.DrawString(("y=" + $y), $font, $black, 60, ($y + 4))
    }
    for ($x = $GRID_STEP; $x -lt $PAGE_W; $x += $GRID_STEP) {
        $g.DrawLine($pen3, $x, 0, $x, $PAGE_H)
        $g.DrawString(("x=" + $x), $font, $black, ($x + 4), 64)
    }
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose(); $pen3.Dispose(); $pen4.Dispose(); $font.Dispose()
}

function New-Sample {
    $png = Join-Path $outDir 'grid_page.png'
    New-GridPage $png
    $cbz = Join-Path $outDir 'zz_geometry.cbz'
    if (Test-Path $cbz) { Remove-Item $cbz }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::Open($cbz, 'Create')
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $png, 'p001.png') | Out-Null
    $zip.Dispose()
    return $cbz
}

# ---------------- 自检：正确渲染 vs 1.415× 伪造 ----------------
function New-FakeShot([string]$pagePng, [string]$outPath, [double]$scale) {
    Add-Type -AssemblyName System.Drawing
    $w = 758; $h = 1024; $header = 135
    $canvas = New-Object System.Drawing.Bitmap $w, $h
    $g = [System.Drawing.Graphics]::FromImage($canvas)
    $g.Clear([System.Drawing.Color]::White)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::Half
    $page = [System.Drawing.Image]::FromFile($pagePng)
    $dw = [int]($PAGE_W * $scale)
    $dh = [int]($PAGE_H * $scale)
    $g.DrawImage($page, (New-Object System.Drawing.Rectangle 0, $header, $dw, $dh))
    $page.Dispose(); $g.Dispose()
    $canvas.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
    $canvas.Dispose()
}

function Invoke-SelfTest {
    Write-Host "[self-test] 生成几何样张与两张模拟截图…"
    $page = Join-Path $outDir 'grid_page.png'
    New-GridPage $page
    $good = Join-Path $outDir 'selftest_good.png'
    $bad = Join-Path $outDir 'selftest_1.415x.png'
    New-FakeShot $page $good 1.0
    New-FakeShot $page $bad 1.415

    $rGood = Invoke-Analyze $good
    Write-Host ("  good : " + $rGood)
    $rBad = Invoke-Analyze $bad
    Write-Host ("  bad  : " + $rBad)

    $ok = $true
    if (-not $rGood.StartsWith('PASS')) { Write-Host "  ✗ 正确渲染图没有通过 —— 断言过严或检测器坏了"; $ok = $false }
    if ($rBad.StartsWith('PASS')) { Write-Host "  ✗ 1.415× 伪造图竟然通过 —— 门禁形同虚设"; $ok = $false }
    else {
        # 反例必须死在「几何」上，而不是死于截图读取失败
        if ($rBad -match '找不到页面顶框') { Write-Host "  ✗ 伪造图是因为检测不到页面而失败，不是几何断言"; $ok = $false }
    }
    if ($ok) { Write-Host "[self-test] PASS：正确图通过，1.415× 反例被拦下" ; exit 0 }
    Write-Host "[self-test] FAIL"
    exit 1
}

# ---------------- 入口 ----------------
try {
    if ($SelfTest) { Invoke-SelfTest }

    if ($MakeSample) {
        $cbz = New-Sample
        $adb = Resolve-Adb
        & $adb push $cbz $SampleRemote
        if ($LASTEXITCODE -ne 0) { Write-Host "adb push 失败"; exit 2 }
        Write-Host "已推送样张到 $SampleRemote"
        Write-Host "下一步：打开该包 → 设置页选「适应宽度」+ 裁边「关闭」→ 再跑 -Capture"
        exit 0
    }

    if (-not $Shot) {
        if (-not $Capture) {
            Write-Host "用法：-SelfTest | -MakeSample | -Capture | -Shot <png>"
            exit 2
        }
        $adb = Resolve-Adb
        $remote = '/sdcard/Download/moyue_geometry_shot.png'
        & $adb shell screencap -p $remote
        $Shot = Join-Path $outDir 'shot.png'
        & $adb pull $remote $Shot | Out-Null
        & $adb shell rm -f $remote | Out-Null
        if (-not (Test-Path $Shot)) { Write-Host "截屏失败：$Shot 不存在"; exit 2 }
    }

    $result = Invoke-Analyze $Shot
    Write-Host $result
    if ($result.StartsWith('PASS')) { exit 0 }
    exit 1
}
catch {
    Write-Host ("geometry-check 出错：" + $_.Exception.Message)
    exit 2
}

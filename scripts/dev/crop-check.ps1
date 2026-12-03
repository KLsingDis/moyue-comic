<#
.SYNOPSIS
    裁边三档真机样张：生成 zz_crop.cbz（白边 / 灰纸 / 大脏点 / 小灰尘四页），并可量截屏白边宽度。

.DESCRIPTION
    单测（PixelMathTest）只能证明算法在合成位图上正确；真机上还有
    「PageImage 裁完再缩放」「矩形对齐」「墨水屏 16 级灰把 240 纸色压成白」
    这些环节，所以需要一个几何已知的样张在屏幕上量。

    四页设计（页面 758×1424，与设备竖屏等宽）：

      第 1 页 白边 + 内容框
          60px 纯白边，内容框 4px 黑线从 (60,60) 到 (698,1364)。
          裁边后内容框应贴到图片区左右边缘 → 量到的左白边 ≈ 0。
          裁边之前左白边 ≈ 60 × 缩放比。

      第 2 页 灰纸 + 浅灰线（防误裁）
          整页 luma 240 的灰纸，左侧 x=40 有一条 3px、luma 200 的竖线。
          自适应阈值 T = clamp(p90-8, 232, 250) = 232，200 < 232 算墨，
          所以任何档位都不许把这条线裁掉（左白边必须 < 40×缩放比）。

      第 3 页 白边 + 大脏点（保守 vs 标准：**不该有差异**）
          80px 纯白边，内容框在 80..678；左白边外侧 (20,700) 有一个
          6×6 的黑点。检测跑在 360px 缩略图上（缩放 2.1×），6×6 会变成
          3×3 成片墨，8 邻域剔除**不会**删它 —— 两档都停在脏点处。
          这是故意的：成片的墨可能是内容（小图钉、标点），不能删。
          → 保守档、标准档左白边都 ≈ (80-20)×s。

      第 4 页 白边 + 2×2 灰尘（原设计为「标准档唯一差异页」，真机未复现）
          80px 纯白边，内容框在 80..678；左白边外侧 (20,700) 有一个
          2×2 的黑点。
          单测里的合成缩略图上它是 1px 孤立点，标准档会剔除；
          真机 360px 缩略图经双线性平滑后它连成一小片，8 邻域判定保留，
          标准档与保守档结果相同（左白边均约 74px）。
          样张保留为「已知边界」基线，原因见
          docs/裁白边最大化方案-v1.md 第 10 节。

      第 5 页 手动裁剪框（-Manual 生成）
          整页 758×1424，内容框故意放在整页 10% 处（76,142)–(682,1282)，
          框外 (30,700) 有一个 10×10 黑块。编辑器里把四边各设为 10%，
          应用后内容框应贴住图片区左右边缘：left≈0 right≈0；
          没生效时左白边 ≈76px（或 30px 的黑块），一眼能看出来。
          手动框的期望边 = round(比例 × 页宽/页高)，与 CropConfig.fractionToPx 一致。

    用法：
        .\scripts\dev\crop-check.ps1 -MakeSample        # 生成并推送 zz_crop.cbz
        .\scripts\dev\crop-check.ps1 -Manual           # 追加 P5 手动框页并推送
        .\scripts\dev\crop-check.ps1 -Shot <png>        # 量一张截屏的白边
        .\scripts\dev\crop-check.ps1 -Capture           # 现截一张再量

    测量口径：图片区从顶栏下沿到屏幕底部，取该区域内 luma < 235 的包围盒，
    输出左/右/上/下四条到边缘的像素距离。
#>
[CmdletBinding()]
param(
    [switch]$MakeSample,
    [switch]$Manual,
    [switch]$Capture,
    [string]$Shot,
    [string]$SampleRemote = "/sdcard/Download/漫画/zz_crop.cbz",
    [string]$Adb
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$outDir = Join-Path $root 'build\dev\crop-check'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

$PAGE_W = 758
$PAGE_H = 1424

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

Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Imaging;

public static class CropProbe
{
    /// <summary>
    /// 结构包围盒：一列里 ≥10% 的行是墨才算「内容列」，一行里 ≥10% 的列是墨才算
    /// 「内容行」。这样：
    ///   · 顶栏分隔线（只有 1 行）被忽略；
    ///   · 屏幕上的悬浮球（68 行 / 875 = 7.8%）被忽略；
    ///   · 页面外框、白边、内容框这些真正贯穿的几何仍然算数。
    /// 返回 "left=.. right=.. top=.. bottom=.. ink=.. area=WxH"。
    /// </summary>
    public static string Measure(string path, int headerY)
    {
        using (var bmp = new Bitmap(path))
        {
            int w = bmp.Width, h = bmp.Height;
            int rows = h - headerY;
            int colThr = Math.Max(8, (int)(rows * 0.10));
            int rowThr = Math.Max(8, (int)(w * 0.10));

            var colInk = new int[w];
            var rowInk = new int[h];
            int ink = 0;
            var rect = new Rectangle(0, 0, w, h);
            var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            try
            {
                var row = new int[w];
                for (int y = headerY; y < h; y++)
                {
                    System.Runtime.InteropServices.Marshal.Copy(
                        IntPtr.Add(data.Scan0, y * data.Stride), row, 0, w);
                    int n = 0;
                    for (int x = 0; x < w; x++)
                    {
                        int p = row[x];
                        int l = (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 151 + (p & 0xFF) * 28) >> 8;
                        if (l < 235) { colInk[x]++; n++; }
                    }
                    rowInk[y] = n; ink += n;
                }
            }
            finally { bmp.UnlockBits(data); }

            int minX = -1, maxX = -1, minY = -1, maxY = -1;
            for (int x = 0; x < w; x++) if (colInk[x] >= colThr) { if (minX < 0) minX = x; maxX = x; }
            for (int y = headerY; y < h; y++) if (rowInk[y] >= rowThr) { if (minY < 0) minY = y; maxY = y; }
            if (minX < 0) return "EMPTY";

            return string.Format(
                "left={0} right={1} top={2} bottom={3} ink={4} area={5}x{6} colThr={7} rowThr={8}",
                minX, w - 1 - maxX, minY - headerY, h - 1 - maxY, ink, w, h, colThr, rowThr);
        }
    }
}
'@

function New-Page([string]$path, [int]$kind) {
    Add-Type -AssemblyName System.Drawing
    $bmp = New-Object System.Drawing.Bitmap $PAGE_W, $PAGE_H
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::None
    $black = [System.Drawing.Color]::FromArgb(255, 0, 0, 0)

    switch ($kind) {
        1 {
            # 60px 白边 + 内容框
            $g.Clear([System.Drawing.Color]::White)
            $pen = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen, 60, 60, 638, 1304)
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 80, 80, 60, 60)
            $font = New-Object System.Drawing.Font 'Arial', 40, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P1 white margin 60px', $font, (New-Object System.Drawing.SolidBrush $black), 90, 200)
            $pen.Dispose(); $font.Dispose()
        }
        2 {
            # luma 240 灰纸 + 3px luma 200 竖线（不得被裁）
            $paper = [System.Drawing.Color]::FromArgb(255, 240, 240, 240)
            $g.Clear($paper)
            $line = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(255, 200, 200, 200)), 3
            $g.DrawLine($line, 40, 160, 40, 1260)
            $g.DrawLine($line, 40, 160, 700, 160)
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 300, 600, 200, 200)
            $font = New-Object System.Drawing.Font 'Arial', 34, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P2 grey paper 240', $font, (New-Object System.Drawing.SolidBrush $black), 120, 860)
            $line.Dispose(); $font.Dispose()
        }
        3 {
            # 80px 白边 + 内容框 + 左白边外侧 6×6 大脏点（成片墨，两档都不该删）
            $g.Clear([System.Drawing.Color]::White)
            $pen = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen, 80, 80, 598, 1264)
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 20, 700, 6, 6)
            $font = New-Object System.Drawing.Font 'Arial', 40, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P3 blob 6x6 at x=20', $font, (New-Object System.Drawing.SolidBrush $black), 110, 200)
            $pen.Dispose(); $font.Dispose()
        }
        4 {
            # 80px 白边 + 内容框 + 左白边外侧 2×2 灰尘（缩略图上约 1px，标准档应剔除）
            $g.Clear([System.Drawing.Color]::White)
            $pen = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen, 80, 80, 598, 1264)
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 20, 700, 2, 2)
            $font = New-Object System.Drawing.Font 'Arial', 40, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P4 dust 2x2 at x=20', $font, (New-Object System.Drawing.SolidBrush $black), 110, 200)
            $pen.Dispose(); $font.Dispose()
        }
        5 {
            # 手动裁剪框：内容框正好在整页 10% 处（76,142)–(682,1282)，
            # 编辑器四边设 10% 应用后，内容框应贴住图片区左右边缘。
            $g.Clear([System.Drawing.Color]::White)
            # 框外标记：手动框生效时必须消失（没裁边时会留在 left≈30px）
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 30, 700, 10, 10)
            $pen = New-Object System.Drawing.Pen $black, 4
            $l = [int][Math]::Round($PAGE_W * 0.1)   # 76
            $t = [int][Math]::Round($PAGE_H * 0.1)   # 142
            $r = [int][Math]::Round($PAGE_W * 0.9)   # 682
            $b = [int][Math]::Round($PAGE_H * 0.9)   # 1282
            $g.DrawRectangle($pen, $l, $t, ($r - $l), ($b - $t))
            # 框内参考：两条内框，验证框内内容不被二次裁
            $g.DrawRectangle($pen, ($l + 20), ($t + 20), ($r - $l - 40), ($b - $t - 40))
            $font = New-Object System.Drawing.Font 'Arial', 40, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P5 manual 10%', $font, (New-Object System.Drawing.SolidBrush $black), ($l + 30), ($t + 40))
            $pen.Dispose(); $font.Dispose()
        }
    }
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
}

function New-Sample([switch]$WithManual) {
    $pngs = @()
    $last = if ($WithManual) { 5 } else { 4 }
    foreach ($k in 1..$last) {
        $p = Join-Path $outDir ("page{0}.png" -f $k)
        if (Test-Path $p) { Remove-Item $p }
        New-Page $p $k
        $pngs += $p
    }
    $cbz = Join-Path $outDir 'zz_crop.cbz'
    if (Test-Path $cbz) { Remove-Item $cbz }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::Open($cbz, 'Create')
    for ($i = 0; $i -lt $pngs.Count; $i++) {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $pngs[$i], ("p{0:000}.png" -f ($i + 1))) | Out-Null
    }
    $zip.Dispose()
    return $cbz
}

# 图片区上沿：顶栏底边那条分隔线正好是单独一行（y=148，luma 207），
# 必须整行跳过——它贯穿全宽，会把包围盒钉成 left=0 right=0。
$HEADER_Y = 149

try {
    if ($MakeSample -or $Manual) {
        $cbz = New-Sample -WithManual:$Manual
        $adb = Resolve-Adb
        & $adb push $cbz $SampleRemote
        if ($LASTEXITCODE -ne 0) { Write-Host "adb push 失败"; exit 2 }
        Write-Host "已推送样张到 $SampleRemote"
        if ($Manual) {
            Write-Host "P5 手动框步骤：打开 zz_crop → 翻到第 5 页 → 长按「裁剪与留白」"
            Write-Host "  → 手动裁剪本页 → 四边各 +5%×2 到 10%（左/上/右/下）"
            Write-Host "  → 作用域「仅本页」→ 确定 → 截屏 → -Shot 量：期望 left≈0 right≈0"
            Write-Host "  对照：裁边档位「关闭」且未应用手动框时，left≈76（或 30px 黑块）"
        } else {
            Write-Host "下一步：书库打开 zz_crop → 整页 + 裁边三档各截一张 → -Shot 量白边"
        }
        exit 0
    }

    if (-not $Shot) {
        if (-not $Capture) {
            Write-Host "用法：-MakeSample | -Manual | -Capture | -Shot <png>"
            exit 2
        }
        $adb = Resolve-Adb
        $remote = '/sdcard/Download/moyue_crop_shot.png'
        & $adb shell screencap -p $remote
        $Shot = Join-Path $outDir 'shot.png'
        & $adb pull $remote $Shot | Out-Null
        & $adb shell rm -f $remote | Out-Null
        if (-not (Test-Path $Shot)) { Write-Host "截屏失败：$Shot 不存在"; exit 2 }
    }

    Write-Host ([CropProbe]::Measure($Shot, $HEADER_Y))
    exit 0
}
catch {
    Write-Host ("crop-check 出错：" + $_.Exception.Message)
    exit 2
}

<#
.SYNOPSIS
    裁边三档真机样张：生成 zz_crop.cbz（白边 / 灰纸 / 大脏点 / 小灰尘四页），并可量截屏白边宽度。

.DESCRIPTION
    单测（PixelMathTest）只能证明算法在合成位图上正确；真机上还有
    「PageImage 裁完再缩放」「矩形对齐」「墨水屏 16 级灰把 240 纸色压成白」
    这些环节，所以需要一个几何已知的样张在屏幕上量。

    页面几何 758×780：宽度正好等于屏宽，高度小于图片区高度（758×874 =
    窗口 1024 − 顶栏 149 − 分隔线 1），所以「整页」和「适应宽度」都按
    **1:1** 显示且不分段，量到的左右白边就是页面上的像素，不掺缩放比。

    > 上下读数含 **47px 居中偏移**：874 高的图片区里 780 高的页面垂直居中
    > （dy=(874-780)/2=47），所以页面像素 = 读数 − 47。左右不受影响。

    > 2026-12 之前的样张是 758×1424：在「适应宽度」下这个比例超过一屏，
    > 找不到安全切点时整页被缩到 0.667，屏幕左右各有 (758-505)/2=126px
    > 居中留白，裁边与不裁边的 left 分别只有 165 和 126，量不出裁边效果。
    > 换成 780 高的页面后整页/适应宽度等价，白边数值可以当基线回归。

    五页设计（第 5 页需 -Manual）：

      第 1 页 白边 + 内容框
          60px 纯白边，内容框 4px 黑线从 (60,60) 到 (698,720)。
          裁边后内容框贴近图片区左右边缘 → 实测 left 58 → 9（边缘留了约
          3 个缩略图像素的余量，没裁到 0，属「宁可少裁」）。

      第 2 页 灰纸 + 浅灰线（防误裁）
          整页 luma 240 的灰纸，左侧 x=40 有一条 3px、luma 200 的竖线。
          自适应阈值 T = clamp(p90-8, 232, 250) = 232，200 < 232 算墨，
          所以任何档位都不许把这条线裁掉：left 39 → 9，且那 3px 竖线
          必须留在画面最左边（裁过头时线消失、只剩方框）。

      第 3 页 白边 + 大脏点（保守 vs 标准：**不该有差异**）
          80px 纯白边，内容框在 80..678；左白边外侧 (20,400) 有一个
          6×6 的黑点。检测跑在 360px 缩略图上，6×6 会变成 3×3 成片墨，
          8 邻域剔除**不会**删它 —— 两档都停在脏点处。这是故意的：
          成片的墨可能是内容（小图钉、标点），不能删。
          → left 78 → 74（停在 x=20 的脏点，缩略图上不算「内容列」，
          所以量到的是脏点到内容框的距离；74 是裁边后放大 1.13× 的值）。

      第 4 页 白边 + 2×2 灰尘（原设计为「标准档唯一差异页」，真机未复现）
          80px 纯白边，内容框在 80..678；左白边外侧 (20,400) 有一个
          2×2 的黑点。
          单测里的合成缩略图上它是 1px 孤立点，标准档会剔除；
          真机 360px 缩略图经双线性平滑后它连成一小片，8 邻域判定保留，
          标准档与保守档结果相同（left 均 74，right 均 6）。
          样张保留为「已知边界」基线，原因见
          docs/裁白边最大化方案-v1.md 第 10 节。

      第 5 页 手动裁剪框（-Manual 生成）
          整页 758×780，内容框故意放在整页 10% 处 (76,78)–(682,702)，框线
          画 **16px 粗**（外缘 68..690），框内 20px 处再有一条 4px 细框；
          框外 (30,400) 有一个 10×10 黑块。没生效时 left≈68（粗框外缘）。
          > 粗框是为了容 ±1% 步进误差：编辑器只有 ±1%/±5% 粗步进，10% 附近
          > ±2% 的残差若画成 4px 线会被整条裁掉，right 会跳到内框距离（≈18px），
          > 看起来像没贴边。16px 粗框在残差内仍贴边，读数才是 0。
          编辑器打开时用自动检测预填，实测 **上9 下9 左4 右9**（左被 x=30 的
          黑块挡住，检测停在块外）。操作：左 +5% 再 +1%（4→10），上/下/右
          各 +1%（9→10），作用域默认「仅本页」，确定。
          应用后 left≈0 right≈0 top≈48 bottom≈48（减 47 偏移 = 1px），且
          30px 黑块消失、内框完整。

    真机基线（758×1024 / 212PPI / Android 8.1，release 1.4.1）：

        页      关闭          保守                  标准
        P1      58/58/106/105  9/8/56/52             9/8/56/52（同保守）
        P2      39/258/167/227 9/232/136/199         9/232/136/199
        P3      78/78/126/125  74/6/87/85            74/6/87/85
        P4      78/78/126/125  74/6/87/85            74/6/87/85
        P5      68/68/118/117  手动框 10%×4 → 0/0/48/48

        读法：左/右/上/下。P3/P4 保守档的 left 74 是**裁边后放大**的值
        （裁 L≈13 / R≈75，fitWidth 放大 1.13×），不与关闭档 78 直接比；
        脏点仍在画面最左。P1/P2 保守档 left 停在 9 而非 0，是 360px 缩略图
        检测留了约 3 个缩略图像素的余量，属「宁可少裁」。

    > 换样张后旧裁边/进度会失效：packageId = sha1(路径|大小|mtime)，
    > 重新 push 的 CBZ 大小与 mtime 都变 → 新 packageId，旧书的手动框
    > 读不到（不是丢数据，是换了本书）。测手动框要 push 之后再录一次。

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
$PAGE_H = 780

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
            $g.DrawRectangle($pen, 60, 60, ($PAGE_W - 120), ($PAGE_H - 120))
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 80, 80, 60, 60)
            $font = New-Object System.Drawing.Font 'Arial', 34, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P1 white margin 60px', $font, (New-Object System.Drawing.SolidBrush $black), 90, 180)
            $pen.Dispose(); $font.Dispose()
        }
        2 {
            # luma 240 灰纸 + 3px luma 200 竖线（不得被裁）
            $paper = [System.Drawing.Color]::FromArgb(255, 240, 240, 240)
            $g.Clear($paper)
            $line = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(255, 200, 200, 200)), 3
            $g.DrawLine($line, 40, 120, 40, 660)
            $g.DrawLine($line, 40, 120, 700, 120)
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 300, 400, 200, 200)
            $font = New-Object System.Drawing.Font 'Arial', 30, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P2 grey paper 240', $font, (New-Object System.Drawing.SolidBrush $black), 120, 160)
            $line.Dispose(); $font.Dispose()
        }
        3 {
            # 80px 白边 + 内容框 + 左白边外侧 6×6 大脏点（成片墨，两档都不该删）
            $g.Clear([System.Drawing.Color]::White)
            $pen = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen, 80, 80, ($PAGE_W - 160), ($PAGE_H - 160))
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 20, 400, 6, 6)
            $font = New-Object System.Drawing.Font 'Arial', 34, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P3 blob 6x6 at x=20', $font, (New-Object System.Drawing.SolidBrush $black), 110, 180)
            $pen.Dispose(); $font.Dispose()
        }
        4 {
            # 80px 白边 + 内容框 + 左白边外侧 2×2 灰尘（缩略图上约 1px，标准档应剔除）
            $g.Clear([System.Drawing.Color]::White)
            $pen = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen, 80, 80, ($PAGE_W - 160), ($PAGE_H - 160))
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 20, 400, 2, 2)
            $font = New-Object System.Drawing.Font 'Arial', 34, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P4 dust 2x2 at x=20', $font, (New-Object System.Drawing.SolidBrush $black), 110, 180)
            $pen.Dispose(); $font.Dispose()
        }
        5 {
            # 手动裁剪框：内容框正好在整页 10% 处，编辑器 ±1% 步进落到 10% 附近
            # 应用后测 left/right 是否贴边（±2% 内框线仍留在画面里）
            $g.Clear([System.Drawing.Color]::White)
            # 框外标记：手动框生效时必须消失（没裁边时会留在 left≈30px）
            $g.FillRectangle((New-Object System.Drawing.SolidBrush $black), 30, 400, 10, 10)
            $l = [int][Math]::Round($PAGE_W * 0.1)   # 76
            $t = [int][Math]::Round($PAGE_H * 0.1)   # 78
            $r = [int][Math]::Round($PAGE_W * 0.9)   # 682
            $b = [int][Math]::Round($PAGE_H * 0.9)   # 702
            # 外框画粗（16px）：编辑器是 ±1% 粗步进，10% 附近 ±2% 的误差不应把边框裁掉，
            # 否则右边框整条消失、量到的 right 会跳到内框距离（18px），看起来像没贴边。
            $pen = New-Object System.Drawing.Pen $black, 16
            $g.DrawRectangle($pen, $l, $t, ($r - $l), ($b - $t))
            # 框内参考：一条内框，验证框内内容不被二次裁
            $pen2 = New-Object System.Drawing.Pen $black, 4
            $g.DrawRectangle($pen2, ($l + 20), ($t + 20), ($r - $l - 40), ($b - $t - 40))
            $font = New-Object System.Drawing.Font 'Arial', 34, ([System.Drawing.FontStyle]::Bold)
            $g.DrawString('P5 manual 10%', $font, (New-Object System.Drawing.SolidBrush $black), ($l + 40), ($t + 50))
            $pen.Dispose(); $pen2.Dispose(); $font.Dispose()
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
            Write-Host "  → 手动裁剪本页（编辑器预填自动检测结果，实测 上9 下9 左4 右9）"
            Write-Host "  → 左 +5% 再 +1%（4→10），上/下/右各 +1%（9→10）"
            Write-Host "  → 作用域「仅本页」→ 确定 → 截屏 → -Shot 量：期望 left≈0 right≈0"
            Write-Host "  对照：未应用手动框时 left≈68（16px 粗框外缘，框外 30px 黑块还在）"
        } else {
            Write-Host "下一步：书库打开 zz_crop → 裁边三档各截一张 → -Shot 量白边"
            Write-Host "  页面 758×780，整页 / 适应宽度都是 1:1，两个模式量出来的值一样"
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

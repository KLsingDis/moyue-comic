package com.moyue.comic

import com.moyue.comic.data.PixelMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画质数学的回归测试。
 *
 * 这三个问题（裁剪 / 颗粒感 / 糊）里有两个的根因就是整数运算：
 * 采样倍率和适配尺寸。旧实现 `sampleSize` 要求「宽高同时满足」才升倍率，
 * 竖排漫画（1200×1800 对 1024×768 的框）永远命中不了，恒返回 1 →
 * 整张解码 → Canvas 一次性大幅降采样 → 网点糊成灰。
 * 这些用例就是钉死它，防止以后有人「优化」回去。
 */
class PixelMathTest {

    // ---------------- 适配尺寸 ----------------

    @Test
    fun fitSize_keepsAspect_insideBox() {
        // 1200×1800 竖排页 → 1024×768 的框：高度是瓶颈，等比缩到 512×768
        val fit = PixelMath.fitSize(1200, 1800, 1024, 768)
        assertEquals(512, fit[0])
        assertEquals(768, fit[1])
    }

    @Test
    fun fitSize_widePage_limitedByWidth() {
        val fit = PixelMath.fitSize(2000, 1000, 1024, 768)
        assertEquals(1024, fit[0])
        assertEquals(512, fit[1])
    }

    @Test
    fun fitSize_allowsUpscaleForSmallPdfPages() {
        // PDF 里的小页要放大才看得清，不能因为 src < box 就原样返回
        val fit = PixelMath.fitSize(400, 600, 1024, 768)
        assertTrue("应该放大", fit[1] > 600)
    }

    @Test
    fun fitSize_capsUpscaleAt4x() {
        // 1GB 内存的 A7 上不能无限制放大
        val fit = PixelMath.fitSize(10, 10, 4000, 4000)
        assertTrue(fit[0] <= 40)
    }

    @Test
    fun fitSize_badArgs_returnsZeros() {
        assertEquals(0, PixelMath.fitSize(0, 100, 100, 100)[0])
        assertEquals(0, PixelMath.fitSize(100, 100, 0, 100)[1])
    }

    // ---------------- 采样倍率 ----------------

    @Test
    fun sampleSize_iPhoneSizedPage_downsamplesBy2() {
        // 这是实际漫画页最常见的尺寸。旧实现在 1024×768 框下返回 1（整张解码），
        // 新实现应该识别出「缩到 512×768，倍率 2.34 → 取 2」。
        val s = PixelMath.sampleSize(1200, 1800, 512, 768)
        assertEquals(2, s)
    }

    @Test
    fun sampleSize_neverUndersamples() {
        // 关键不变量：解码出来的图不能小于目标尺寸，否则细线就没了
        val cases = listOf(
            intArrayOf(1200, 1800, 512, 768),
            intArrayOf(2000, 3000, 512, 768),
            intArrayOf(1600, 2400, 1024, 768),
            intArrayOf(800, 1200, 512, 768)
        )
        for (c in cases) {
            val s = PixelMath.sampleSize(c[0], c[1], c[2], c[3])
            assertTrue(
                "解码后 ${c[0]}/$s x ${c[1]}/$s 不应小于 ${c[2]}x${c[3]}",
                c[0] / s >= c[2] || c[1] / s >= c[3]
            )
        }
    }

    @Test
    fun sampleSize_neverExceedsDoubleTarget() {
        // 关键不变量：解码结果最多是目标的 2 倍，否则内存不可控
        val cases = listOf(
            intArrayOf(4000, 6000, 512, 768),
            intArrayOf(3000, 4500, 512, 768),
            intArrayOf(6000, 9000, 1024, 768)
        )
        for (c in cases) {
            val s = PixelMath.sampleSize(c[0], c[1], c[2], c[3])
            val decodedW = c[0].toDouble() / s
            assertTrue(
                "解码宽 $decodedW 超过目标 ${c[2]} 的 2 倍",
                decodedW <= c[2] * 2.0 + 1.0
            )
        }
    }

    @Test
    fun sampleSize_smallSource_noDownsample() {
        assertEquals(1, PixelMath.sampleSize(400, 600, 1024, 768))
    }

    @Test
    fun sampleSize_badArgs_returnsOne() {
        assertEquals(1, PixelMath.sampleSize(0, 0, 100, 100))
        assertEquals(1, PixelMath.sampleSize(100, 100, 0, 0))
    }

    // ---------------- 白边检测 ----------------

    /** 造一张白底、中间一块黑色内容区的图 */
    private fun pageWithInk(w: Int, h: Int, inkL: Int, inkT: Int, inkR: Int, inkB: Int): IntArray {
        val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in inkT until inkB) {
            for (x in inkL until inkR) px[y * w + x] = 0xFF000000.toInt()
        }
        return px
    }

    @Test
    fun contentRect_findsInkArea() {
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 270)
        val r = PixelMath.contentRect(w, h, px, margin = 0)
        assertNotNull(r)
        assertEquals(20, r!![0])
        assertEquals(30, r[1])
        assertEquals(180, r[2])
        assertEquals(270, r[3])
    }

    @Test
    fun contentRect_marginExpandsOutward() {
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 270)
        val r = PixelMath.contentRect(w, h, px, margin = 5)!!
        assertEquals(15, r[0])
        assertEquals(25, r[1])
        assertEquals(185, r[2])
        assertEquals(275, r[3])
    }

    @Test
    fun contentRect_marginClampedToBounds() {
        // 内容贴左、贴下：margin 外扩必须被钳在图像边界内。
        // 同时它没有铺满（下部 ch < 98%），所以仍应返回一个有效框。
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 300)
        val r = PixelMath.contentRect(w, h, px, margin = 20)!!
        assertEquals("左边应收敛到 0", 0, r[0])
        assertEquals("上边外扩 20", 10, r[1])
        assertEquals("右边外扩 20", 200, r[2])
        assertEquals("下边收敛到 h", 300, r[3])
    }

    @Test
    fun contentRect_blankPage_returnsNull() {
        val px = IntArray(200 * 300) { 0xFFFFFFFF.toInt() }
        assertNull("整页纯白不该裁", PixelMath.contentRect(200, 300, px))
    }

    @Test
    fun contentRect_fullBleed_returnsNull() {
        // 铺满整页的黑：裁了没意义，不该白付一次 bitmap 拷贝
        val px = IntArray(200 * 300) { 0xFF000000.toInt() }
        assertNull(PixelMath.contentRect(200, 300, px))
    }

    @Test
    fun contentRect_tinySpeck_returnsNull() {
        // 只有一个小点：一定是误判，硬裁会把整页吃掉
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 100, 150, 105, 155)
        assertNull(PixelMath.contentRect(w, h, px))
    }

    @Test
    fun contentRect_slightlyCropped_returnsNull() {
        // 只裁掉 1%：不值得，返回 null 保住原图
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 1, 1, 199, 299)
        assertNull(PixelMath.contentRect(w, h, px, margin = 1))
    }

    @Test
    fun contentRect_badArgs_returnsNull() {
        assertNull(PixelMath.contentRect(0, 0, IntArray(0)))
        assertNull(PixelMath.contentRect(100, 100, IntArray(10)))
    }

    // ---------------- 裁边档位 ----------------

    @Test
    fun cropLevel_offNeverCrops() {
        // 关档：即使四边全是纯白也必须原样返回
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 270)
        assertNull(
            "关档不该裁",
            PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.OFF)
        )
    }

    @Test
    fun cropLevel_unknownCodeFallsBackToOff() {
        // code 会落盘：认不出的值必须回落到「关闭」，而不是某个会裁图的档位 ——
        // 认不出来就说明这份设置不可信，宁可整页完整。
        assertEquals(PixelMath.CropLevel.OFF, PixelMath.CropLevel.from("nonsense"))
        assertEquals(PixelMath.CropLevel.OFF, PixelMath.CropLevel.from(null))
        assertEquals(PixelMath.CropLevel.OFF, PixelMath.CropLevel.from(""))
        assertEquals(PixelMath.CropLevel.STANDARD, PixelMath.CropLevel.from("standard"))
        assertEquals(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.from("conservative"))
        assertEquals(PixelMath.CropLevel.OFF, PixelMath.CropLevel.from("off"))
    }

    @Test
    fun cropLevel_standardCutsMoreThanConservative() {
        // 左边 20% 是白边：保守档单边最多 10%，标准档 20% → 标准档裁得更多
        val w = 200; val h = 100
        val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 0 until h) for (x in 40 until w) px[y * w + x] = 0xFF000000.toInt()

        val cons = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.CONSERVATIVE)!!
        val std = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.STANDARD)!!
        assertEquals("保守档受 10% 单边上限约束", 20, cons[0])
        assertEquals("标准档可以裁到真正的白边", 40, std[0])
        assertTrue("标准档应裁得更多", std[0] > cons[0])
    }

    @Test
    fun cropLevel_tinyContentBox_isNotCropped() {
        // 一整页接近纯白（252，算纸白）+ 中间 6×6 的一块黑：
        // 零容忍扫描会正好停在这块小黑上，内容框只有 3%×3% —— 一定误判，整页不裁。
        val w = 200; val h = 200
        val px = IntArray(w * h) { 0xFFFCFCFC.toInt() }   // luma 252 → 算纸白
        for (y in 97 until 103) for (x in 97 until 103) px[y * w + x] = 0xFF000000.toInt()
        val r = PixelMath.contentRect(w, h, px, margin = 0)
        assertNull("内容框小于 25%，必须放弃裁剪", r)
    }

    @Test
    fun cropLevel_wideMargins_stillCropped() {
        // 四边各 10% 白边：保守档单边上限正好 10%，应当裁到内容框。
        // 1.3.4 的面积护栏（保留 ≥70%）会把这种页面整页判回去 ——
        // 10% 四边裁完只剩 64%，功能等于失效；1.3.5 改成只看内容框本身够不够大。
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 270)
        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals(listOf(20, 30, 180, 270), r.toList())
    }

    @Test
    fun contentRect_dustOnBorder_stopsBeforeDust() {
        // 零容忍判白：白边上的一个脏点也算「画过」，扫描停在脏点处。
        // 结果只是少裁一点边（安全），不会像旧的允许 1% 那样把它当白边跨过去。
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 10, 30, 190, 290)
        px[5 * w + 5] = 0xFF000000.toInt()
        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals("脏点所在行就是上边界", 5, r[1])
    }

    /**
     * 1.3.5 的真机回归：页面顶部一条 3px 宽、亮度 220 的浅灰线稿。
     *
     * 旧实现按「一行允许 1%~5% 非白像素」判白：宽 200 的行里 3 个浅灰像素
     * 落在允差内 → 整行被当成白边，扫描越过它继续往页面里走，把气泡和
     * 第一格上沿整段裁掉。零容忍判白必须在这一行停住。
     */
    @Test
    fun contentRect_faintThinLineOnTop_stopsAtLine() {
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 30, 180, 270)
        for (x in 98 until 101) px[10 * w + x] = 0xFFDCDCDC.toInt()   // luma 220

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals("浅灰细线必须留在框内", 10, r[1])
    }

    @Test
    fun contentRect_faintThinLineOnLeft_stopsAtLine() {
        // 同一条不变量换到纵向：左侧一条浅灰竖线不能被当成白边跨过
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 20, 180, 280)
        for (y in 148 until 151) px[y * w + 6] = 0xFFDCDCDC.toInt()

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals("浅灰竖线必须留在框内", 6, r[0])
    }

    @Test
    fun contentRect_greyPaper_withWhiteMargin_cropsOnlyWhitePart() {
        // 纸面本身 240（< 250）不算白：只有真正接近纯白的 20px 页眉会被裁，
        // 裁到 240 的纸面就停 —— 纸面偏灰的扫描件最多只裁掉纯白部分。
        val w = 200; val h = 300
        val px = IntArray(w * h) { 0xFFF0F0F0.toInt() }        // 纸面 240
        for (y in 0 until 20) for (x in 0 until w) px[y * w + x] = 0xFFFFFFFF.toInt()
        for (y in 120 until 280) for (x in 20 until 180) px[y * w + x] = 0xFF000000.toInt()

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals("只裁纯白的页眉", 20, r[1])
    }

    @Test
    fun contentRect_lightBorderStopsAtFirstContentRow() {
        // 真机「左下侧少一截」的回归：内容区最下面一行是浅灰网点（luma 200，不是纸白）。
        // 旧的包围盒算法把它当白边，框缩到上一行，直接把这一行裁掉；
        // 逐边扫描必须在它上面停住。
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 20, 180, 259)
        for (x in 20 until 180) px[259 * w + x] = 0xFFC8C8C8.toInt()   // 200 < 236 → 非白

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        // 下边界在 260（灰色行之后）。单边上限 10% 会把下边界放宽到 269 ——
        // 这是"最多裁 10%"的副作用（宁可少裁）。关键是灰色行 259 必须在框内。
        assertTrue("浅灰内容行必须留在框内", r[3] >= 260)
    }

    @Test
    fun contentRect_greyPaper_neverTreatedAsBlank() {
        // 整页 240 的浅灰纸面：一个像素都不算纸白 → 四边都不裁 → 返回 null。
        // 这正是「纸面偏灰的扫描件宁可留白边」的行为，也是 1.3.5 的默认方向。
        val px = IntArray(200 * 300) { 0xFFF0F0F0.toInt() }
        assertNull(PixelMath.contentRect(200, 300, px))
    }

    // ---------------- 灰度 ----------------

    @Test
    fun luma_blackAndWhite() {
        assertEquals(0, PixelMath.luma(0xFF000000.toInt()))
        assertEquals(255, PixelMath.luma(0xFFFFFFFF.toInt()))
    }

    @Test
    fun luma_pureChannels() {
        // 近似 Rec.601：G 权重最大
        assertTrue(PixelMath.luma(0xFF00FF00.toInt()) > PixelMath.luma(0xFFFF0000.toInt()))
        assertTrue(PixelMath.luma(0xFFFF0000.toInt()) > PixelMath.luma(0xFF0000FF.toInt()))
    }

    // ---------------- 对比度矩阵 ----------------

    @Test
    fun contrastMatrix_has20Values() {
        assertEquals(20, PixelMath.contrastMatrix().size)
    }

    @Test
    fun contrastMatrix_mapsWhiteToWhite() {
        // 不能把纸白压成灰：墨水屏上灰纸更显脏
        val m = PixelMath.contrastMatrix(gain = 1.18f, bias = 6f)
        val out = m[0] * 255f + m[4]
        assertTrue("纸白应 >= 250，实际 $out", out >= 250f)
    }

    @Test
    fun contrastMatrix_keepsBlackBlack() {
        // 黑不能被抬起来，否则墨色发灰
        val m = PixelMath.contrastMatrix(gain = 1.18f, bias = 6f)
        val out = m[4]
        assertTrue("黑应 <= 10，实际 $out", out <= 10f)
    }

    @Test
    fun contrastMatrix_preservesAlpha() {
        val m = PixelMath.contrastMatrix()
        // 第 4 行必须是 [0,0,0,1,0]，否则整页会变透明
        assertEquals(0f, m[15])
        assertEquals(1f, m[18])
    }

    // ---------------- 适应宽度 ----------------

    @Test
    fun fitWidth_fillsWidthAndKeepsAspect() {
        // 1200×1800 竖排页 → 1024 宽的框：宽度撑满，高度等比到 1536（超出 768）
        val fit = PixelMath.fitWidth(1200, 1800, 1024)
        assertEquals(1024, fit[0])
        assertEquals(1536, fit[1])
    }

    @Test
    fun fitWidth_isWiderThanFitSize() {
        // 这就是「适应宽度」的全部收益：同一页拿到的像素更多
        val page = PixelMath.fitSize(1200, 1800, 1024, 768)
        val wide = PixelMath.fitWidth(1200, 1800, 1024)
        assertTrue("适应宽度应更宽：${wide[0]} vs ${page[0]}", wide[0] > page[0])
    }

    @Test
    fun fitWidth_capsUpscaleAt4x() {
        // 与 fitSize 同一上限，避免 1GB 机器被小图放大打爆
        val fit = PixelMath.fitWidth(10, 10, 4000)
        assertEquals(40, fit[0])
    }

    @Test
    fun fitWidth_badArgs_returnsZeros() {
        assertEquals(0, PixelMath.fitWidth(0, 100, 100)[0])
        assertEquals(0, PixelMath.fitWidth(100, 100, 0)[1])
    }

    // ---------------- 分步减半 ----------------

    @Test
    fun halvings_halfOnceWhenClose() {
        // 1200×1800 → 512×768：减一次到 600×900 就够，再减会小于目标
        assertEquals(1, PixelMath.halvings(1200, 1800, 512, 768))
    }

    @Test
    fun halvings_zeroWhenAlreadySmall() {
        assertEquals(0, PixelMath.halvings(480, 720, 479, 718))
        assertEquals(0, PixelMath.halvings(400, 600, 512, 768))
    }

    @Test
    fun halvings_cappedAtTwo() {
        // 极端大图也不超过 2 次：再多不赚，内存峰值反而升高
        assertEquals(2, PixelMath.halvings(4000, 6000, 100, 150))
        assertEquals(2, PixelMath.halvings(8000, 12000, 1, 1))
    }

    @Test
    fun halvings_badArgs_returnsZero() {
        assertEquals(0, PixelMath.halvings(0, 100, 10, 10))
        assertEquals(0, PixelMath.halvings(100, 100, 0, 0))
    }

    // ---------------- 对比度档位 ----------------

    @Test
    fun contrastLevel_from_unknownFallsBackToLight() {
        // 升级后不该突然变灰：未知/空值都回落到默认「轻度」
        assertEquals(PixelMath.ContrastLevel.LIGHT, PixelMath.ContrastLevel.from(null))
        assertEquals(PixelMath.ContrastLevel.LIGHT, PixelMath.ContrastLevel.from(""))
        assertEquals(PixelMath.ContrastLevel.LIGHT, PixelMath.ContrastLevel.from("bogus"))
    }

    @Test
    fun contrastLevel_from_parsesStoredCodes() {
        for (lvl in PixelMath.ContrastLevel.values()) {
            assertEquals(lvl, PixelMath.ContrastLevel.from(lvl.code))
        }
    }

    @Test
    fun contrastLevel_offIsIdentityMatrix() {
        val m = PixelMath.contrastMatrix(PixelMath.ContrastLevel.OFF)
        assertEquals(1f, m[0])
        assertEquals(1f, m[6])
        assertEquals(1f, m[12])
        assertEquals(0f, m[4])
    }

    @Test
    fun contrastLevel_allLevelsKeepWhiteWhiteAndBlackBlack() {
        // 逐档守住两条：纸白不被压灰、墨色不被抬起。
        // 这是墨水屏上「干净」与「发灰」的分界线。
        for (lvl in PixelMath.ContrastLevel.values()) {
            val m = PixelMath.contrastMatrix(lvl)
            val white = (m[0] * 255f + m[4]).coerceIn(0f, 255f)
            val black = m[4].coerceIn(0f, 255f)
            assertTrue("${lvl.code} 纸白应 >= 250，实际 $white", white >= 250f)
            assertTrue("${lvl.code} 墨色应 <= 10，实际 $black", black <= 10f)
        }
    }

    @Test
    fun contrastLevel_strongerLevelsRaiseGain() {
        // 档位必须真的递增，否则设置里点哪个都一样
        val l = PixelMath.contrastMatrix(PixelMath.ContrastLevel.LIGHT)[0]
        val m = PixelMath.contrastMatrix(PixelMath.ContrastLevel.MEDIUM)[0]
        val s = PixelMath.contrastMatrix(PixelMath.ContrastLevel.STRONG)[0]
        assertTrue(l < m && m < s)
    }

    // ---------------- 锐化（1.3.6） ----------------

    @Test
    fun sharpenLevel_from_unknownFallsBackToLight() {
        // 与裁边相反：认不出来时给默认「轻」，不是「关」
        assertEquals(PixelMath.SharpenLevel.LIGHT, PixelMath.SharpenLevel.from(null))
        assertEquals(PixelMath.SharpenLevel.LIGHT, PixelMath.SharpenLevel.from("bogus"))
        for (lvl in PixelMath.SharpenLevel.values()) {
            assertEquals(lvl, PixelMath.SharpenLevel.from(lvl.code))
        }
    }

    @Test
    fun shouldSharpen_onlyWhenDownsampled() {
        // 原图比屏幕大 → 锐化；原图本来就小（或只大一点点）→ 不锐化，免得放大噪点
        assertTrue(PixelMath.shouldSharpen(1200, 640, 0.35f))
        assertTrue(!PixelMath.shouldSharpen(800, 640, 0.35f))
        assertTrue(!PixelMath.shouldSharpen(1200, 640, 0f))
        assertTrue(!PixelMath.shouldSharpen(0, 640, 0.35f))
    }

    @Test
    fun sharpen_flatAreaUnchanged() {
        // 纯色区域没有边缘，一个像素都不该动（纸白/灰底不能被锐化成沙砾）
        val px = IntArray(8 * 8) { argb(128) }
        PixelMath.sharpen(px, 8, 8, 0.7f)
        for (p in px) assertEquals(128, PixelMath.luma(p))
    }

    @Test
    fun sharpen_edgeIncreasesContrast() {
        // 左暗右亮的一条边：锐化后暗侧更暗、亮侧更亮
        val px = IntArray(8 * 8) { i -> argb(if (i % 8 < 4) 60 else 200) }
        PixelMath.sharpen(px, 8, 8, 0.35f)
        val dark = PixelMath.luma(px[3])
        val light = PixelMath.luma(px[4])
        assertTrue("暗侧应变暗，实际 $dark", dark < 60)
        assertTrue("亮侧应变亮，实际 $light", light > 200)
        assertEquals("远离边缘的像素不该动", 60, PixelMath.luma(px[0]))
    }

    @Test
    fun sharpen_amountZero_isIdentity() {
        val src = IntArray(6 * 6) { i -> argb(if (i % 6 < 3) 40 else 210) }
        val px = src.copyOf()
        PixelMath.sharpen(px, 6, 6, 0f)
        assertArrayEquals(src, px)
    }

    @Test
    fun sharpen_thresholdSkipsGrain() {
        // 幅度 2 的噪点低于阈值 6：扫描件纸面纹理不该被放大
        val src = IntArray(8 * 8) { i -> argb(200 + if (i % 2 == 0) 2 else -2) }
        val px = src.copyOf()
        PixelMath.sharpen(px, 8, 8, 0.7f)
        assertArrayEquals(src, px)
    }

    @Test
    fun sharpen_clampsAndKeepsAlpha() {
        val px = IntArray(6 * 6) { i -> argb(if (i % 6 < 3) 0 else 255, alpha = 0x80) }
        PixelMath.sharpen(px, 6, 6, 0.7f)
        for (p in px) {
            assertEquals("alpha 不能被改写", 0x80, (p ushr 24) and 0xFF)
            for (shift in intArrayOf(16, 8, 0)) {
                val c = (p shr shift) and 0xFF
                assertTrue("通道必须在 0..255，实际 $c", c in 0..255)
            }
        }
    }

    @Test
    fun sharpen_badArgs_isNoOp() {
        val px = IntArray(4) { argb(100) }
        val copy = px.copyOf()
        PixelMath.sharpen(px, 0, 0, 0.35f)
        PixelMath.sharpen(px, 10, 10, 0.35f)   // 数组比 w*h 小
        assertArrayEquals(copy, px)
    }

    /** 灰度构造一个不透明 ARGB 像素 */
    private fun argb(gray: Int, alpha: Int = 0xFF): Int =
        (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
}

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
    fun cropLevel_standardRemovesIsolatedDust_conservativeKeepsIt() {
        // 内容左侧 20% 是白边，白边正中有一颗 1px 脏点：
        //  - 保守档零容忍，停在脏点上（少裁一点，安全）；
        //  - 标准档 8 邻域剔除该点，一直裁到真正的黑色内容。
        val w = 200; val h = 100
        val px = IntArray(w * h) { argb(255) }
        for (y in 0 until h) for (x in 40 until w) px[y * w + x] = argb(0)
        px[50 * w + 10] = argb(0)

        val cons = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.CONSERVATIVE)!!
        val std = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.STANDARD)!!
        assertEquals("保守档零容忍，停在脏点列", 10, cons[0])
        assertEquals("标准档剔除孤立脏点，裁到内容", 40, std[0])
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
    fun contentRect_greyPaper_cropsToInk() {
        // 纸面本身 240（1.3.5 的固定 250 判不出来）：Crop 2.0 取环带 p90=240，
        // 阈值 T=232，纸面重新变成「白边」，一直裁到真正的黑色内容。
        // 这就是 235~248 灰纸扫描件在本轮能裁掉白边的原因。
        val w = 200; val h = 300
        val px = IntArray(w * h) { 0xFFF0F0F0.toInt() }        // 纸面 240
        for (y in 120 until 280) for (x in 20 until 180) px[y * w + x] = 0xFF000000.toInt()

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals(listOf(20, 120, 180, 280), r.toList())
    }

    @Test
    fun contentRect_greyPaperWithBrightBorder_onlyCropsTheWhiteBorder() {
        // 灰纸页外圈还有一圈纯白 JPEG 边：环带 p90 被这圈白顶到 255，
        // T=247 > 纸色 240 → 纸面本身被当成「墨」，只裁得掉那圈纯白。
        // 这是**安全**的失败方向：宁可留着灰纸边，也不会把灰纸当白边越过。
        val w = 200; val h = 300
        val px = IntArray(w * h) { 0xFFF0F0F0.toInt() }
        for (y in 0 until 20) for (x in 0 until w) px[y * w + x] = 0xFFFFFFFF.toInt()
        for (y in 120 until 280) for (x in 20 until 180) px[y * w + x] = 0xFF000000.toInt()

        assertEquals(247, PixelMath.paperThreshold(w, h, px))
        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals("只裁纯白边，灰纸与内容全保留", listOf(0, 20, 200, 300), r.toList())
    }

    @Test
    fun paperThreshold_adaptsToPaperColour() {
        fun uniform(v: Int) = IntArray(200 * 300) { argb(v) }
        assertEquals("纯白纸留 8 级余量", 247, PixelMath.paperThreshold(200, 300, uniform(255)))
        assertEquals("灰纸按实际纸色判白", 237, PixelMath.paperThreshold(200, 300, uniform(245)))
        assertEquals(
            "纸色低于 235 时自适应不可信，退回固定 250",
            250, PixelMath.paperThreshold(200, 300, uniform(230))
        )
        assertEquals(
            "全黑页也退回固定阈值",
            250, PixelMath.paperThreshold(200, 300, uniform(0))
        )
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
        // 灰色行 259 之后才是页底白边；1.3.8 取消了单边 10% 上限，
        // 下边界应正好落在 260，灰色行必须完整留在框内。
        assertTrue("浅灰内容行必须留在框内", r[3] >= 260)
    }

    @Test
    fun contentRect_greyPaper_neverTreatedAsBlank() {
        // 整页 240 的均匀浅灰纸面：一个内容像素都没有 → 整页都是白边，
        // 判不出内容框 → 返回 null（不能裁成 0×0）。
        val px = IntArray(200 * 300) { 0xFFF0F0F0.toInt() }
        assertNull(PixelMath.contentRect(200, 300, px))
    }

    // ---------------- Crop 2.0 验收（1.3.8） ----------------

    /** 四边按比例留白，内容居中的合成页 */
    private fun pageWithMargins(w: Int, h: Int, mx: Int, my: Int): IntArray {
        val px = IntArray(w * h) { argb(255) }
        for (y in my until h - my) for (x in mx until w - mx) px[y * w + x] = argb(0)
        return px
    }

    @Test
    fun contentRect_narrowMargins_areExact() {
        // 1.5% / 3% / 10% 白边：两个档位都应裁到内容缘，不许受固定比例上限影响
        val w = 200; val h = 300
        for (mx in intArrayOf(3, 6, 20)) {
            val my = (h * mx / w).coerceAtLeast(1)
            val px = pageWithMargins(w, h, mx, my)
            for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
                val r = PixelMath.contentRect(w, h, px, margin = 0, level = level)!!
                assertEquals("mx=$mx level=$level 左缘", mx, r[0])
                assertEquals("mx=$mx level=$level 上缘", my, r[1])
                assertEquals("mx=$mx level=$level 右缘", w - mx, r[2])
                assertEquals("mx=$mx level=$level 下缘", h - my, r[3])
            }
        }
    }

    @Test
    fun contentRect_thirtyPercentMargins_standardCrops_conservativeRefuses() {
        // 四边各 30%：内容只剩 40%。标准档护栏 35% 通过；保守档 50% 拒绝
        // （宁可保留白边，也不把不确定的页面裁成一小块）。
        val w = 200; val h = 300
        val px = pageWithMargins(w, h, 60, 90)
        assertNull(
            "保守档 50% 护栏应拒绝",
            PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.CONSERVATIVE)
        )
        val std = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.STANDARD)!!
        assertEquals(listOf(60, 90, 140, 210), std.toList())
    }

    @Test
    fun contentRect_asymmetricMargin_cropsOnlyWhiteSide() {
        // 只有左边 30% 是白边，其余三边内容贴边：只裁左，右/上/下不动。
        val w = 200; val h = 100
        val px = IntArray(w * h) { argb(255) }
        for (y in 0 until h) for (x in 60 until w) px[y * w + x] = argb(0)

        val r = PixelMath.contentRect(w, h, px, margin = 0)!!
        assertEquals(listOf(60, 0, 200, 100), r.toList())
    }

    @Test
    fun contentRect_thinLineNearEdge_isNeverCrossed() {
        // 白边里一条 3px 竖线（内容在 x=40）：两个档位都必须停在线上。
        // 3px 宽 → 每个像素都有相连邻居，不能被当成孤立点剔除。
        val w = 200; val h = 100
        val px = IntArray(w * h) { argb(255) }
        for (y in 0 until h) for (x in 40 until w) px[y * w + x] = argb(0)
        for (y in 0 until h) for (x in 20 until 23) px[y * w + x] = argb(60)

        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            val r = PixelMath.contentRect(w, h, px, margin = 0, level = level)!!
            assertEquals("level=$level 不能越过 3px 线", 20, r[0])
        }
    }

    @Test
    fun contentRect_twoByTwoBlob_isTreatedAsInk() {
        // 2×2 成片小墨团（扫描件上最常见的灰尘/墨渍尺度，也是缩略图抗锯齿后
        // 1px 灰尘的样子）：每个像素都有相连邻居，标准档**不能**删它。
        //
        // 真机取证（zz_crop P4，2×2 灰尘）：标准档与保守档一样停在 x=20。
        // 这是安全侧 —— 删成片小团的下一步就是删标点、删网点，宁可少裁。
        val w = 200; val h = 300
        val px = IntArray(w * h) { argb(255) }
        for (y in 30 until 270) for (x in 40 until 190) px[y * w + x] = argb(0)
        for (y in 150 until 152) for (x in 20 until 22) px[y * w + x] = argb(0)

        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            val r = PixelMath.contentRect(w, h, px, margin = 0, level = level)!!
            assertEquals("level=$level 不能越过 2×2 成片墨团", 20, r[0])
        }
    }

    @Test
    fun contentRect_diagonalOnePixelLine_isNeverCrossed() {
        // 1px 斜线：8 邻域内有对角邻居，标准档的孤立点剔除也不能删掉它。
        val w = 200; val h = 100
        val px = IntArray(w * h) { argb(255) }
        for (y in 0 until h) for (x in 40 until w) px[y * w + x] = argb(0)
        for (y in 0 until h) px[y * w + (10 + y)] = argb(60)

        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            val r = PixelMath.contentRect(w, h, px, margin = 0, level = level)!!
            assertEquals("level=$level 不能越过 1px 斜线", 10, r[0])
        }
    }

    @Test
    fun contentRect_contentOnlyThirtyPercent_bothLevelsRefuse() {
        // 内容只占 30%×30%：保守 50% 与标准 35% 都应判定为不可信。
        val w = 200; val h = 200
        val px = IntArray(w * h) { argb(255) }
        for (y in 70 until 130) for (x in 70 until 130) px[y * w + x] = argb(0)

        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            assertNull("level=$level 内容框 30% 必须整页不裁", PixelMath.contentRect(w, h, px, margin = 0, level = level))
        }
    }

    @Test
    fun contentRect_nightPage230_isNotCropped() {
        // 纸色 230 的夜景页：自适应不可信 → 固定 250，整页都是「墨」→ 不裁。
        val px = IntArray(200 * 300) { argb(230) }
        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            assertNull("level=$level 夜间页不该裁", PixelMath.contentRect(200, 300, px, level = level))
        }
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

    // ---------------- 适应宽度分页（1.3.9：安全切点 + DP） ----------------

    /** 构造一页：默认纸白，[bands] 里每项「从..到」填成指定灰度（含两端） */
    private fun pagePx(w: Int, h: Int, vararg bands: Triple<Int, Int, Int>): IntArray {
        val px = IntArray(w * h) { argb(255) }
        for ((from, to, gray) in bands) {
            for (y in from..to) for (x in 0 until w) px[y * w + x] = argb(gray)
        }
        return px
    }

    @Test
    fun pageCuts_noOverflow_singleSegment() {
        val w = 80; val h = 800
        val px = pagePx(w, h, Triple(0, h - 1, 0))
        assertArrayEquals(intArrayOf(0), PixelMath.pageCuts(w, h, px, 811, 200))
    }

    @Test
    fun pageCuts_blankPage_singleSegment() {
        val w = 80; val h = 1200
        val px = IntArray(w * h) { argb(255) }
        assertArrayEquals(intArrayOf(0), PixelMath.pageCuts(w, h, px, 600, 200))
    }

    @Test
    fun pageCuts_cutsAtFullWidthPaperGutter() {
        // 上下两格之间 20 行全宽纸白：切在带首行，两段都装得下 → 不缩放
        val w = 80; val h = 1000
        val px = pagePx(w, h, Triple(0, 399, 0), Triple(420, 999, 0))
        val cuts = PixelMath.pageCuts(w, h, px, 600, 200)
        assertArrayEquals(intArrayOf(0, 400), cuts)
        assertEquals(600, PixelMath.maxChunkHeight(cuts, h))
        assertEquals(1f, PixelMath.chunkScale(PixelMath.maxChunkHeight(cuts, h), 600))
    }

    @Test
    fun pageCuts_noGutter_noCut() {
        // 满版暗页：既没有全宽白沟，整行墨量 100% 但带厚远超 w/24 → 不是框线
        val w = 80; val h = 1000
        val px = pagePx(w, h, Triple(0, h - 1, 0))
        assertArrayEquals(intArrayOf(0), PixelMath.pageCuts(w, h, px, 600, 200))
    }

    @Test
    fun pageCuts_panelRuleIsValidCut() {
        // 面板黑框线：整行墨量 100%、厚度 3 行、上下 3 行只有零星墨 → 可切
        val w = 80; val h = 700
        val px = pagePx(w, h, Triple(0, 296, 0), Triple(300, 302, 0), Triple(306, 699, 0))
        // 框线上下各 3 行只留 5px 墨：既不是零墨行带（不能当纸白沟），也不到 60% 宽
        for (y in intArrayOf(297, 298, 299, 303, 304, 305)) {
            for (x in 0 until 5) px[y * w + x] = argb(0)
        }
        assertArrayEquals(intArrayOf(0, 300), PixelMath.pageCuts(w, h, px, 400, 200))
    }

    @Test
    fun pageCuts_singleInkPixelDisqualifiesGutter() {
        // 零容忍：所谓「白沟」的每一行都有一颗墨点 → 不是沟，也不是框线 → 不切
        val w = 80; val h = 1000
        val px = pagePx(w, h, Triple(0, 399, 0), Triple(420, 999, 0))
        for (y in 400..419) px[y * w + (y % w)] = argb(100)
        assertArrayEquals(intArrayOf(0), PixelMath.pageCuts(w, h, px, 600, 200))
    }

    @Test
    fun pageCuts_rejectsTinyChunk() {
        // 100 行处有沟，但会切出 100 行碎段（< SEG_MIN_CHUNK=120）→ 只能切在 600
        val w = 80; val h = 900
        val px = pagePx(
            w, h,
            Triple(0, 99, 0), Triple(120, 599, 0), Triple(620, 899, 0)
        )
        assertArrayEquals(intArrayOf(0, 600), PixelMath.pageCuts(w, h, px, 600, 200))
    }

    @Test
    fun pageCuts_threeRowPage_splitsAtShortOuterRows() {
        // 常见三行页：上下两行只有 254/261 行，旧下限 270 会整页缩到 0.754。
        // 254 行已是一整块面板，应允许切开并各自 1:1 显示。
        val w = 80; val h = 518
        val px = pagePx(w, h, Triple(0, 253, 0), Triple(257, 517, 0))
        val cuts = PixelMath.pageCuts(w, h, px, 400, 200)
        assertArrayEquals(intArrayOf(0, 254), cuts)
        // 切点在沟首，第二段包含 3 行白沟 + 261 行内容
        assertEquals(264, PixelMath.maxChunkHeight(cuts, h))
        assertEquals(1f, PixelMath.chunkScale(PixelMath.maxChunkHeight(cuts, h), 400), 0.001f)
    }

    @Test
    fun pageCuts_trailingWhitespace_isNotABlankChunk() {
        // 正文止于 800，页尾 200 行白边：切在 800 会得到一整屏空白 → 拒绝该切点，
        // 退回整页缩小（哪怕超视口），而不是让用户翻到一张白纸。
        val w = 80; val h = 1000
        val px = pagePx(w, h, Triple(0, 799, 0))
        val cuts = PixelMath.pageCuts(w, h, px, 600, 200)
        assertArrayEquals(intArrayOf(0), cuts)
    }

    @Test
    fun pageCuts_verticalTextColumn_isNotAGutter() {
        // 整页只有一列竖排字（免责页/后记）：字与字之间也是整行零墨，但两侧只有 5px 墨。
        // 这种「沟」不是面板间的横向沟，切下去会把一句话从中间劈开 → 一个切点都不给。
        val w = 80; val h = 1000
        val px = IntArray(w * h) { argb(255) }
        var y = 60
        while (y < 940) {
            for (r in y until y + 26) {
                for (x in 38 until 43) px[r * w + x] = argb(0)
            }
            y += 32
        }
        assertArrayEquals(intArrayOf(0), PixelMath.pageCuts(w, h, px, 600, 200))
    }

    @Test
    fun pageCuts_cutsAreOrderedAndInsidePage() {
        val w = 60; val h = 1400
        val px = pagePx(
            w, h,
            Triple(0, 399, 0), Triple(430, 799, 0), Triple(830, 1149, 0), Triple(1180, 1399, 0)
        )
        val cuts = PixelMath.pageCuts(w, h, px, 500, 200)
        assertEquals("首段恒从页顶开始", 0, cuts.first())
        for (i in 1 until cuts.size) {
            assertTrue("切点必须严格递增：${cuts.toList()}", cuts[i] > cuts[i - 1])
            assertTrue("切点必须落在页内：${cuts.toList()}", cuts[i] in 1 until h)
        }
        assertTrue("每段都不超过视口：${cuts.toList()}", PixelMath.maxChunkHeight(cuts, h) <= 500)
    }

    @Test
    fun pageCuts_doesNotCutThroughInkRow() {
        // 只有一条 3 行白沟，其余全是墨：切点必须正好落在沟首，不能落在墨行
        val w = 80; val h = 1000
        val px = pagePx(w, h, Triple(0, 499, 0), Triple(503, 999, 0))
        val cuts = PixelMath.pageCuts(w, h, px, 600, 200)
        assertEquals(500, cuts[1])
        for (c in cuts) {
            if (c == 0) continue
            var ink = 0
            for (x in 0 until w) if (PixelMath.luma(px[c * w + x]) < 200) ink++
            assertEquals("切点 $c 必须是全宽纸白行", 0, ink)
        }
    }

    @Test
    fun chunkScale_clampsLongPage() {
        assertEquals(1f, PixelMath.chunkScale(800, 811), 0.001f)
        assertEquals(811f / 1075f, PixelMath.chunkScale(1075, 811), 0.001f)
        assertEquals(PixelMath.SEG_MIN_SCALE, PixelMath.chunkScale(3000, 811), 0.001f)
    }

    @Test
    fun scaleCuts_keepsOrderAndRange() {
        val cuts = intArrayOf(0, 400, 900)
        val out = PixelMath.scaleCuts(cuts, 0.5f, 500)
        assertArrayEquals(intArrayOf(0, 200, 450), out)
        // 极端缩放：仍然严格递增且不越界
        val tiny = PixelMath.scaleCuts(cuts, 0.1f, 95)
        for (i in 1 until tiny.size) {
            assertTrue("缩放后切点必须递增：${tiny.toList()}", tiny[i] > tiny[i - 1])
            assertTrue("缩放后切点必须在页内：${tiny.toList()}", tiny[i] < 95)
        }
        // 单段原样返回
        assertArrayEquals(intArrayOf(0), PixelMath.scaleCuts(intArrayOf(0), 0.5f, 500))
    }

    // ---------------- 满 bleed 防线（1.3.8 R3） ----------------

    /**
     * 真机仿射基线（docs 第 13.2 节）钉死：**裁切框必须包含零容忍内容框**。
     * 构造「四边之一留白、其余三边满 bleed」的扫描页（与样本包第 2/3/4 页同形态）：
     * 留白侧的内容前 3px 是白纸，只散落几颗浅灰哨兵（行/列占比 <1%，模拟浅色线稿），
     * 深色内容从第 4px 开始；其余三边深色直接贴边。
     *
     * 反例验收：把判白改回「允许 1% 非白」，哨兵占比 0.8% 落在允差内，扫描会跨过
     * 3px 浅灰带停在深色内容上，留白侧的缘断言立刻红（左/上 > 内容缘，右/下 < 内容缘）。
     */
    @Test
    fun contentRect_fullBleedAnySide_cropContainsContent() {
        val w = 360; val h = 500
        val m = 30
        for (side in 0..3) {
            val px = IntArray(w * h) { argb(255) }
            val l = if (side == 0) m else 0
            val t = if (side == 1) m else 0
            val r = if (side == 2) w - m else w
            val b = if (side == 3) h - m else h
            // 深色内容：留白侧内缩 3px（给稀疏哨兵留位置），其余三边贴边
            val dl = if (side == 0) l + 3 else l
            val dt = if (side == 1) t + 3 else t
            val dr = if (side == 2) r - 3 else r
            val db = if (side == 3) b - 3 else b
            for (y in dt until db) for (x in dl until dr) px[y * w + x] = argb(40)
            // 稀疏浅灰哨兵：零容忍扫描必须停在这里
            when (side) {
                0 -> for (y in intArrayOf(0, 125, 250, 375)) px[y * w + l] = argb(210)
                1 -> for (x in intArrayOf(0, 90, 180)) px[t * w + x] = argb(210)
                2 -> for (y in intArrayOf(0, 125, 250, 375)) px[y * w + (r - 1)] = argb(210)
                3 -> for (x in intArrayOf(0, 90, 180)) px[(b - 1) * w + x] = argb(210)
            }
            for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
                val c = PixelMath.contentRect(w, h, px, level = level)
                assertNotNull("side=$side level=$level 应裁掉白边", c)
                assertTrue("裁切左缘 ${c!![0]} 不许越过深色内容左缘 $dl", c[0] <= dl)
                assertTrue("裁切上缘 ${c[1]} 不许越过深色内容上缘 $dt", c[1] <= dt)
                assertTrue("裁切右缘 ${c[2]} 不许越过深色内容右缘 $dr", c[2] >= dr)
                assertTrue("裁切下缘 ${c[3]} 不许越过深色内容下缘 $db", c[3] >= db)

                // 保守档零容忍：稀疏浅灰哨兵必须留在框内（停在哨兵外侧）。
                // 标准档剔除孤立点：应当越过哨兵、继续裁到深色内容，但不能越界。
                if (level == PixelMath.CropLevel.CONSERVATIVE) {
                    when (side) {
                        0 -> assertTrue("保守档应停在哨兵列 $l 外侧", c[0] <= l)
                        1 -> assertTrue("保守档应停在哨兵行 $t 外侧", c[1] <= t)
                        2 -> assertTrue("保守档应包含哨兵列 ${r - 1}", c[2] > r - 1)
                        3 -> assertTrue("保守档应包含哨兵行 ${b - 1}", c[3] > b - 1)
                    }
                } else {
                    when (side) {
                        0 -> assertTrue("标准档应剔除哨兵并越过 $l", c[0] > l)
                        1 -> assertTrue("标准档应剔除哨兵并越过 $t", c[1] > t)
                        2 -> assertTrue("标准档应剔除哨兵并越过 ${r - 1}", c[2] < r)
                        3 -> assertTrue("标准档应剔除哨兵并越过 ${b - 1}", c[3] < b)
                    }
                }
            }
        }
    }

    // ---------------- 裁边原因码（1.4.0 A3，只贴标签不改判据） ----------------

    @Test
    fun contentRect_reasonOff() {
        val px = pageWithMargins(200, 300, 20, 30)
        val reason = IntArray(1) { -1 }
        assertNull(PixelMath.contentRect(200, 300, px, level = PixelMath.CropLevel.OFF, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_OFF, reason[0])
        // 参数非法同样归 off
        assertNull(PixelMath.contentRect(0, 300, px, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_OFF, reason[0])
    }

    @Test
    fun contentRect_reasonGuardOnBlankPage() {
        // 整页纯白：判不出内容框 → guard
        val px = IntArray(200 * 300) { argb(255) }
        val reason = IntArray(1) { -1 }
        assertNull(PixelMath.contentRect(200, 300, px, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_GUARD, reason[0])
    }

    @Test
    fun contentRect_reasonDustStopOnIsolatedDot() {
        // 白边上一个孤立墨点：扫描停在点上，双轴占比护栏触发，
        // 停止边墨量稀疏（1 像素）→ dust-stop
        val w = 200; val h = 300
        val px = IntArray(w * h) { argb(255) }
        px[150 * w + 100] = argb(0)
        val reason = IntArray(1) { -1 }
        assertNull(PixelMath.contentRect(w, h, px, margin = 0, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_DUST, reason[0])
    }

    @Test
    fun contentRect_reasonGuardOnFormedLine() {
        // 一条贯穿整页的竖线：占比护栏同样触发，但停止列墨量成型
        // （整列都是墨）→ guard，不是 dust-stop
        val w = 200; val h = 300
        val px = IntArray(w * h) { argb(255) }
        for (y in 0 until h) px[y * w + 100] = argb(0)
        val reason = IntArray(1) { -1 }
        assertNull(PixelMath.contentRect(w, h, px, margin = 0, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_GUARD, reason[0])
    }

    @Test
    fun contentRect_reasonFullBleed() {
        // 内容铺满整页：四边都没裁掉 2% 以上 → full-bleed
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 0, 0, w, h)
        val reason = IntArray(1) { -1 }
        assertNull(PixelMath.contentRect(w, h, px, margin = 0, reasonOut = reason))
        assertEquals(PixelMath.CROP_REASON_FULL_BLEED, reason[0])
    }

    @Test
    fun contentRect_reasonCropped_andResultUnchanged() {
        // 正常裁边 → cropped；且出参不改变判定结果（与不传出参逐像素一致）
        val w = 200; val h = 300
        val px = pageWithMargins(w, h, 20, 30)
        val reason = IntArray(1) { -1 }
        val withReason = PixelMath.contentRect(w, h, px, margin = 0, reasonOut = reason)
        val without = PixelMath.contentRect(w, h, px, margin = 0)
        assertNotNull(withReason)
        assertEquals(PixelMath.CROP_REASON_CROPPED, reason[0])
        assertEquals(without!!.toList(), withReason!!.toList())
    }

    // ---------------- Crop 3.0（扫描黑边剥离 + 页码穿透） ----------------

    @Test
    fun contentRect_stripsScannerEdgeBlackLine() {
        // 扫描件外圈带 3px 黑边，内侧隔着 20px 白边才是内容框
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 25, 30, 175, 270)
        for (y in 0 until h) {
            for (x in 0..2) px[y * w + x] = argb(0)
            for (x in w - 3 until w) px[y * w + x] = argb(0)
        }
        for (y in 0..2) for (x in 0 until w) px[y * w + x] = argb(0)
        for (y in h - 3 until h) for (x in 0 until w) px[y * w + x] = argb(0)

        for (level in arrayOf(PixelMath.CropLevel.CONSERVATIVE, PixelMath.CropLevel.STANDARD)) {
            val r = PixelMath.contentRect(w, h, px, margin = 0, level = level)!!
            assertEquals("应剥离左扫描黑边并裁到内容", 25, r[0])
            assertEquals("应剥离上扫描黑边并裁到内容", 30, r[1])
            assertEquals("应剥离右扫描黑边并裁到内容", 175, r[2])
            assertEquals("应剥离下扫描黑边并裁到内容", 270, r[3])
        }
    }

    @Test
    fun contentRect_standardPenetratesIsolatedFooterPageNumber() {
        // 主版心在 y=20..240，底部 y=280..290 有一个孤立居中的小页码（宽 8px）
        val w = 200; val h = 300
        val px = pageWithInk(w, h, 20, 20, 180, 240)
        for (y in 280 until 290) {
            for (x in 96 until 104) px[y * w + x] = argb(0)
        }
        val cons = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.CONSERVATIVE)!!
        val std = PixelMath.contentRect(w, h, px, margin = 0, level = PixelMath.CropLevel.STANDARD)!!
        assertEquals("保守档应保留页码", 290, cons[3])
        assertEquals("标准档应穿透页码回到主版心底边", 240, std[3])
    }

    // ---------------- 线性光面积平均 + 色阶 LUT ----------------

    @Test
    fun downsampleAreaLinear_preservesScreentoneGrayWithoutDarkening() {
        // 50% 黑白棋盘格网点（200×200）缩小到 114×114（约 1.75× 非整数倍）：
        // 若在 sRGB 空间平均，结果接近 127（发黑糊成一团）；
        // 线性光空间面积平均应保持接近物理 50% 灰阶的 sRGB 亮度 (~186)。
        val sw = 200; val sh = 200
        val src = IntArray(sw * sh) { i ->
            val x = i % sw; val y = i / sw
            if (((x + y) and 1) == 0) argb(0) else argb(255)
        }
        val dw = 114; val dh = 114
        val dst = PixelMath.downsampleAreaLinear(src, sw, sh, dw, dh)!!
        assertEquals(dw * dh, dst.size)

        var sumLuma = 0L
        for (p in dst) sumLuma += PixelMath.luma(p)
        val avg = sumLuma.toDouble() / dst.size
        assertTrue("线性光 50% 网点均值应落在 170..205，实际 $avg", avg in 170.0..205.0)
    }

    @Test
    fun toneLut_monotonicAndPreservesEndpoints() {
        for (lvl in PixelMath.ContrastLevel.values()) {
            val lut = PixelMath.toneLut(lvl)
            assertEquals(256, lut.size)
            for (i in 1 until 256) {
                assertTrue("${lvl.code} LUT 必须单调递增", lut[i] >= lut[i - 1])
            }
            assertEquals(0, lut[0])
            assertEquals(255, lut[255])
            if (lvl != PixelMath.ContrastLevel.OFF) {
                assertEquals("浅灰纸底应推纯白", 255, lut[250])
            }
        }
    }

    // ---------------- 双页跨页识别与拆页 ----------------

    @Test
    fun doubleSpread_detectsWideAndSplitsByDirection() {
        assertTrue(PixelMath.isDoubleSpread(2400, 1700))
        assertTrue(!PixelMath.isDoubleSpread(1200, 1800))

        // 右开日漫：第一半取右半，第二半取左半（均带 2% 中缝重叠）
        val rFirst = PixelMath.spreadHalfRect(1000, 700, secondHalf = false, rtl = true)
        val rSecond = PixelMath.spreadHalfRect(1000, 700, secondHalf = true, rtl = true)
        assertEquals(listOf(480, 0, 1000, 700), rFirst.toList())
        assertEquals(listOf(0, 0, 520, 700), rSecond.toList())

        // 左开：第一半取左半，第二半取右半
        val lFirst = PixelMath.spreadHalfRect(1000, 700, secondHalf = false, rtl = false)
        val lSecond = PixelMath.spreadHalfRect(1000, 700, secondHalf = true, rtl = false)
        assertEquals(lSecond.toList(), rFirst.toList())
        assertEquals(lFirst.toList(), rSecond.toList())

        // 边界小图不崩且坐标有序
        val tiny = PixelMath.spreadHalfRect(1, 1, secondHalf = true, rtl = true)
        assertTrue(tiny[0] < tiny[2] && tiny[1] < tiny[3])
    }

    @Test
    fun downsampleAreaLinear_ringCachePreservesToneAcrossOddRatios() {
        val sw = 37
        val sh = 53
        val solid = IntArray(sw * sh) { argb(180) }
        val d1 = PixelMath.downsampleAreaLinear(solid, sw, sh, 19, 27)!!
        assertEquals(19 * 27, d1.size)
        // 纯色区域缩小后灰阶应严格一致（允许 sRGB/linear 往返 ±1）
        for (px in d1) {
            val g = px and 0xFF
            assertTrue("unexpected gray=$g", g in 179..181)
        }
        // 连续不同尺寸调用验证环缓冲复用无串扰
        val black = IntArray(40 * 40) { argb(0) }
        val d2 = PixelMath.downsampleAreaLinear(black, 40, 40, 13, 13)!!
        for (px in d2) {
            assertEquals(0, px and 0xFF)
        }
    }

    /** 灰度构造一个不透明 ARGB 像素 */
    private fun argb(gray: Int, alpha: Int = 0xFF): Int =
        (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
}

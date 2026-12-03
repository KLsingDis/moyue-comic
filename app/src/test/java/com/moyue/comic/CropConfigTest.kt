package com.moyue.comic

import com.moyue.comic.data.CropConfig
import com.moyue.comic.data.PixelMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 裁边配置解析与留白数学（1.4.0 M1，方案 §8.1）。
 *
 * 钉死三件事：
 *  1. 手动框比例模型稳定（舍入 ≤1px、优先链、防退化护栏）；
 *  2. 留白**单调安全**：任何百分比都不可能比 p=0 多吃内容；
 *  3. 认不出的配置回退全局（不是 OFF），签名随任何一项变化（预取失效）。
 *
 * 反例验收（方案 §8.1）：把留白外扩改成内扩、把优先级颠倒、把 minContent
 * 护栏改 0，对应用例必须红。
 */
class CropConfigTest {

    // ---------------- 比例 ↔ 像素 ----------------

    @Test
    fun manualRect_fractionsRoundTripWithinOnePixel() {
        val sizes = arrayOf(
            intArrayOf(758, 1424),   // 真机解码位图量级
            intArrayOf(1024, 768),
            intArrayOf(360, 541),    // 检测缩略图量级（奇数高）
            intArrayOf(200, 300)
        )
        val fracs = arrayOf(
            floatArrayOf(0f, 0f, 1f, 1f),
            floatArrayOf(0.0765f, 0.0281f, 0.9235f, 0.9719f),
            floatArrayOf(0.1f, 0.2f, 0.9f, 0.8f),
            floatArrayOf(0.3333f, 0.6667f, 0.6667f, 0.9999f)
        )
        for (size in sizes) {
            val w = size[0]; val h = size[1]
            for (f in fracs) {
                val px = CropConfig.fractionToPx(f, w, h)!!
                val exact = floatArrayOf(f[0] * w, f[1] * h, f[2] * w, f[3] * h)
                for (i in 0 until 4) {
                    assertTrue(
                        "w=$w h=$h f=${f.toList()} 第 $i 边像素 ${px[i]} 偏离精确值 ${exact[i]} 超过 1px",
                        Math.abs(px[i] - exact[i]) <= 1f
                    )
                }
                assertTrue(px[0] >= 0 && px[1] >= 0 && px[2] <= w && px[3] <= h)
            }
        }
        // 整页比例 → 整页像素（右/下开区间）
        assertArrayEquals(
            intArrayOf(0, 0, 758, 1424),
            CropConfig.fractionToPx(floatArrayOf(0f, 0f, 1f, 1f), 758, 1424)
        )
    }

    // ---------------- 优先链 ----------------

    @Test
    fun manualRect_priorityPageOverOddEvenOverAll() {
        val page = floatArrayOf(0.1f, 0.1f, 0.9f, 0.9f)
        val odd = floatArrayOf(0.2f, 0.2f, 0.8f, 0.8f)
        val even = floatArrayOf(0.3f, 0.3f, 0.7f, 0.7f)
        val all = floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f)
        fun resolve(p: Int, pr: FloatArray?, o: FloatArray?, e: FloatArray?, a: FloatArray?) =
            CropConfig.resolve(p, PixelMath.CropLevel.OFF, null, 0, pr, o, e, a)

        // 单页 > 奇偶 > 全书
        assertEquals(page.toList(), resolve(3, page, odd, even, all).manual!!.toList())
        assertEquals(odd.toList(), resolve(3, null, odd, even, all).manual!!.toList())
        assertEquals(even.toList(), resolve(4, null, odd, even, all).manual!!.toList())
        assertEquals(all.toList(), resolve(5, null, null, null, all).manual!!.toList())
        assertNull(resolve(5, null, null, null, null).manual)
        // 第 1 页是奇数页
        assertEquals(odd.toList(), resolve(1, null, odd, even, null).manual!!.toList())
        // 命中的作用域要报回去：编辑器重开时据此预选 chips，不能一律回「仅本页」
        assertEquals(CropConfig.SCOPE_PAGE, resolve(3, page, odd, even, all).manualScope)
        assertEquals(CropConfig.SCOPE_ODD, resolve(3, null, odd, even, all).manualScope)
        assertEquals(CropConfig.SCOPE_EVEN, resolve(4, null, odd, even, all).manualScope)
        assertEquals(CropConfig.SCOPE_ALL, resolve(5, null, null, null, all).manualScope)
        assertNull(resolve(5, null, null, null, null).manualScope)
        // 单页框非法（NaN）穿透到奇偶，不能把后面的作用域一起吞掉
        val bad = floatArrayOf(Float.NaN, 0f, 1f, 1f)
        assertEquals(odd.toList(), resolve(3, bad, odd, even, all).manual!!.toList())
        assertEquals(CropConfig.SCOPE_ODD, resolve(3, bad, odd, even, all).manualScope)
        // 手动命中不改档位与留白字段（跳过检测是 PageImage 的事）
        val r = resolve(3, page, odd, even, all)
        assertEquals(PixelMath.CropLevel.OFF, r.level)
    }

    // ---------------- 防退化护栏 ----------------

    @Test
    fun manualRect_minAxisSizeGuard() {
        // 同轴内缩和 ≤98%：超出按比例缩回（框中心不动）
        val c = CropConfig.clampFractions(floatArrayOf(0.99f, 0.99f, 1f, 1f))!!
        assertEquals(0.98f, c[0], 1e-4f)
        assertEquals(0.98f, c[1], 1e-4f)
        assertEquals(1f, c[2], 1e-4f)
        assertEquals(1f, c[3], 1e-4f)

        // 每轴 ≥ max(8px, 2%)：零面积框围绕中心外扩，不产出退化位图
        val px = CropConfig.fractionToPx(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), 758, 1424)!!
        assertTrue("宽轴 ${px[2] - px[0]} 应 ≥16", px[2] - px[0] >= 16)
        assertTrue("高轴 ${px[3] - px[1]} 应 ≥29", px[3] - px[1] >= 29)
        assertTrue(px[0] >= 0 && px[2] <= 758 && px[1] >= 0 && px[3] <= 1424)

        // 极小页：最小轴长不超过页面本身
        val tiny = CropConfig.fractionToPx(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), 5, 6)!!
        assertEquals(5, tiny[2] - tiny[0])
        assertEquals(6, tiny[3] - tiny[1])

        // 非法入参返回 null（调用方回退自动 / 整页）
        assertNull(CropConfig.clampFractions(null))
        assertNull(CropConfig.clampFractions(floatArrayOf(0f, 0f, 1f)))
        assertNull(CropConfig.clampFractions(floatArrayOf(0f, Float.NaN, 1f, 1f)))
        assertNull(CropConfig.fractionToPx(floatArrayOf(0f, 0f, 1f, 1f), 0, 100))

        // 越界 clamp + 颠倒对排序
        val s = CropConfig.clampFractions(floatArrayOf(1.2f, -0.3f, 0.8f, 0.9f))!!
        assertEquals(listOf(0.8f, 0f, 1f, 0.9f), s.toList())
    }

    // ---------------- 留白单调安全 ----------------

    @Test
    fun marginPreserve_onlyExpandsNeverShrinks() {
        val w = 758; val h = 1424
        val rect0 = intArrayOf(58, 40, 700, 1380)
        val bands = CropConfig.marginBands(rect0, w, h)
        assertArrayEquals(intArrayOf(58, 40, 58, 44), bands)

        var prev = rect0
        for (p in 0..100 step 5) {
            val r = CropConfig.applyMargin(rect0, bands, p, w, h)
            // rect(p) ⊇ rect(0)：只外扩不内缩，任何 p 都不比 p=0 多吃内容
            assertTrue("p=$p 左边 ${r[0]} 越过 ${rect0[0]}", r[0] <= rect0[0])
            assertTrue("p=$p 上边 ${r[1]} 越过 ${rect0[1]}", r[1] <= rect0[1])
            assertTrue("p=$p 右边 ${r[2]} 越过 ${rect0[2]}", r[2] >= rect0[2])
            assertTrue("p=$p 下边 ${r[3]} 越过 ${rect0[3]}", r[3] >= rect0[3])
            // 随 p 单调外扩
            assertTrue(r[0] <= prev[0] && r[1] <= prev[1])
            assertTrue(r[2] >= prev[2] && r[3] >= prev[3])
            // 永不越页边界
            assertTrue(r[0] >= 0 && r[1] >= 0 && r[2] <= w && r[3] <= h)
            prev = r
        }
        // p=100：每边白边全保留 → 整页
        assertArrayEquals(intArrayOf(0, 0, w, h), CropConfig.applyMargin(rect0, bands, 100, w, h))
    }

    @Test
    fun marginPreserve_zeroEqualsAutoRect() {
        val rect = intArrayOf(58, 40, 700, 1380)
        val bands = CropConfig.marginBands(rect, 758, 1424)
        // p=0 与现状逐像素一致（回归）；负值按 0 处理
        assertArrayEquals(rect, CropConfig.applyMargin(rect, bands, 0, 758, 1424))
        assertArrayEquals(rect, CropConfig.applyMargin(rect, bands, -3, 758, 1424))
    }

    // ---------------- 回退与签名 ----------------

    @Test
    fun cropConfig_unknownLevelFallsBackGlobal() {
        val g = PixelMath.CropLevel.CONSERVATIVE
        // 认不出的 code 回退全局，不能走 CropLevel.from 落到 OFF
        assertEquals(g, CropConfig.resolve(1, g, "bogus", 0, null, null, null, null).level)
        // null = 跟随全局
        assertEquals(g, CropConfig.resolve(1, g, null, 0, null, null, null, null).level)
        // 认得出的 code 覆盖全局
        assertEquals(
            PixelMath.CropLevel.STANDARD,
            CropConfig.resolve(1, g, "standard", 0, null, null, null, null).level
        )
        assertEquals(
            PixelMath.CropLevel.OFF,
            CropConfig.resolve(1, g, "off", 0, null, null, null, null).level
        )
        // 留白越界 clamp 到 [0,100]
        assertEquals(0, CropConfig.resolve(1, g, null, -5, null, null, null, null).marginPct)
        assertEquals(100, CropConfig.resolve(1, g, null, 150, null, null, null, null).marginPct)
    }

    @Test
    fun cropConfig_signatureChangesWithRect() {
        val base = CropConfig.Resolved(PixelMath.CropLevel.CONSERVATIVE, 0, null)
        val withRect = CropConfig.Resolved(
            PixelMath.CropLevel.CONSERVATIVE, 0, floatArrayOf(0.1f, 0.1f, 0.9f, 0.9f)
        )
        val otherRect = CropConfig.Resolved(
            PixelMath.CropLevel.CONSERVATIVE, 0, floatArrayOf(0.1f, 0.1f, 0.9f, 0.85f)
        )
        val withMargin = CropConfig.Resolved(PixelMath.CropLevel.CONSERVATIVE, 10, null)
        val otherLevel = CropConfig.Resolved(PixelMath.CropLevel.STANDARD, 0, null)

        // 改框 / 改留白 / 改档位任何一项都必须换签名（预取失效）
        assertNotEquals(base.sig(), withRect.sig())
        assertNotEquals(withRect.sig(), otherRect.sig())
        assertNotEquals(base.sig(), withMargin.sig())
        assertNotEquals(base.sig(), otherLevel.sig())
        // 同配置同签名（预取命中）
        assertEquals(base.sig(), CropConfig.Resolved(PixelMath.CropLevel.CONSERVATIVE, 0, null).sig())
        assertEquals(
            withRect.sig(),
            CropConfig.Resolved(
                PixelMath.CropLevel.CONSERVATIVE, 0, floatArrayOf(0.1f, 0.1f, 0.9f, 0.9f)
            ).sig()
        )
    }
}
package com.moyue.comic.data

/**
 * 裁边配置的分辨率与留白数学（1.4.0，纯 JVM）。
 *
 * 与 [PixelMath] 同纪律：不碰任何 Android 类型，全部可单测。
 * JSON 解析 / 落盘在 [CropStore]（Android 薄壳，与 BookmarkStore 同例不写单测），
 * 这里只收基本类型。
 *
 * 坐标模型（方案 §6.5 硬约束）：手动框存**整页比例** `[l, t, r, b] ∈ [0,1]`，
 * 右/下为开区间。不存像素 —— PageSource.decode 不暴露统一的原图尺寸
 * （ZIP/RAR 采样解码、PDF 矢量渲染），但解码位图恒保持整页宽高比，
 * 比例坐标在切换适配方式 / 换设备 / 换采样倍率下都稳定。
 */
object CropConfig {

    /** 手动框作用域（[CropStore] 落盘 key 同值）：仅本页 / 全书 / 奇数页 / 偶数页 */
    const val SCOPE_PAGE = "p"
    const val SCOPE_ALL = "all"
    const val SCOPE_ODD = "odd"
    const val SCOPE_EVEN = "even"

    /** 同轴两边内缩之和的上限：保留 ≥2% 内容轴，防退化位图（与自动护栏同族） */
    private const val MAX_INSET_SUM = 0.98f

    /**
     * 按页解析后的生效配置。
     *
     * [manual] 非空 = 命中手动框：跳过自动检测与留白（用户明确意志优先）。
     * [marginPct] 只作用于自动档，语义见 [applyMargin]。
     * [manualScope] 该框来自哪个作用域；编辑器据此预选 chips，避免「改一下奇数页
     * 结果只写本页」。
     */
    data class Resolved(
        val level: PixelMath.CropLevel,
        val marginPct: Int,
        val manual: FloatArray?,
        val manualScope: String? = null
    ) {
        /** 渲染签名用的配置串：改档位 / 留白 / 框任何一项都必须换签名（预取失效） */
        fun sig(): String = sig(level, marginPct, manual)
    }

    /**
     * 优先链（方案 §4 / §6.4）：
     * `p[page] > odd/even > all > 本书 lvl/mar > 全局`。
     *
     * @param page 1-based 页码（奇数页 = 第 1、3、5… 页）
     * @param global 全局档位（Prefs，默认 off）
     * @param lvlCode 本书档位 code；null = 跟随全局；**认不出的值也回退全局**，
     *   不能走 [PixelMath.CropLevel.from]（那会落到 OFF，把用户开的保守档吞掉）
     * @param marginPct 本书留白百分比；越界 clamp 到 [0,100]
     * @param pageRect / oddRect / evenRect / allRect 各作用域手动框（比例），null = 无
     */
    fun resolve(
        page: Int,
        global: PixelMath.CropLevel,
        lvlCode: String?,
        marginPct: Int,
        pageRect: FloatArray?,
        oddRect: FloatArray?,
        evenRect: FloatArray?,
        allRect: FloatArray?
    ): Resolved {
        val level = if (lvlCode == null) global
        else PixelMath.CropLevel.values().firstOrNull { it.code == lvlCode } ?: global
        val mar = marginPct.coerceIn(0, 100)

        val oddFirst = page % 2 == 1
        val pageClean = clampFractions(pageRect)
        val sideClean = clampFractions(if (oddFirst) oddRect else evenRect)
        val allClean = clampFractions(allRect)
        val manual: FloatArray?
        val scope: String?
        when {
            pageClean != null -> { manual = pageClean; scope = SCOPE_PAGE }
            sideClean != null -> {
                manual = sideClean
                scope = if (oddFirst) SCOPE_ODD else SCOPE_EVEN
            }
            allClean != null -> { manual = allClean; scope = SCOPE_ALL }
            else -> { manual = null; scope = null }
        }
        return Resolved(level, mar, manual, scope)
    }

    /**
     * 比例框清洗：非法（null / 长度不足 / NaN）返回 null；
     * 每值 clamp 到 [0,1]、保证 l≤r / t≤b、同轴内缩和 ≤98%（超出按比例缩回）。
     * 返回新数组，不改入参。
     */
    fun clampFractions(f: FloatArray?): FloatArray? {
        if (f == null || f.size < 4) return null
        for (i in 0 until 4) if (f[i].isNaN()) return null
        val out = FloatArray(4) { f[it].coerceIn(0f, 1f) }
        if (out[0] > out[2]) { val t = out[0]; out[0] = out[2]; out[2] = t }
        if (out[1] > out[3]) { val t = out[1]; out[1] = out[3]; out[3] = t }
        shrinkInsets(out, 0, 2)
        shrinkInsets(out, 1, 3)
        return out
    }

    /** 同轴内缩和超过上限时，两边按比例缩回（保持框中心不动） */
    private fun shrinkInsets(f: FloatArray, lo: Int, hi: Int) {
        val a = f[lo]
        val b = 1f - f[hi]
        val sum = a + b
        if (sum > MAX_INSET_SUM && sum > 0f) {
            val k = MAX_INSET_SUM / sum
            f[lo] = a * k
            f[hi] = 1f - b * k
        }
    }

    /**
     * 比例框 → 解码位图像素框 `[l, t, r, b]`（右/下开区间）。
     *
     * `round(f × 边长)` 后 clamp 到页边界，并保证每轴 ≥ max(8px, 2%)：
     * 围绕框中心外扩到最小轴长，再 clamp 回页内。舍入误差 ≤1 解码像素。
     * 非法入参返回 null（调用方回退自动 / 整页）。
     */
    fun fractionToPx(f: FloatArray?, w: Int, h: Int): IntArray? {
        val c = clampFractions(f) ?: return null
        if (w <= 0 || h <= 0) return null
        var l = Math.round(c[0] * w).coerceIn(0, w)
        var t = Math.round(c[1] * h).coerceIn(0, h)
        var r = Math.round(c[2] * w).coerceIn(0, w)
        var b = Math.round(c[3] * h).coerceIn(0, h)

        val minW = minOf(w, maxOf(8, (w + 49) / 50))
        val minH = minOf(h, maxOf(8, (h + 49) / 50))
        if (r - l < minW) {
            l = ((l + r) / 2 - minW / 2).coerceIn(0, w - minW)
            r = l + minW
        }
        if (b - t < minH) {
            t = ((t + b) / 2 - minH / 2).coerceIn(0, h - minH)
            b = t + minH
        }
        return intArrayOf(l, t, r, b)
    }

    /**
     * 检测白边宽度（保护边叠加后的 rect 到页边界的距离）：
     * `[l, t, r, b]`，供 [applyMargin] 计算每边保留量。
     */
    fun marginBands(rect: IntArray, w: Int, h: Int): IntArray =
        intArrayOf(rect[0], rect[1], w - rect[2], h - rect[3])

    /**
     * 留白（方案 A2，借 KCC preservemargin / BOOX 留白）：
     * 每边保留「该边检测出的白边宽度」的 p%，即向外扩 `round(band × p / 100)`，
     * clamp 到页边界。
     *
     * **单调安全**：只外扩不内缩，任何 p 都不可能比 p=0 多吃内容
     * （单测钉死 rect(p) ⊇ rect(0)）；p=0 逐像素等于现状。
     * 只作用于自动档 —— 手动框是用户明确意志，不再叠留白。
     */
    fun applyMargin(rect: IntArray, bands: IntArray, pct: Int, w: Int, h: Int): IntArray {
        if (pct <= 0) return rect.copyOf()
        val p = pct.coerceAtMost(100)
        fun keep(band: Int): Int = Math.round(band * p / 100f)
        return intArrayOf(
            (rect[0] - keep(bands[0])).coerceAtLeast(0),
            (rect[1] - keep(bands[1])).coerceAtLeast(0),
            (rect[2] + keep(bands[2])).coerceAtMost(w),
            (rect[3] + keep(bands[3])).coerceAtMost(h)
        )
    }

    /** 配置签名：`档位code|留白|框四元组`（无框为 `-`）。任何一项变了签名必变 */
    fun sig(level: PixelMath.CropLevel, marginPct: Int, manual: FloatArray?): String {
        val m = manual?.joinToString(",") ?: "-"
        return "${level.code}|$marginPct|$m"
    }
}

package com.moyue.comic.data

/**
 * 纯 JVM 的画质数学：适配尺寸、采样倍率、白边检测、对比度矩阵。
 *
 * 这里**不碰任何 Android 类型**，原因有二：
 *  1. 可以写普通 JUnit 单测（本项目 33 个单测都跑在 JVM 上）；
 *  2. 画质问题的根因几乎全在这几个整数运算里，必须能被钉死。
 *
 * 位图操作（decode / crop / scale）在 [ImagePipeline]。
 */
object PixelMath {

    /** 白边判定：亮度 >= 这个值当纸白 */
    const val PAPER_LUMA = 236

    /**
     * 等比缩放进 box，返回 [w, h]。
     *
     * 放大允许（PDF 里的小页需要），但最多 4 倍，避免 1GB 内存机器直接被一张
     * 放大位图打爆。
     */
    fun fitSize(srcW: Int, srcH: Int, boxW: Int, boxH: Int): IntArray {
        if (srcW <= 0 || srcH <= 0 || boxW <= 0 || boxH <= 0) return intArrayOf(0, 0)
        val s = minOf(boxW.toDouble() / srcW, boxH.toDouble() / srcH).coerceAtMost(4.0)
        val w = (srcW * s).toInt()
        val h = (srcH * s).toInt()
        return intArrayOf(w.coerceAtLeast(1), h.coerceAtLeast(1))
    }

    /**
     * 「适应宽度」：把页宽撑满 boxW，高度按原比例算，允许超出 boxH（上下可拖动）。
     *
     * 与 [fitSize] 的差别只在**高度不参与约束**。竖排漫画按整页适应时，
     * 一页只用到屏幕高度的 ~70%，宽度更是只剩 60% 出头；放宽高度后宽度能多赚
     * 15%~25%，笔画和小字对应的物理像素直接变多。
     */
    fun fitWidth(srcW: Int, srcH: Int, boxW: Int): IntArray {
        if (srcW <= 0 || srcH <= 0 || boxW <= 0) return intArrayOf(0, 0)
        val w = boxW.coerceAtMost((srcW * 4.0).toInt())
        val h = (w.toDouble() * srcH / srcW).toInt().coerceAtLeast(1)
        return intArrayOf(w.coerceAtLeast(1), h)
    }

    /**
     * 分步减半的重采样。
     *
     * 一次 4 倍的双线性降采样会让网点（screentone）拍频、糊成一片灰；
     * 先连续减半（每次只缩 2 倍，采到全部像素）再收尾，网点能保住纹理。
     * 返回建议的减半次数，最多 [MAX_HALVINGS] 次 —— A7 上多一次拷贝约 2~4ms，
     * 超过两次就不再赚，收益趋平而内存峰值上升。
     */
    fun halvings(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Int {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return 0
        var n = 0
        var w = srcW
        var h = srcH
        while (n < MAX_HALVINGS && w / 2 >= dstW && h / 2 >= dstH) {
            w /= 2
            h /= 2
            n++
        }
        return n
    }

    private const val MAX_HALVINGS = 2

    /**
     * BitmapFactory.inSampleSize：取**不超过理想倍率**的最大 2 的幂。
     *
     * 保证两件事：
     *  - 解码出来的图 **不小于** 目标尺寸（不欠采样，细线/网点还在）；
     *  - 最多是目标的 2 倍（内存可控，第二次缩放是 ≤2 倍的小幅缩放，不会糊）。
     *
     * 旧实现是 `w/(s*2) >= reqW && h/(s*2) >= reqH`，reqW/reqH 传的是**整屏**
     * 1024×768；竖排漫画常见的 1200×1800 页面对 1024 宽永远命中不了，
     * 于是 `inSampleSize` 恒为 1 → 整张解码 → 再交给 Canvas 一次性缩到 479×718。
     * 一次 2.5 倍的降采样正是「网点糊成灰」的来源。
     */
    fun sampleSize(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Int {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return 1
        val scale = minOf(dstW.toDouble() / srcW, dstH.toDouble() / srcH)
        if (scale >= 1.0) return 1
        val ideal = 1.0 / scale
        var s = 1
        while (s * 2 <= ideal) s *= 2
        return s
    }

    /** ARGB → 0..255 灰度（整数近似，够判白边） */
    fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 151 + b * 28) shr 8
    }

    /**
     * 裁边档位。
     *
     * 1.3.4 之前只有「开/关」一个布尔：判定方式是**整页扫描的包围盒** —— 只要某个
     * 角落有一个非白像素，包围盒就往外扩，反之只要一页的边缘是浅色（灰底网点、
     * 浅色对白、浅灰出血格），整条边就被当成白边吃掉。真机反馈「左下侧没了一小截」
     * 就是浅色内容被当成白边。
     *
     * 现在改成**逐边独立、逐行判定**：某一行/列有 ≥[blankRatio] 的像素是纸白才算白边，
     * 碰到第一条非白行/列立刻停；且每条边最多裁掉该轴的 [maxEdge]，四边裁完必须
     * 还剩 [minArea] 的面积，否则一律不裁。宁可少裁，也不能吃内容。
     *
     * [code] 会落盘到 Prefs，**改名等于重置用户设置**，不要随手改。
     */
    enum class CropLevel(
        val code: String,
        /** 一行/列里纸白像素占比达到这个值才算白边（0.99 = 允许 1% 杂点） */
        val blankRatio: Float,
        /** 单边最多裁掉该轴的比例 */
        val maxEdge: Float,
        /** 裁完必须保留的最小面积比例 */
        val minArea: Float
    ) {
        OFF("off", 0f, 0f, 0f),
        CONSERVATIVE("conservative", 0.99f, 0.15f, 0.60f),
        STANDARD("standard", 0.95f, 0.25f, 0.45f);

        companion object {
            /** 未知值回落到 [CONSERVATIVE]（默认档），不返回 OFF —— 升级后不该突然多出白边 */
            fun from(code: String?): CropLevel =
                values().firstOrNull { it.code == code } ?: CONSERVATIVE
        }
    }

    /**
     * 在 w×h 的 ARGB 像素里找可以裁掉的白边，返回 [left, top, right, bottom]（右/下为开区间）。
     *
     * 返回 null 的情况（都不该裁）：
     *  1. 档位是 [CropLevel.OFF]；
     *  2. 整页纯白（判不出来）；
     *  3. 四边都没裁掉 2% 以上（裁了没意义，还多一次拷贝）；
     *  4. 裁完剩下的面积小于 `minArea`（多半是整页浅灰，硬裁会把画面吃掉）；
     *  5. 参数非法。
     *
     * @param margin 判定后向外扩的像素，避免把贴边的描边切掉
     */
    fun contentRect(
        w: Int,
        h: Int,
        argb: IntArray,
        threshold: Int = PAPER_LUMA,
        margin: Int = 1,
        level: CropLevel = CropLevel.CONSERVATIVE
    ): IntArray? {
        if (level == CropLevel.OFF) return null
        if (w <= 0 || h <= 0 || argb.size < w * h) return null

        // 一行/列允许的非白像素个数：CONSERVATIVE 是 1%，STANDARD 是 5%
        val allowRow = ((1f - level.blankRatio) * w).toInt()
        val allowCol = ((1f - level.blankRatio) * h).toInt()

        // 逐边向内扫描：白边行/列直接跳过，碰到第一条「不够白」的行/列就停，
        // 绝不越过它继续找内容（这正是旧包围盒算法吃掉浅色内容的根因）
        var top = 0
        while (top < h && rowBlank(argb, top * w, w, threshold, allowRow)) top++
        if (top >= h) return null          // 整页都是白边

        var bottom = h - 1
        while (bottom > top && rowBlank(argb, bottom * w, w, threshold, allowRow)) bottom--

        var left = 0
        while (left < w && colBlank(argb, left, w, h, threshold, allowCol)) left++
        if (left >= w) return null

        var right = w - 1
        while (right > left && colBlank(argb, right, w, h, threshold, allowCol)) right--

        // 单边上限：任何一边都不许裁掉超过该轴 maxEdge，防止把浅色出血页裁成一张窄条
        val maxCutX = (w * level.maxEdge).toInt()
        val maxCutY = (h * level.maxEdge).toInt()
        left = left.coerceAtMost(maxCutX)
        top = top.coerceAtMost(maxCutY)
        right = right.coerceAtLeast(w - 1 - maxCutX)
        bottom = bottom.coerceAtLeast(h - 1 - maxCutY)

        val l = (left - margin).coerceAtLeast(0)
        val t = (top - margin).coerceAtLeast(0)
        val r = (right + 1 + margin).coerceAtMost(w)
        val b = (bottom + 1 + margin).coerceAtMost(h)
        val cw = r - l
        val ch = b - t
        if (cw <= 0 || ch <= 0) return null

        // 没裁掉多少：不值得付出一次 bitmap 拷贝
        if (cw >= w * 0.98 && ch >= h * 0.98) return null
        // 裁得太多：一定是判错了（比如整页是一片浅灰），保住原图
        if (cw * ch < (w.toLong() * h * level.minArea).toLong()) return null
        return intArrayOf(l, t, r, b)
    }

    /** 从 offset 开始的 len 个像素里，非纸白像素不超过 allow 个就算白边 */
    private fun rowBlank(px: IntArray, offset: Int, len: Int, threshold: Int, allow: Int): Boolean {
        var nonWhite = 0
        for (i in 0 until len) {
            if (luma(px[offset + i]) < threshold) {
                nonWhite++
                if (nonWhite > allow) return false
            }
        }
        return true
    }

    /** 第 x 列（w 个像素一行的跨度）里，非纸白像素不超过 allow 个就算白边 */
    private fun colBlank(
        px: IntArray, x: Int, w: Int, h: Int, threshold: Int, allow: Int
    ): Boolean {
        var nonWhite = 0
        var i = x
        var y = 0
        while (y < h) {
            if (luma(px[i]) < threshold) {
                nonWhite++
                if (nonWhite > allow) return false
            }
            i += w
            y++
        }
        return true
    }

    /**
     * 对比度矩阵（4×5 展开的 20 个值），给 ColorMatrixColorFilter 用。
     *
     * 用 ColorMatrix 而不是逐像素 LUT：A7 四核 + 1GB 的机器上，
     * 一张 479×718 走一遍逐像素循环要几十毫秒，翻页能感觉到；
     * ColorMatrix 由渲染管线做，几乎零成本，且能随时开关不用重新解码。
     *
     * @param gain 对比度增益（>1 提对比）
     * @param bias 亮度偏移，正值把纸白抬到纯白（墨水屏上灰纸更显脏）
     */
    fun contrastMatrix(gain: Float = 1.18f, bias: Float = 6f): FloatArray {
        val t = 128f * (1f - gain) + bias
        return floatArrayOf(
            gain, 0f, 0f, 0f, t,
            0f, gain, 0f, 0f, t,
            0f, 0f, gain, 0f, t,
            0f, 0f, 0f, 1f, 0f
        )
    }

    /**
     * 对比度档位。
     *
     * 扫描件（照片里这种）纸面本来就是 200~230 的浅灰，直接上屏就是「复印件感」；
     * 而彩色漫画转灰后，中间调一压就容易丢网点。所以分档而不是一刀切：
     * 轻度只把纸白推到纯白、墨色略压，页面结构不动 —— 这是默认档。
     *
     * [code] 会落盘到 Prefs，**改名等于重置用户设置**，不要随手改。
     */
    enum class ContrastLevel(val code: String, val gain: Float, val bias: Float) {
        OFF("off", 1f, 0f),
        LIGHT("light", 1.14f, 4f),
        MEDIUM("medium", 1.28f, 9f),
        STRONG("strong", 1.42f, 14f);

        companion object {
            /** 未知值回落到 [LIGHT]（默认档），不返回 OFF —— 老用户升级后不该突然变灰 */
            fun from(code: String?): ContrastLevel =
                values().firstOrNull { it.code == code } ?: LIGHT
        }
    }

    /** 按档位取矩阵；[ContrastLevel.OFF] 时返回恒等矩阵（调用方通常直接去掉滤镜） */
    fun contrastMatrix(level: ContrastLevel): FloatArray =
        if (level == ContrastLevel.OFF) contrastMatrix(1f, 0f)
        else contrastMatrix(level.gain, level.bias)
}

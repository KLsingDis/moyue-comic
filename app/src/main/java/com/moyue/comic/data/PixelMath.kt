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

    /**
     * 白边判定：亮度 >= 这个值才算「没被画过的纸面」。
     *
     * 旧值 236 太松。扫描件里的浅灰线稿、网点、气泡边框常落在 200~235，
     * 缩略图上再被双线性平滑一次，就正好挤进 236 附近；整行因此被判成白边，
     * 1.3.4 在真机上把页面顶部的「——春天」气泡与第一格上沿整段吃掉了。
     *
     * 1.3.5 提到 250，只放过接近纯白的纸面。代价是纸面本身偏灰（200~240）的
     * 扫描件几乎不会被裁 —— 这正是要的方向：宁可留白边，也不能吃画面。
     */
    const val PAPER_LUMA = 250

    /**
     * 检测出的内容框至少要在**两个轴**上都占到这个比例，否则认定是误判、整页不裁。
     *
     * 白边上有脏点、纸纹、装订阴影时，零容忍扫描会停在这些像素上，框会缩成一个
     * 很小的矩形；按它裁切等于把一颗脏点放大成整屏。真实漫画页的内容框远大于
     * 25%（即便是留白很多的扉页），所以这条护栏不会误伤正常页面。
     */
    private const val MIN_CONTENT = 0.25f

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
     * 1.3.3 及更早是包围盒 + 整行均值；1.3.4 改成「一行里允许 N% 非白像素」。
     * 后者仍被真机证伪：细线稿一行里本来就只有几个像素，落在允差里就被当成
     * 白边，扫描可以一路越过它往页面里走（照片里「——春天」气泡消失、
     * 第三格只剩顶部，就是上下两条边都被越过了）。
     *
     * 1.3.5 改成**零容忍**：一行/列里只要有**一个**像素暗于 [PAPER_LUMA]，
     * 这条边立刻停住，不再往里扫。代价是「白边上有脏点/纸纹的扫描件不裁」，
     * 换来的是任何浅色内容都不可能被当成白边。
     *
     * 另外两道护栏：
     *  - 单边最多裁该轴的 [maxEdge]（保守 10% / 标准 20%）；
     *  - 检测出的内容框在任一轴上小于 [MIN_CONTENT]（25%）就认定是误判，整页不裁。
     *
     * 第二条专治「白边上有个脏点」：脏点会让扫描停得很靠外，内容框只剩几个像素，
     * 真裁下去就是把一个脏点放大成整屏。注意它检查的是**原始检测框**，
     * 不是被 maxEdge 钳过的框 —— 钳过的框永远不小于 80%×80%，查不出误判。
     *
     * [code] 会落盘到 Prefs，**改名等于重置用户设置**，不要随手改。
     */
    enum class CropLevel(
        val code: String,
        /** 单边最多裁掉该轴的比例 */
        val maxEdge: Float
    ) {
        /** 关：完全不裁。1.3.5 起的默认档 —— 整页完整优先于省一点白边 */
        OFF("off", 0f),
        /** 保守：零容忍判白 + 单边最多 10% */
        CONSERVATIVE("conservative", 0.10f),
        /** 标准：零容忍判白 + 单边最多 20% */
        STANDARD("standard", 0.20f);

        companion object {
            /** 未知值一律回落到 [OFF]：认不出来就别裁，绝不可能吃掉画面 */
            fun from(code: String?): CropLevel =
                values().firstOrNull { it.code == code } ?: OFF
        }
    }

    /**
     * 在 w×h 的 ARGB 像素里找可以裁掉的白边，返回 [left, top, right, bottom]（右/下为开区间）。
     *
     * 返回 null 的情况（都不该裁）：
     *  1. 档位是 [CropLevel.OFF]；
     *  2. 整页纯白（判不出来）；
     *  3. 四边都没裁掉 2% 以上（裁了没意义，还多一次拷贝）；
     *  4. 检测出的内容框在任一轴上都不到 [MIN_CONTENT]（多半是白边上的脏点/纸纹，
     *     真裁下去会把脏点放大成整屏）；
     *  5. 参数非法。
     *
     * 判白是**零容忍**的：某行/列里只要有一个像素暗于 [threshold]，它就不算白边，
     * 这条边的扫描立即停止。这样细线稿、浅灰网点、气泡边框都不可能被跨过。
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

        // 逐边向内扫描：全白的行/列直接跳过，碰到第一条含任何墨色的行/列就停。
        // 绝不越过它继续找内容 —— 越过去就是 1.3.4 吃掉浅色线稿的根因。
        var top = 0
        while (top < h && rowBlank(argb, top * w, w, threshold)) top++
        if (top >= h) return null          // 整页都是白边

        var bottom = h - 1
        while (bottom > top && rowBlank(argb, bottom * w, w, threshold)) bottom--

        var left = 0
        while (left < w && colBlank(argb, left, w, h, threshold)) left++
        if (left >= w) return null

        var right = w - 1
        while (right > left && colBlank(argb, right, w, h, threshold)) right--

        // 误判护栏：内容框太窄或太矮，说明扫描停在脏点/纸纹上，不是真的内容区。
        // 必须用**钳制前**的框来判断 —— maxEdge 钳过的框永远 ≥80%×80%，查不出来。
        val rawW = right - left + 1
        val rawH = bottom - top + 1
        if (rawW < w * MIN_CONTENT || rawH < h * MIN_CONTENT) return null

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
        return intArrayOf(l, t, r, b)
    }

    /** 从 offset 开始的 len 个像素**全部**是纸白才算白边（零容忍） */
    private fun rowBlank(px: IntArray, offset: Int, len: Int, threshold: Int): Boolean {
        for (i in 0 until len) {
            if (luma(px[offset + i]) < threshold) return false
        }
        return true
    }

    /** 第 x 列（w 个像素一行的跨度）里**全部**是纸白才算白边（零容忍） */
    private fun colBlank(px: IntArray, x: Int, w: Int, h: Int, threshold: Int): Boolean {
        var i = x
        var y = 0
        while (y < h) {
            if (luma(px[i]) < threshold) return false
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

    /**
     * 锐化档位（1.3.6 起）。
     *
     * 为什么补这一步：1200 宽的扫描页在 768 宽的面板上，`createScaledBitmap`
     * 用双线性一次缩掉 1.875 倍，只采 2×2 邻域 —— 细线被摊成两像素的浅灰，
     * 网点还会拍频。锐化把「被摊开」的笔画收回来一部分，是唯一能把观感从
     * 「糊」推向「实」的手段。
     *
     * 默认 [LIGHT]：墨水屏只有 16 级灰，强锐化在网点/灰底扫描件上会出现
     * 白边光晕（halo），得不偿失。
     *
     * [code] 会落盘到 Prefs，**改名等于重置用户设置**，不要随手改。
     */
    enum class SharpenLevel(val code: String, val amount: Float) {
        /** 关 */
        OFF("off", 0f),
        /** 轻：默认档，只收笔画，不出光晕 */
        LIGHT("light", 0.35f),
        /** 强：线条更实，代价是网点页可能出光晕 */
        STRONG("strong", 0.7f);

        companion object {
            /**
             * 未知值回落到 [LIGHT]（默认档）。
             * 注意与 [CropLevel] 相反：裁边认不出来时选「不裁」是因为错了会吃掉画面，
             * 锐化认不出来时选「轻」是因为它不会破坏内容，只是观感偏好。
             */
            fun from(code: String?): SharpenLevel =
                values().firstOrNull { it.code == code } ?: LIGHT
        }
    }

    /** 低于这个幅度的细节视为纸纹/网点噪声，原样保留（0..255 灰度尺度） */
    const val SHARPEN_THRESHOLD = 6

    /**
     * 只有真的降过采样才值得锐化。
     *
     * 原图本来就 ≤ 屏幕时（PDF 小页、低清扫描件）放大后再锐化只会放大 JPEG
     * 块噪声和纸纹，反而更脏。
     */
    const val SHARPEN_MIN_RATIO = 1.3f

    fun shouldSharpen(srcW: Int, dstW: Int, amount: Float): Boolean =
        amount > 0f && srcW > 0 && dstW > 0 && srcW >= dstW * SHARPEN_MIN_RATIO

    /**
     * 3×3 高斯反锐化掩模（unsharp mask），**原地**处理 [px] 指向的 ARGB 像素。
     *
     *   blur = [1 2 1; 2 4 2; 1 2 1] / 16
     *   d    = luma - blur
     *   out  = clamp(channel + amount × d)   // |d| ≤ threshold 时 out = 原值
     *
     * 三点设计取舍：
     *  - **只算亮度**：漫画主体是灰的，按亮度求边缘再等量加到 RGB 三个通道，
     *    彩色页也不会串色，还省掉 3 次模糊计算。
     *  - **带阈值**：扫描件纸面有灰噪，无阈值锐化会把它放大成「沙砾感」。
     *  - **3 行滚动缓冲**：只申请 6 个长度为 w 的 IntArray（约 18KB），
     *    不额外申请整图数组，1GB 机器上峰值可控。
     *
     * @param amount 0 表示不处理
     * @param threshold 细节阈值，见 [SHARPEN_THRESHOLD]
     */
    fun sharpen(
        px: IntArray,
        w: Int,
        h: Int,
        amount: Float,
        threshold: Int = SHARPEN_THRESHOLD
    ) {
        if (amount <= 0f || w <= 0 || h <= 0 || px.size < w * h) return

        // 每条缓冲对应「上一行 / 当前行 / 下一行」，滚动复用，每行只算一次
        var lumA = IntArray(w); var hA = IntArray(w)
        var lumC = IntArray(w); var hC = IntArray(w)
        var lumB = IntArray(w); var hB = IntArray(w)

        fillRow(px, w, 0, lumC, hC)
        fillRow(px, w, minOf(1, h - 1), lumB, hB)
        lumC.copyInto(lumA); hC.copyInto(hA)

        var y = 0
        while (y < h) {
            val off = y * w
            for (x in 0 until w) {
                val blur = (hA[x] + 2 * hC[x] + hB[x]) shr 2
                val d = lumC[x] - blur
                // 负号判断写成区间外判断，避免 Math.abs 的额外调用
                if (d <= threshold && d >= -threshold) continue

                val p = px[off + x]
                val delta = (amount * d).toInt()
                val r = clamp255(((p shr 16) and 0xFF) + delta)
                val g = clamp255(((p shr 8) and 0xFF) + delta)
                val b = clamp255((p and 0xFF) + delta)
                // 保留 alpha：透明像素（PDF 渲染边界）不该被抹成不透明
                px[off + x] = (p and -0x1000000) or (r shl 16) or (g shl 8) or b
            }

            if (y == h - 1) break
            // 三缓冲轮转：A←C←B←旧 A，再把旧 A 填成第 y+2 行
            var t = lumA; lumA = lumC; lumC = lumB; lumB = t
            t = hA; hA = hC; hC = hB; hB = t
            fillRow(px, w, minOf(y + 2, h - 1), lumB, hB)
            y++
        }
    }

    /** 算第 y 行的亮度与水平模糊（(1 2 1)/4，边缘按钳制处理） */
    private fun fillRow(px: IntArray, w: Int, y: Int, lum: IntArray, blur: IntArray) {
        val off = y * w
        for (x in 0 until w) lum[x] = luma(px[off + x])
        if (w == 1) {
            blur[0] = lum[0]
            return
        }
        blur[0] = (lum[0] * 3 + lum[1]) shr 2
        blur[w - 1] = (lum[w - 2] + lum[w - 1] * 3) shr 2
        for (x in 1 until w - 1) {
            blur[x] = (lum[x - 1] + 2 * lum[x] + lum[x + 1]) shr 2
        }
    }

    private fun clamp255(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v
}

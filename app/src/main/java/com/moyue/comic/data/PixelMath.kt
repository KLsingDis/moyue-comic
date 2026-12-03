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
     * 固定兜底阈值：只有在纸色不可信（[PAPER_FLOOR] 以下）时才使用。
     *
     * 旧值 236 太松。扫描件里的浅灰线稿、网点、气泡边框常落在 200~235，
     * 缩略图上再被双线性平滑一次，就正好挤进 236 附近；整行因此被判成白边，
     * 1.3.4 在真机上把页面顶部的「——春天」气泡与第一格上沿整段吃掉了。
     *
     * 1.3.5 提到 250，只放过接近纯白的纸面；代价是纸面本身偏灰（235~248）的
     * 扫描件几乎不会被裁。1.3.8 起改由 [paperThreshold] 按环带纸色自适应，
     * 这里只作为「认不出纸色」时的安全回退 —— 宁可少裁，不能吃画面。
     */
    const val PAPER_LUMA = 250

    /** 纸色采样环带宽度：四边各取该轴长度的 2% */
    private const val PAPER_RING = 0.02f

    /** 环带 p90 低于这个值：整页偏暗（夜景/满版暗页），自适应不可信，回退固定阈值 */
    private const val PAPER_FLOOR = 235

    /** 自适应阈值 = 纸色 - 偏差；判白略低于纸色，容忍纸纹与 JPEG 噪点 */
    private const val PAPER_BIAS = 8

    /** 自适应阈值下限：再低就会把浅灰线稿吃进「白边」 */
    private const val PAPER_MIN = 232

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
     * 裁边档位（1.3.8 Crop 2.0）。
     *
     * 历史：1.3.3 是包围盒 + 整行均值；1.3.4 改成「一行里允许 N% 非白像素」，
     * 两者都被真机证伪 —— 细线稿一行里本来就只有几个像素，落在允差里就被当成
     * 白边，扫描一路越过去（照片里「——春天」气泡消失、第三格只剩顶部）。
     * 1.3.5 改成零容忍 + 固定 250 阈值，但「白边上有孤立脏点」「纸色 235~248」
     * 两类扫描件就完全裁不动。
     *
     * 1.3.8 Crop 2.0：
     *  - 判白阈值改为按四边环带纸色自适应（见 [paperThreshold]）；
     *  - 标准档先剔除 8 邻域孤立噪点，再零容忍扫描；
     *  - 取消单边 10%/20% 固定上限，改为**双轴内容占比**护栏：
     *    内容框在宽、高两个方向都必须占到 [minContent]，否则整页不裁。
     *    允许左右/上下不对称（左 30% 右 0 的白边也能一次裁掉）。
     *
     * [code] 会落盘到 Prefs，**改名等于重置用户设置**，不要随手改。
     */
    enum class CropLevel(
        val code: String,
        /** 内容框在宽、高两个轴上至少各自占到的比例（双轴独立判断） */
        val minContent: Float,
        /** 是否剔除孤立噪点（8 邻域内没有第二个暗像素才算噪点） */
        val despeckle: Boolean
    ) {
        /** 关：完全不裁。1.3.5 起的默认档 —— 整页完整优先于省一点白边 */
        OFF("off", 1f, false),
        /** 保守：零容忍判白，不剔除脏点；内容框双轴 ≥50% */
        CONSERVATIVE("conservative", 0.50f, false),
        /** 标准：剔除孤立脏点后零容忍；内容框双轴 ≥35% */
        STANDARD("standard", 0.35f, true);

        companion object {
            /** 未知值一律回落到 [OFF]：认不出来就别裁，绝不可能吃掉画面 */
            fun from(code: String?): CropLevel =
                values().firstOrNull { it.code == code } ?: OFF
        }
    }

    /**
     * 从四边环带估纸色，返回判白阈值（1.3.8 Crop 2.0）。
     *
     * 取四边各 2% 宽的环带，统计 luma 的 **p90** 作为纸色 `P`：
     *  - `P < 235`（夜景、满版暗页）→ 自适应不可信，退回固定 [PAPER_LUMA]；
     *  - 否则 `T = clamp(P - 8, 232, 250)`。
     *
     * 纸色 245 的扫描件用 237 判白，白边能裁；满 bleed 页环带仍接近 255，
     * `T≈247`，深色画面照样是「墨」，不会把内容当白边。
     */
    fun paperThreshold(w: Int, h: Int, argb: IntArray): Int {
        if (w <= 0 || h <= 0 || argb.size < w * h) return PAPER_LUMA
        val bx = maxOf(1, (w * PAPER_RING).toInt())
        val by = maxOf(1, (h * PAPER_RING).toInt())

        val hist = IntArray(256)
        var n = 0
        for (y in 0 until h) {
            val rowInBand = y < by || y >= h - by
            val base = y * w
            for (x in 0 until w) {
                if (!rowInBand && x >= bx && x < w - bx) continue
                hist[luma(argb[base + x])]++
                n++
            }
        }
        if (n <= 0) return PAPER_LUMA

        val target = (n * 0.90f).toInt().coerceAtLeast(1)
        var acc = 0
        var p90 = 255
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target) {
                p90 = v
                break
            }
        }
        if (p90 < PAPER_FLOOR) return PAPER_LUMA
        return (p90 - PAPER_BIAS).coerceIn(PAPER_MIN, PAPER_LUMA)
    }

    /**
     * 标准档的孤立点剔除：暗像素若 8 邻域内没有第二个暗像素，视为 JPEG 盐噪点。
     *
     * 只删「孤立 1px」，不碰任何成型笔画：
     *  - 1px 横线/竖线/斜线：相邻像素也是暗的，保留；
     *  - 3px 线稿、网点：成片相连，保留；
     *  - 白边上的一颗脏点：8 邻域全白，删除，扫描可以继续往里走。
     */
    private fun inkMask(argb: IntArray, w: Int, h: Int, threshold: Int): BooleanArray {
        val dark = BooleanArray(w * h)
        for (i in 0 until w * h) if (luma(argb[i]) < threshold) dark[i] = true

        val ink = BooleanArray(w * h)
        for (y in 0 until h) {
            val base = y * w
            for (x in 0 until w) {
                val i = base + x
                if (!dark[i]) continue
                var joined = false
                var dy = -1
                while (dy <= 1 && !joined) {
                    val yy = y + dy
                    if (yy in 0 until h) {
                        var dx = -1
                        while (dx <= 1) {
                            if (dx != 0 || dy != 0) {
                                val xx = x + dx
                                if (xx in 0 until w && dark[yy * w + xx]) {
                                    joined = true
                                    break
                                }
                            }
                            dx++
                        }
                    }
                    dy++
                }
                ink[i] = joined
            }
        }
        return ink
    }

    /**
     * 在 w×h 的 ARGB 像素里找可以裁掉的白边，返回 [left, top, right, bottom]（右/下为开区间）。
     *
     * 返回 null 的情况（都不该裁）：
     *  1. 档位是 [CropLevel.OFF]；
     *  2. 整页纯白（判不出来）；
     *  3. 四边都没裁掉 2% 以上（裁了没意义，还多一次拷贝）；
     *  4. 内容框在宽或高任一轴上不足 [CropLevel.minContent]（多半是白边上的
     *     脏点/纸纹，真裁下去会把脏点放大成整屏）；
     *  5. 参数非法。
     *
     * 判白阈值由 [paperThreshold] 逐页估算；标准档先经 [inkMask] 剔除孤立噪点，
     * 之后仍是**零容忍**：某行/列里只要有一个「墨」像素，这条边立即停住。
     *
     * @param margin 判定后向外扩的像素，避免把贴边的描边切掉
     */
    fun contentRect(
        w: Int,
        h: Int,
        argb: IntArray,
        margin: Int = 1,
        level: CropLevel = CropLevel.CONSERVATIVE
    ): IntArray? {
        if (level == CropLevel.OFF) return null
        if (w <= 0 || h <= 0 || argb.size < w * h) return null

        val threshold = paperThreshold(w, h, argb)
        val ink = if (level.despeckle) inkMask(argb, w, h, threshold) else null

        // 逐边向内扫描：全白的行/列直接跳过，碰到第一条含任何墨色的行/列就停。
        // 绝不越过它继续找内容 —— 越过去就是 1.3.4 吃掉浅色线稿的根因。
        var top = 0
        while (top < h && rowBlank(argb, ink, top * w, w, threshold)) top++
        if (top >= h) return null          // 整页都是白边

        var bottom = h - 1
        while (bottom > top && rowBlank(argb, ink, bottom * w, w, threshold)) bottom--

        var left = 0
        while (left < w && colBlank(argb, ink, left, w, h, threshold)) left++
        if (left >= w) return null

        var right = w - 1
        while (right > left && colBlank(argb, ink, right, w, h, threshold)) right--

        // 双轴内容占比护栏：内容框太窄或太矮，说明扫描停在脏点/纸纹上，不是真的
        // 内容区。允许左右/上下不对称，但两个轴都必须够大。
        val rawW = right - left + 1
        val rawH = bottom - top + 1
        if (rawW < w * level.minContent || rawH < h * level.minContent) return null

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

    /**
     * 从 offset 开始的 len 个像素**全部**是纸白才算白边（零容忍）。
     * [ink] 非空时按标准档剔除孤立点后的墨迹掩码判断。
     */
    private fun rowBlank(
        px: IntArray,
        ink: BooleanArray?,
        offset: Int,
        len: Int,
        threshold: Int
    ): Boolean {
        for (i in 0 until len) {
            val idx = offset + i
            val dark = if (ink != null) ink[idx] else luma(px[idx]) < threshold
            if (dark) return false
        }
        return true
    }

    /** 第 x 列（w 个像素一行的跨度）里**全部**是纸白才算白边（零容忍） */
    private fun colBlank(
        px: IntArray,
        ink: BooleanArray?,
        x: Int,
        w: Int,
        h: Int,
        threshold: Int
    ): Boolean {
        var i = x
        var y = 0
        while (y < h) {
            val dark = if (ink != null) ink[i] else luma(px[i]) < threshold
            if (dark) return false
            i += w
            y++
        }
        return true
    }

    /**
     * 横向白沟（gutter）：整行全是纸白的连续行带，返回每个行带的中心行号。
     *
     * 1.3.8 的适应宽度分页用它做段边界吸附：漫画面板之间几乎总有一条横向白沟，
     * 段边界落在沟中心就不会把任何面板拦腰切。判白与 [contentRect] 同判据
     * （零容忍，[PAPER_LUMA]），速度线/网点页只要有一像素墨色就不算沟。
     *
     * @param minBand 行带最少连续行数（调用方传 dp(6)）：1~2px 的纸白缝可能是
     *                面板边框的高光，不是沟，吸附上去等于贴着边框切。
     */
    fun gutterBands(
        w: Int,
        h: Int,
        argb: IntArray,
        minBand: Int,
        threshold: Int = PAPER_LUMA
    ): IntArray {
        if (w <= 0 || h <= 0 || argb.size < w * h || minBand <= 0) return IntArray(0)
        val centers = ArrayList<Int>()
        var y = 0
        while (y < h) {
            if (!rowBlank(argb, null, y * w, w, threshold)) {
                y++
                continue
            }
            val start = y
            while (y < h && rowBlank(argb, null, y * w, w, threshold)) y++
            if (y - start >= minBand) centers.add((start + y - 1) / 2)
        }
        return centers.toIntArray()
    }

    /**
     * 适应宽度分页：把 [bmpH] 高的位图按视口 [boxH] 切成若干段，返回每段起始行
     * （绝对坐标，即 panOffsetY 的取值）。不溢出时恒为 [0]（单段，语义同 1.3.7）。
     *
     * 段边界优先吸附白沟：在 [start + boxH/2, start + boxH] 窗口内取**最接近
     * start + boxH** 的沟中心（窗口下限保证每段至少半屏，不会切出碎段）；
     * 窗口内没有沟就等分兜底。末段起始恒为 bmpH - boxH，保证页底一定在某段里
     * 完整露出 —— 「画面完整显示」是这条函数的硬不变量。
     *
     * 相邻段允许重叠（吸附点早于等分点时），重叠区是白沟，观感无代价；
     * 但绝不允许留缝：next <= start + boxH 恒成立，故并集覆盖整页。
     */
    fun segmentStarts(bmpH: Int, boxH: Int, gutters: IntArray): IntArray {
        if (boxH <= 0 || bmpH <= boxH) return intArrayOf(0)
        val panMax = bmpH - boxH
        val starts = ArrayList<Int>()
        starts.add(0)
        var start = 0
        while (start < panMax) {
            val ideal = (start + boxH).coerceAtMost(panMax)
            val lo = start + boxH / 2
            var best = -1
            for (g in gutters) if (g in lo..ideal && g > best) best = g
            val next = if (best >= 0) best else ideal
            if (next <= start) break   // 护栏：沟中心不可能早于窗口下限，双保险
            starts.add(next)
            start = next
        }
        return starts.toIntArray()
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

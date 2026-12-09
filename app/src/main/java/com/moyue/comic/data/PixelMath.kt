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
     * [contentRect] 退出原因码（1.4.0 诊断用，只贴标签，**不改判据**）。
     * 设置页诊断面板据此解释「为什么这一页没裁」，复盘根因 E
     * （源文件特征被当 bug）从此有解释出口。
     */
    const val CROP_REASON_OFF = 0          // 档位关 / 参数非法
    const val CROP_REASON_GUARD = 1        // 护栏放弃（整页纯白 / 双轴占比不足且停止边墨量成型）
    const val CROP_REASON_DUST = 2         // 扫描停在孤立墨点（占比护栏触发且停止边墨量稀疏）
    const val CROP_REASON_FULL_BLEED = 3   // 四边都没裁掉 2% 以上（满 bleed，不值得裁）
    const val CROP_REASON_CROPPED = 4      // 真的裁了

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
     * @param reasonOut 可选出参（长度 ≥1）：写入退出原因码 [CROP_REASON_OFF] 等。
     *   传 null 时不做任何额外计算，翻页路径零开销。
     */
    fun contentRect(
        w: Int,
        h: Int,
        argb: IntArray,
        margin: Int = 1,
        level: CropLevel = CropLevel.CONSERVATIVE,
        reasonOut: IntArray? = null
    ): IntArray? {
        if (level == CropLevel.OFF) {
            reasonOut?.set(0, CROP_REASON_OFF)
            return null
        }
        if (w <= 0 || h <= 0 || argb.size < w * h) {
            reasonOut?.set(0, CROP_REASON_OFF)
            return null
        }

        val threshold = paperThreshold(w, h, argb)
        val ink = if (level.despeckle) inkMask(argb, w, h, threshold) else null

        // 边缘扫描黑线 / 装订暗影剥离（Crop 3.0）：
        // 先分别探测四边外缘的薄暗带宽度，再用裁剪后的内部范围 [scanL..scanR, scanT..scanB]
        // 扫描白边，防止左/右黑框连带卡住上/下白边扫描。
        val maxEdge = maxOf(2, (minOf(w, h) * 0.015f).toInt()).coerceAtMost(6)
        val gapNeed = 3
        val skipL = skipEdgeBlackLeft(argb, ink, w, h, threshold, maxEdge, gapNeed)
        val skipR = skipEdgeBlackRight(argb, ink, w, h, skipL, threshold, maxEdge, gapNeed)
        val skipT = skipEdgeBlackTop(argb, ink, w, h, threshold, maxEdge, gapNeed, skipL, w - skipR)
        val skipB = skipEdgeBlackBottom(argb, ink, w, h, skipT, threshold, maxEdge, gapNeed, skipL, w - skipR)
        val scanL = skipL
        val scanR = w - skipR
        val scanT = skipT
        val scanB = h - skipB
        val scanW = scanR - scanL

        var top = scanT
        while (top < scanB && rowBlank(argb, ink, top * w + scanL, scanW, threshold)) top++
        if (top >= scanB) {
            reasonOut?.set(0, CROP_REASON_GUARD)   // 整页都是白边，判不出内容
            return null
        }

        var bottom = scanB - 1
        while (bottom > top && rowBlank(argb, ink, bottom * w + scanL, scanW, threshold)) bottom--
        if (level.despeckle) {
            val pageSkip = skipFooterPageNumber(argb, ink, w, h, top, bottom, threshold, scanL, scanW)
            if (pageSkip > 0) {
                bottom -= pageSkip
                while (bottom > top && rowBlank(argb, ink, bottom * w + scanL, scanW, threshold)) bottom--
            }
        }

        val scanH = bottom - top + 1
        var left = scanL
        while (left < scanR && colBlankOffset(argb, ink, left, w, top, scanH, threshold)) left++
        if (left >= scanR) {
            reasonOut?.set(0, CROP_REASON_GUARD)
            return null
        }

        var right = scanR - 1
        while (right > left && colBlankOffset(argb, ink, right, w, top, scanH, threshold)) right--

        // 双轴内容占比护栏：内容框太窄或太矮，说明扫描停在脏点/纸纹上，不是真的
        // 内容区。允许左右/上下不对称，但两个轴都必须够大。
        val rawW = right - left + 1
        val rawH = bottom - top + 1
        if (rawW < w * level.minContent || rawH < h * level.minContent) {
            if (reasonOut != null) {
                // dust-stop 与 guard 的区分（方案 A3）：失败轴的停止边墨量稀疏
                // （<1% 轴长，孤立脏点量级）= dust-stop；墨量成型（边框/内容）= guard
                val wFail = rawW < w * level.minContent
                val hFail = rawH < h * level.minContent
                var sparse = true
                if (wFail) {
                    sparse = colInkCount(argb, ink, left, w, h, threshold) * 100 < h &&
                        colInkCount(argb, ink, right, w, h, threshold) * 100 < h
                }
                if (hFail && sparse) {
                    sparse = rowInkCount(argb, ink, top * w, w, threshold) * 100 < w &&
                        rowInkCount(argb, ink, bottom * w, w, threshold) * 100 < w
                }
                reasonOut[0] = if (sparse) CROP_REASON_DUST else CROP_REASON_GUARD
            }
            return null
        }

        val l = (left - margin).coerceAtLeast(0)
        val t = (top - margin).coerceAtLeast(0)
        val r = (right + 1 + margin).coerceAtMost(w)
        val b = (bottom + 1 + margin).coerceAtMost(h)
        val cw = r - l
        val ch = b - t
        if (cw <= 0 || ch <= 0) {
            reasonOut?.set(0, CROP_REASON_GUARD)
            return null
        }

        // 没裁掉多少：不值得付出一次 bitmap 拷贝
        if (cw >= w * 0.98 && ch >= h * 0.98) {
            reasonOut?.set(0, CROP_REASON_FULL_BLEED)
            return null
        }
        reasonOut?.set(0, CROP_REASON_CROPPED)
        return intArrayOf(l, t, r, b)
    }

    /** 第 x 列的墨像素数（原因码用；[ink] 非空时按剔噪后掩码计） */
    private fun colInkCount(
        px: IntArray,
        ink: BooleanArray?,
        x: Int,
        w: Int,
        h: Int,
        threshold: Int
    ): Int {
        var n = 0
        var i = x
        var y = 0
        while (y < h) {
            val dark = if (ink != null) ink[i] else luma(px[i]) < threshold
            if (dark) n++
            i += w
            y++
        }
        return n
    }

    /** 从 offset 开始一行（len 个像素）的墨像素数（原因码用） */
    private fun rowInkCount(
        px: IntArray,
        ink: BooleanArray?,
        offset: Int,
        len: Int,
        threshold: Int
    ): Int {
        var n = 0
        for (i in 0 until len) {
            val idx = offset + i
            val dark = if (ink != null) ink[idx] else luma(px[idx]) < threshold
            if (dark) n++
        }
        return n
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
     * 切点候选的最少连续纸白行数。
     *
     * 1~2px 的全宽白缝多半是面板边框的高光 / JPEG 振铃，贴着它切看起来像
     * 「面板被削掉一条边」；3 行（约原图 7px）才算真的沟。
     */
    const val SEG_MIN_BAND = 3

    /**
     * 单段最小高度。1.3.9 验收发现「270px（maxChunk/3）」会把常见三行页挡在门外：
     * 上下两行只有 254/261 行，整页只能缩到 0.754。120 行仍是一整块面板，
     * 而且空白/切点代价会自己压住碎切。
     */
    const val SEG_MIN_CHUNK = 120

    /** 段高超过视口时每像素的代价：重罚，宁可整页缩小也不把画格切一半 */
    private const val SEG_OVER_COST = 8.0

    /** 段高不足视口时每像素的代价：轻罚，只为避免切出只占小半屏的碎段 */
    private const val SEG_WASTE_COST = 0.35

    /** 每个切点的固定代价：抵消「多切一刀就少浪费一点」的倾向 */
    private const val SEG_CUT_COST = 45.0

    /** 切在面板黑框上的额外代价：有纸白沟时优先用沟 */
    private const val SEG_RULE_COST = 20.0

    /** 无安全切点时整页最多缩到视口的这个比例；再长就保留段内拖动 */
    const val SEG_MIN_SCALE = 0.667f

    /**
     * 适应宽度分页：找**安全切点**，返回每段起始行 `[0, c1, c2, …]`
     * （末段隐含到页底 h）。页不溢出或找不到安全切点时恒为 `[0]`。
     *
     * 为什么不沿用 1.3.8 的「窗口内吸附白沟 + 等分兜底」：兜底会在任意位置切，
     * 真机反馈 kako 第 9 页第 2 段从面板正中开始，用户看到的是一个没有上边框
     * 的半格。分页第一原则是**画面完整**，宁可整页缩小也不硬切。
     *
     * 候选只有两类，且都必须**横贯整幅宽**，切下去不可能穿过画格/人物/气泡：
     *  1. **纸白行带**：整行零墨、连续 ≥ [SEG_MIN_BAND] 行，且上下 4 行内有一侧
     *     墨量 ≥50% 宽（面板之间的横向沟；整页只有一列竖字的免责页不切）；
     *  2. **面板横框线**：整行墨量 ≥80% 宽、最长连续暗段 ≥70% 宽、厚度 1..w/24，
     *     且框线上下 3 行都 <60% 宽。成片画格的黑边框可以切（比纸白沟更省高度），
     *     而满版暗页/深色成片画面因为「带外上下也有大片墨」被排除。
     *
     * 选段用 DP：段高 > [maxChunk] 重罚、< [maxChunk] 轻罚、每个切点固定罚。
     * 「有沟就切、切完两段都装得下、没沟就一段」是同一个代价函数的自然结果，
     * 不需要另写「优先 / 兜底」两套分支。
     *
     * @param maxChunk 单段允许的最大高度（视口高）
     * @param threshold 判白阈值，传 [paperThreshold] 的结果；深色满版页整行都有墨，
     *                  自然不会被当成沟
     */
    fun pageCuts(
        w: Int,
        h: Int,
        argb: IntArray,
        maxChunk: Int,
        threshold: Int = PAPER_LUMA
    ): IntArray {
        if (w <= 0 || h <= 0 || argb.size < w * h || maxChunk <= 0 || h <= maxChunk) {
            return intArrayOf(0)
        }

        // 逐行统计墨量（判白阈值的暗像素数）与最长连续暗段
        val ink = IntArray(h)
        val dark = IntArray(h)
        var anyInk = false
        for (y in 0 until h) {
            val base = y * w
            var c = 0
            var run = 0
            var best = 0
            for (x in 0 until w) {
                if (luma(argb[base + x]) < threshold) {
                    c++
                    run++
                    if (run > best) best = run
                } else {
                    run = 0
                }
            }
            ink[y] = c
            dark[y] = best
            if (c > 0) anyInk = true
        }
        if (!anyInk) return intArrayOf(0)   // 全白页：没有内容可切

        val cands = ArrayList<Int>()
        val isRule = BooleanArray(h)

        // 候选 1：整行零墨的连续行带，切在带首行（带内全是纸白，切哪都一样）。
        // 还必须有一侧紧邻「横贯的」内容：竖排免责声明/后记那种「整页只有一列竖字」
        // 的页面，字与字之间也是整行零墨，若不拦会从句中切开（1.3.9 真机 ment 第 6 页）。
        var y = 0
        while (y < h) {
            if (ink[y] != 0) {
                y++
                continue
            }
            val s = y
            while (y < h && ink[y] == 0) y++
            if (y - s < SEG_MIN_BAND) continue
            var up = 0
            var dn = 0
            for (k in maxOf(0, s - 4) until s) up = maxOf(up, ink[k])
            for (k in y until minOf(h, y + 4)) dn = maxOf(dn, ink[k])
            if (maxOf(up, dn) * 2 >= w) cands.add(s)
        }

        // 候选 2：面板横框线（80% / 70% 用整数比较，避免浮点边界抖动）
        val maxRule = maxOf(2, w / 24)
        y = 0
        while (y < h) {
            if (ink[y] * 5 < w * 4 || dark[y] * 10 < w * 7) {
                y++
                continue
            }
            val s = y
            while (y < h && ink[y] * 5 >= w * 4 && dark[y] * 10 >= w * 7) y++
            if (y - s > maxRule) continue
            var clean = true
            var i = maxOf(0, s - 3)
            while (i < s) {
                if (ink[i] * 5 > w * 3) { clean = false; break }
                i++
            }
            if (clean) {
                i = y
                val end = minOf(h, y + 3)
                while (i < end) {
                    if (ink[i] * 5 > w * 3) { clean = false; break }
                    i++
                }
            }
            if (clean && s > 0) {
                cands.add(s)
                isRule[s] = true
            }
        }
        if (cands.isEmpty()) return intArrayOf(0)
        cands.sort()

        // 节点 = 页顶 + 候选 + 页底
        val nodes = ArrayList<Int>(cands.size + 2)
        nodes.add(0)
        for (c in cands) {
            if (c in 1 until h && nodes[nodes.size - 1] != c) nodes.add(c)
        }
        nodes.add(h)

        val n = nodes.size
        val best = DoubleArray(n) { Double.MAX_VALUE }
        val prev = IntArray(n) { -1 }
        best[0] = 0.0
        // 每段必须真的有墨：否则页尾一大片白边会被切成「空白段」，
        // 用户翻过去只看到一屏纸 —— 那是 bug 不是分页。
        val inkSum = LongArray(h + 1)
        for (row in 0 until h) inkSum[row + 1] = inkSum[row] + ink[row]
        for (j in 1 until n) {
            val bottom = nodes[j]
            for (i in 0 until j) {
                if (best[i] == Double.MAX_VALUE) continue
                val ch = bottom - nodes[i]
                if (ch < SEG_MIN_CHUNK) continue
                if (inkSum[bottom] - inkSum[nodes[i]] <= 0) continue
                var cost = best[i] + if (ch > maxChunk) {
                    (ch - maxChunk) * SEG_OVER_COST
                } else {
                    (maxChunk - ch) * SEG_WASTE_COST
                }
                if (j < n - 1) {
                    cost += SEG_CUT_COST + if (isRule[bottom]) SEG_RULE_COST else 0.0
                }
                if (cost < best[j]) {
                    best[j] = cost
                    prev[j] = i
                }
            }
        }
        if (best[n - 1] == Double.MAX_VALUE) return intArrayOf(0)

        val starts = ArrayList<Int>()
        var j = n - 1
        while (j > 0) {
            starts.add(nodes[j])
            j = prev[j]
            if (j < 0) return intArrayOf(0)
        }
        starts.add(0)
        starts.sort()
        // 最后一个元素恒为页底：段起点不含页底（末段隐含到 h）
        if (starts.size < 2) return intArrayOf(0)
        return starts.subList(0, starts.size - 1).toIntArray()
    }

    /** 切点数组里最高的那一段（末段到 [h]） */
    fun maxChunkHeight(cuts: IntArray, h: Int): Int {
        if (cuts.isEmpty() || h <= 0) return 0
        var maxH = 0
        for (i in cuts.indices) {
            val end = if (i + 1 < cuts.size) cuts[i + 1] else h
            if (end - cuts[i] > maxH) maxH = end - cuts[i]
        }
        return maxH
    }

    /**
     * 没有安全切点时整页要缩到多少才能一段装下。上限 1（不放大），
     * 下限 [SEG_MIN_SCALE]：再长就保留段内拖动 —— 缩太狠反而看不清。
     */
    fun chunkScale(maxChunkH: Int, boxH: Int): Float {
        if (maxChunkH <= 0 || boxH <= 0 || maxChunkH <= boxH) return 1f
        return maxOf(boxH.toFloat() / maxChunkH, SEG_MIN_SCALE)
    }

    /** 整页缩放后切点跟着换算；保持严格递增且落在 (0, h) 内 */
    fun scaleCuts(cuts: IntArray, scale: Float, h: Int): IntArray {
        if (cuts.size <= 1 || scale >= 0.999f || h <= 0) return cuts
        val out = IntArray(cuts.size)
        var last = -1
        for (i in cuts.indices) {
            var v = (cuts[i] * scale).toInt()
            if (v <= last) v = last + 1
            if (v >= h) v = h - 1
            if (v <= last) v = last
            out[i] = v
            last = v
        }
        return if (out.size > 1 && out[1] <= out[0]) intArrayOf(0) else out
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

    // ---------------- Crop 3.0 边缘黑线与页码穿透 ----------------

    private fun colBlankOffset(
        px: IntArray,
        ink: BooleanArray?,
        x: Int,
        stride: Int,
        startY: Int,
        lenY: Int,
        threshold: Int
    ): Boolean {
        var i = startY * stride + x
        var y = 0
        while (y < lenY) {
            val dark = if (ink != null) ink[i] else luma(px[i]) < threshold
            if (dark) return false
            i += stride
            y++
        }
        return true
    }

    private fun skipEdgeBlackTop(
        px: IntArray, ink: BooleanArray?, w: Int, h: Int, thr: Int, maxEdge: Int, gapNeed: Int,
        xStart: Int, xEnd: Int
    ): Int {
        val span = xEnd - xStart
        if (span <= 0) return 0
        var darkEnd = 0
        while (darkEnd < maxEdge && darkEnd < h && !rowBlank(px, ink, darkEnd * w + xStart, span, thr)) darkEnd++
        if (darkEnd == 0 || darkEnd > maxEdge) return 0
        var gap = 0
        while (darkEnd + gap < h && gap < gapNeed && rowBlank(px, ink, (darkEnd + gap) * w + xStart, span, thr)) gap++
        return if (gap >= gapNeed) darkEnd else 0
    }

    private fun skipEdgeBlackBottom(
        px: IntArray, ink: BooleanArray?, w: Int, h: Int, top: Int, thr: Int, maxEdge: Int, gapNeed: Int,
        xStart: Int, xEnd: Int
    ): Int {
        val span = xEnd - xStart
        if (span <= 0) return 0
        var darkEnd = 0
        while (darkEnd < maxEdge && h - 1 - darkEnd > top &&
            !rowBlank(px, ink, (h - 1 - darkEnd) * w + xStart, span, thr)
        ) darkEnd++
        if (darkEnd == 0 || darkEnd > maxEdge) return 0
        var gap = 0
        while (h - 1 - darkEnd - gap > top && gap < gapNeed &&
            rowBlank(px, ink, (h - 1 - darkEnd - gap) * w + xStart, span, thr)
        ) gap++
        return if (gap >= gapNeed) darkEnd else 0
    }

    private fun skipEdgeBlackLeft(
        px: IntArray, ink: BooleanArray?, w: Int, h: Int, thr: Int, maxEdge: Int, gapNeed: Int
    ): Int {
        val yStart = maxEdge.coerceAtMost(h / 4)
        val lenY = (h - yStart * 2).coerceAtLeast(1)
        var darkEnd = 0
        while (darkEnd < maxEdge && darkEnd < w && !colBlankOffset(px, ink, darkEnd, w, yStart, lenY, thr)) darkEnd++
        if (darkEnd == 0 || darkEnd > maxEdge) return 0
        var gap = 0
        while (darkEnd + gap < w && gap < gapNeed && colBlankOffset(px, ink, darkEnd + gap, w, yStart, lenY, thr)) gap++
        return if (gap >= gapNeed) darkEnd else 0
    }

    private fun skipEdgeBlackRight(
        px: IntArray, ink: BooleanArray?, w: Int, h: Int, left: Int, thr: Int, maxEdge: Int, gapNeed: Int
    ): Int {
        val yStart = maxEdge.coerceAtMost(h / 4)
        val lenY = (h - yStart * 2).coerceAtLeast(1)
        var darkEnd = 0
        while (darkEnd < maxEdge && w - 1 - darkEnd > left &&
            !colBlankOffset(px, ink, w - 1 - darkEnd, w, yStart, lenY, thr)
        ) darkEnd++
        if (darkEnd == 0 || darkEnd > maxEdge) return 0
        var gap = 0
        while (w - 1 - darkEnd - gap > left && gap < gapNeed &&
            colBlankOffset(px, ink, w - 1 - darkEnd - gap, w, yStart, lenY, thr)
        ) gap++
        return if (gap >= gapNeed) darkEnd else 0
    }

    /**
     * 标准档穿透页底孤立页码（借鉴 KCC `--cropping 2`）：
     * 仅当底缘高度 <= 5% 页高、每行墨宽 <= 12% 页宽，且上方紧邻 >= 5 行纯白隔离带时，
     * 才跳过页码回到主版心底边；任何全宽画格/长台词均不满足此条件，绝不误切。
     */
    private fun skipFooterPageNumber(
        px: IntArray, ink: BooleanArray?, w: Int, h: Int, top: Int, bottom: Int, thr: Int,
        scanL: Int, scanW: Int
    ): Int {
        val maxNumH = maxOf(6, (h * 0.05f).toInt())
        val maxInkPerRow = maxOf(4, (w * 0.12f).toInt())
        val gapNeed = maxOf(5, (h * 0.015f).toInt())
        var y = bottom
        var numRows = 0
        while (y > top && numRows <= maxNumH) {
            val c = rowInkCount(px, ink, y * w + scanL, scanW, thr)
            if (c == 0) break
            if (c > maxInkPerRow) return 0
            numRows++
            y--
        }
        if (numRows == 0 || numRows > maxNumH) return 0
        var gap = 0
        while (y > top && gap < gapNeed && rowBlank(px, ink, y * w + scanL, scanW, thr)) {
            gap++
            y--
        }
        if (gap < gapNeed || y <= top) return 0
        return bottom - y
    }

    // ---------------- 线性光精确面积平均降采样 + 色阶 LUT ----------------

    private const val LIN_SCALE = 4095
    private val SRGB_TO_LIN = IntArray(256) { v ->
        val x = v / 255.0
        val lin = if (x <= 0.04045) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
        Math.round(lin * LIN_SCALE).toInt().coerceIn(0, LIN_SCALE)
    }
    private val LIN_TO_SRGB = IntArray(LIN_SCALE + 1) { v ->
        val x = v.toDouble() / LIN_SCALE
        val srgb = if (x <= 0.0031308) x * 12.92 else 1.055 * Math.pow(x, 1.0 / 2.4) - 0.055
        Math.round(srgb * 255.0).toInt().coerceIn(0, 255)
    }

    /**
     * 线性光精确面积平均降采样（Exact Area Averaging in Linear Light）。
     *
     * 解决「1.0×~2.5× 缩小网点摩尔纹」与「sRGB 空间平均导致网点发黑」两个根本画质问题：
     *  - 每个目标像素对其覆盖的源图矩形做完整面积加权积分，所有高频网点都被准确平均，彻底消除拍频；
     *  - 积分在 Gamma=2.4 线性光空间完成，50% 网点不会跌成暗灰块。
     *
     * @return 成功返回目标数组；参数不合法或非降采样（dst >= src）返回 null
     */
    fun downsampleAreaLinear(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int
    ): IntArray? {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 || src.size < srcW * srcH) return null
        if (dstW >= srcW && dstH >= srcH) return null

        val dst = IntArray(dstW * dstH)
        val scaleX = srcW.toDouble() / dstW
        val scaleY = srcH.toDouble() / dstH

        // 预计算每个目标列对应的源列区间及定点数权重（总和 = 1024）
        val xStarts = IntArray(dstW)
        val xEnds = IntArray(dstW)
        val xWeights = Array(dstW) { IntArray(0) }
        for (dx in 0 until dstW) {
            val sx0 = dx * scaleX
            val sx1 = (dx + 1) * scaleX
            val ix0 = Math.floor(sx0).toInt().coerceIn(0, srcW - 1)
            val ix1 = Math.ceil(sx1).toInt().coerceIn(ix0 + 1, srcW)
            xStarts[dx] = ix0
            xEnds[dx] = ix1
            val ws = IntArray(ix1 - ix0)
            var sum = 0
            for (ix in ix0 until ix1) {
                val cov = minOf(sx1, (ix + 1).toDouble()) - maxOf(sx0, ix.toDouble())
                val w = Math.round(cov / scaleX * 1024.0).toInt().coerceAtLeast(0)
                ws[ix - ix0] = w
                sum += w
            }
            if (sum > 0 && sum != 1024) ws[0] = (ws[0] + (1024 - sum)).coerceAtLeast(0)
            xWeights[dx] = ws
        }

        // 8 槽环形源行水平积分缓存：相邻目标行覆盖同一源行 iy 时直接复用，避免重复水平积分
        val slotY = IntArray(8) { -1 }
        val slotR = Array(8) { IntArray(dstW) }
        val slotG = Array(8) { IntArray(dstW) }
        val slotB = Array(8) { IntArray(dstW) }
        val accR = LongArray(dstW)
        val accG = LongArray(dstW)
        val accB = LongArray(dstW)

        for (dy in 0 until dstH) {
            val sy0 = dy * scaleY
            val sy1 = (dy + 1) * scaleY
            val iy0 = Math.floor(sy0).toInt().coerceIn(0, srcH - 1)
            val iy1 = Math.ceil(sy1).toInt().coerceIn(iy0 + 1, srcH)

            accR.fill(0L)
            accG.fill(0L)
            accB.fill(0L)
            var yWeightSum = 0L

            for (iy in iy0 until iy1) {
                val covY = minOf(sy1, (iy + 1).toDouble()) - maxOf(sy0, iy.toDouble())
                val wy = Math.round(covY / scaleY * 1024.0).toLong().coerceAtLeast(0L)
                if (wy == 0L) continue
                yWeightSum += wy

                val slot = iy and 7
                val rRow = slotR[slot]
                val gRow = slotG[slot]
                val bRow = slotB[slot]
                if (slotY[slot] != iy) {
                    slotY[slot] = iy
                    val srcOff = iy * srcW
                    for (dx in 0 until dstW) {
                        val ix0 = xStarts[dx]
                        val ix1 = xEnds[dx]
                        val ws = xWeights[dx]
                        var sr = 0
                        var sg = 0
                        var sb = 0
                        for (ix in ix0 until ix1) {
                            val wx = ws[ix - ix0]
                            val p = src[srcOff + ix]
                            sr += SRGB_TO_LIN[(p ushr 16) and 0xFF] * wx
                            sg += SRGB_TO_LIN[(p ushr 8) and 0xFF] * wx
                            sb += SRGB_TO_LIN[p and 0xFF] * wx
                        }
                        rRow[dx] = sr ushr 10
                        gRow[dx] = sg ushr 10
                        bRow[dx] = sb ushr 10
                    }
                }
                for (dx in 0 until dstW) {
                    accR[dx] += rRow[dx] * wy
                    accG[dx] += gRow[dx] * wy
                    accB[dx] += bRow[dx] * wy
                }
            }
            val norm = if (yWeightSum > 0L) yWeightSum else 1024L
            val dstOff = dy * dstW
            for (dx in 0 until dstW) {
                val lr = (accR[dx] / norm).toInt().coerceIn(0, LIN_SCALE)
                val lg = (accG[dx] / norm).toInt().coerceIn(0, LIN_SCALE)
                val lb = (accB[dx] / norm).toInt().coerceIn(0, LIN_SCALE)
                dst[dstOff + dx] = (0xFF shl 24) or
                    (LIN_TO_SRGB[lr] shl 16) or
                    (LIN_TO_SRGB[lg] shl 8) or
                    LIN_TO_SRGB[lb]
            }
        }
        return dst
    }

    /**
     * 墨水屏 256 级色阶 + S 曲线查找表：
     * 相比线性 `ColorMatrix` 会把亮灰网点直接截成纯白，S 曲线平滑地将纸白（>240）推纯、
     * 暗部（<30）压实，同时保留中间调网点层次。
     */
    fun toneLut(level: ContrastLevel): IntArray {
        if (level == ContrastLevel.OFF) return IntArray(256) { it }
        val (blackPt, whitePt, gamma) = when (level) {
            ContrastLevel.LIGHT -> Triple(8f, 248f, 1.05f)
            ContrastLevel.MEDIUM -> Triple(18f, 240f, 1.12f)
            ContrastLevel.STRONG -> Triple(28f, 232f, 1.20f)
            ContrastLevel.OFF -> Triple(0f, 255f, 1.0f)
        }
        val span = (whitePt - blackPt).coerceAtLeast(1f)
        return IntArray(256) { v ->
            val norm = ((v - blackPt) / span).coerceIn(0f, 1f)
            // 温和 S 曲线 + gamma 微调：3t^2 - 2t^3 与线性混合，避免中间调过度反差
            val s = norm * norm * (3f - 2f * norm)
            val blend = norm * 0.65f + s * 0.35f
            val curved = Math.pow(blend.toDouble(), gamma.toDouble())
            Math.round(curved * 255.0).toInt().coerceIn(0, 255)
        }
    }

    /** 原地应用 256 级色调 LUT（保留 alpha） */
    fun applyToneLut(px: IntArray, w: Int, h: Int, lut: IntArray) {
        if (w <= 0 || h <= 0 || px.size < w * h || lut.size < 256) return
        val n = w * h
        for (i in 0 until n) {
            val p = px[i]
            val r = lut[(p ushr 16) and 0xFF]
            val g = lut[(p ushr 8) and 0xFF]
            val b = lut[p and 0xFF]
            px[i] = (p and -0x1000000) or (r shl 16) or (g shl 8) or b
        }
    }

    // ---------------- 双页跨页识别与自动拆页 ----------------

    /** 横向双页跨页宽高比阈值：常见单页约 0.65~0.75，双页拼接约 1.3~1.5 */
    private const val SPREAD_MIN_RATIO = 1.15f

    /** 中缝安全重叠（2% 总宽），防止跨页中央文字/气泡边缘被一刀劈开 */
    private const val SPREAD_OVERLAP = 0.02f

    fun isDoubleSpread(w: Int, h: Int): Boolean =
        w > 0 && h > 0 && w.toFloat() / h >= SPREAD_MIN_RATIO

    /**
     * 计算双页图的半页裁剪矩形 `[l, t, r, b]`（右/下开区间）。
     *
     * @param secondHalf false = 第一半；true = 第二半
     * @param rtl true = 日漫右开（先右半后左半）；false = 普通左开（先左半后右半）
     */
    fun spreadHalfRect(w: Int, h: Int, secondHalf: Boolean, rtl: Boolean): IntArray {
        if (w <= 1 || h <= 0) return intArrayOf(0, 0, w.coerceAtLeast(0), h.coerceAtLeast(0))
        val mid = w / 2
        val overlap = (w * SPREAD_OVERLAP).toInt().coerceAtLeast(0)
        val takeRight = if (rtl) !secondHalf else secondHalf
        return if (takeRight) {
            intArrayOf((mid - overlap).coerceAtLeast(0), 0, w, h)
        } else {
            intArrayOf(0, 0, (mid + overlap).coerceAtMost(w), h)
        }
    }
}

package com.moyue.comic.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.max

/**
 * 页面位图后处理：自动裁白边 + 精确缩放到目标像素。
 *
 * 为什么必须「精确缩放到目标」而不是交给 ImageView 的 FIT_CENTER：
 * ImageView 在每帧绘制时用 Canvas 做一次双线性缩放，缩放倍率是任意小数
 * （512→479 这种），网点、速度线、细边框会被重采样成一半灰。先在后台线程
 * 用 `createScaledBitmap` 缩到**恰好**目标像素，绘制时就是 1:1 贴图。
 *
 * 代价是多一次 bitmap 拷贝（479×718 RGB_565 约 690KB，A7 上约 3~8ms）。
 */
object PageImage {

    /**
     * 白边检测用的缩略图宽度。
     *
     * 1.3.4 是 240，1.3.5 提到 360；2.0 起提到 480 并改用**最近邻步进采样**
     * （不再用双线性 createScaledBitmap），避免把 1~2px 灰尘平滑成大片墨斑导致去噪失效。
     */
    private const val SCAN_W = 480

    /**
     * 处理结果：位图 + 是否真的裁掉了白边（诊断面板要显示）+ 分页切点。
     *
     * [cuts] 是**最终位图**坐标里的段起始行（`[0, c1, …]`，末段隐含到页底）。
     * 只有一个元素即单段（整页装得下，或找不到安全切点）。
     *
     * [cropNote] 裁边诊断（1.4.0）：`off` / `manual` / `full-bleed` / `dust-stop` /
     * `guard` / `cropped L×T×R×B`（解码位图像素），给设置页诊断面板读。
     */
    data class Result(
        val bitmap: Bitmap?,
        val cropped: Boolean,
        val sharpenMs: Long = 0L,
        val cuts: IntArray = intArrayOf(0),
        val cropNote: String = "off",
        val isSpread: Boolean = false
    )

    /**
     * @param decoded 已按 [PixelMath.sampleSize] 降采样过的位图（可能被本函数回收）
     * @param boxW/boxH 图片可用区域的像素尺寸（已扣除工具栏）
     * @param crop 裁边档位；`OFF` 表示不裁
     * @param fitWidth true = 适应宽度（高度可超出 boxH，由 ImageView 支持上下拖动）
     * @param sharpen 锐化档位；只有真的降过采样时才执行，见 [PixelMath.shouldSharpen]
     * @param manual 手动框（整页比例，见 [CropConfig]）；非空跳过自动检测与留白
     * @param marginPct 留白百分比：每边保留检测白边宽的 p%，只作用于自动档
     */
    fun prepare(
        decoded: Bitmap?,
        boxW: Int,
        boxH: Int,
        crop: PixelMath.CropLevel,
        fitWidth: Boolean = false,
        sharpen: PixelMath.SharpenLevel = PixelMath.SharpenLevel.OFF,
        manual: FloatArray? = null,
        marginPct: Int = 0,
        hqScale: Boolean = true,
        contrast: PixelMath.ContrastLevel = PixelMath.ContrastLevel.OFF,
        splitSpread: Boolean = false,
        spreadSecond: Boolean = false,
        rtl: Boolean = false
    ): Result {
        var bmp = decoded
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return Result(null, false)
        }
        if (boxW <= 0 || boxH <= 0) return Result(bmp, false)

        // 双页自动拆页（先裁出对应半页，再走裁白边与线性光缩放到屏宽，6 寸屏看双页不缩成蚂蚁字）
        var isSpread = false
        if (splitSpread && manual == null && PixelMath.isDoubleSpread(bmp.width, bmp.height)) {
            val half = PixelMath.spreadHalfRect(bmp.width, bmp.height, spreadSecond, rtl)
            val hw = half[2] - half[0]
            val hh = half[3] - half[1]
            if (hw > 0 && hh > 0 && hw < bmp.width) {
                val cut = try {
                    Bitmap.createBitmap(bmp, half[0], half[1], hw, hh)
                } catch (e: Throwable) {
                    null
                }
                if (cut != null && cut !== bmp) {
                    recycleQuietly(bmp)
                    bmp = cut
                    isSpread = true
                }
            }
        }

        // 锐化判据要拿**裁边前**的宽度比：裁边后剩下的内容可能本来就接近屏幕尺寸，
        // 但整张图确实降过采样，笔画已经在成图时损失了。
        val srcW = bmp.width

        var cropped = false
        var cropNote = "off"
        if (manual != null) {
            // 手动框：用户明确意志优先，跳过自动检测与留白（方案 §6.4）。
            // 比例映射 O(1)，比自动档省掉 360×540 的检测扫描。
            cropNote = "manual"
            val px = CropConfig.fractionToPx(manual, bmp.width, bmp.height)
            if (px != null && (px[0] > 0 || px[1] > 0 || px[2] < bmp.width || px[3] < bmp.height)) {
                val cut = try {
                    Bitmap.createBitmap(bmp, px[0], px[1], px[2] - px[0], px[3] - px[1])
                } catch (e: Throwable) {
                    null
                }
                if (cut != null && cut !== bmp) {
                    recycleQuietly(bmp)
                    bmp = cut
                    cropped = true
                }
            }
        } else if (crop != PixelMath.CropLevel.OFF) {
            val reason = IntArray(1)
            var rect = detectContent(bmp, crop, reason)
            if (rect != null) {
                // 留白只外扩（单调安全）：在保护边叠加后的 rect 上按检测白边宽保留 p%
                if (marginPct > 0) {
                    val bands = CropConfig.marginBands(rect, bmp.width, bmp.height)
                    rect = CropConfig.applyMargin(rect, bands, marginPct, bmp.width, bmp.height)
                }
                if (rect[0] == 0 && rect[1] == 0 && rect[2] == bmp.width && rect[3] == bmp.height) {
                    cropNote = "full-bleed"    // 留白扩回整页，等于没裁
                } else {
                    val cut = try {
                        Bitmap.createBitmap(bmp, rect[0], rect[1], rect[2] - rect[0], rect[3] - rect[1])
                    } catch (e: Throwable) {
                        null
                    }
                    if (cut != null && cut !== bmp) {
                        recycleQuietly(bmp)
                        bmp = cut
                        cropped = true
                        cropNote = "cropped ${rect[0]}×${rect[1]}×${rect[2]}×${rect[3]}"
                    } else {
                        cropNote = "guard"
                    }
                }
            } else {
                cropNote = when (reason[0]) {
                    PixelMath.CROP_REASON_DUST -> "dust-stop"
                    PixelMath.CROP_REASON_FULL_BLEED -> "full-bleed"
                    PixelMath.CROP_REASON_GUARD -> "guard"
                    else -> "off"
                }
            }
        }

        val fit = if (fitWidth) {
            PixelMath.fitWidth(bmp.width, bmp.height, boxW)
        } else {
            PixelMath.fitSize(bmp.width, bmp.height, boxW, boxH)
        }

        // 已经等于目标尺寸就没必要再拷一次（翻到同尺寸页时能省一次分配）
        if (fit[0] != bmp.width || fit[1] != bmp.height) {
            val isDownscale = fit[0] < bmp.width || fit[1] < bmp.height
            var done = false
            if (hqScale && isDownscale && bmp.width.toLong() * bmp.height <= 16_000_000L) {
                val linearScaled = scaleDownAreaLinear(bmp, fit[0], fit[1])
                if (linearScaled != null && linearScaled !== bmp) {
                    recycleQuietly(bmp)
                    bmp = linearScaled
                    done = true
                }
            }
            if (!done) {
                // 回退：分步减半 + 双线性收尾（用于放大或超大图的内存安全兜底）
                bmp = halveTo(bmp, fit[0], fit[1])
                if (fit[0] != bmp.width || fit[1] != bmp.height) {
                    val scaled = try {
                        Bitmap.createScaledBitmap(bmp, fit[0], fit[1], true)
                    } catch (e: Throwable) {
                        null
                    }
                    if (scaled != null && scaled !== bmp) {
                        recycleQuietly(bmp)
                        bmp = scaled
                    }
                }
            }
        }

        // 适应宽度分页：只有真的溢出才扫像素找切点（一次 getPixels，A7 上几毫秒）
        var cuts = intArrayOf(0)
        if (fitWidth && bmp.height > boxH) {
            val chunked = fitChunks(bmp, boxH)
            bmp = chunked.first
            cuts = chunked.second
        }

        // 色阶曲线 + 锐化必须排在最后一步：作用在「已经是显示尺寸」的位图上，
        // 合并为单次 getPixels/setPixels 减少 JNI 拷贝，代价只跟屏幕像素数有关。
        val needSharpen = PixelMath.shouldSharpen(srcW, bmp.width, sharpen.amount)
        val needTone = contrast != PixelMath.ContrastLevel.OFF
        val sharpenMs = if (needSharpen || needTone) {
            applyPostProcess(
                bmp,
                if (needTone) contrast else PixelMath.ContrastLevel.OFF,
                if (needSharpen) sharpen.amount else 0f
            )
        } else {
            0L
        }
        return Result(bmp, cropped, sharpenMs, cuts, cropNote, isSpread)
    }

    /**
     * 适应宽度分页：算切点，必要时把整页缩到「最高的一段正好装进视口」。
     *
     * 缩放的判据是**段**而不是整页：有安全切点时各段本来就装得下（scale=1，
     * 全宽显示，笔画最大）；找不到切点的满版页 / 跨页跨格页才退化成整页缩小，
     * 观感等价于「整页」模式 —— 画面完整永远是第一位的。
     */
    private fun fitChunks(bmp: Bitmap, boxH: Int): Pair<Bitmap, IntArray> {
        val w = bmp.width
        val h = bmp.height
        if (h <= boxH || w <= 0) return bmp to intArrayOf(0)

        val px = try {
            IntArray(w * h)
        } catch (e: Throwable) {
            return bmp to intArrayOf(0)
        }
        try {
            bmp.getPixels(px, 0, w, 0, 0, w, h)
        } catch (e: Throwable) {
            return bmp to intArrayOf(0)
        }
        val threshold = PixelMath.paperThreshold(w, h, px)
        var cuts = PixelMath.pageCuts(w, h, px, boxH, threshold)

        val maxChunk = PixelMath.maxChunkHeight(cuts, h)
        val scale = PixelMath.chunkScale(maxChunk, boxH)
        if (scale >= 0.999f) return bmp to cuts

        val nw = max(1, (w * scale).toInt())
        val nh = max(1, (h * scale).toInt())
        val scaled = try {
            Bitmap.createScaledBitmap(bmp, nw, nh, true)
        } catch (e: Throwable) {
            null
        } ?: return bmp to cuts
        if (scaled === bmp) return bmp to cuts
        recycleQuietly(bmp)
        cuts = PixelMath.scaleCuts(cuts, scale, nh)
        return scaled to cuts
    }

    /**
     * 线性光精确面积平均缩小。内存不足或构造失败返回 null，由调用方安全回退。
     */
    private fun scaleDownAreaLinear(src: Bitmap, dstW: Int, dstH: Int): Bitmap? {
        val sw = src.width
        val sh = src.height
        if (sw <= 0 || sh <= 0 || dstW <= 0 || dstH <= 0) return null
        val srcPx = try {
            IntArray(sw * sh)
        } catch (e: Throwable) {
            return null
        }
        try {
            src.getPixels(srcPx, 0, sw, 0, 0, sw, sh)
        } catch (e: Throwable) {
            return null
        }
        val dstPx = PixelMath.downsampleAreaLinear(srcPx, sw, sh, dstW, dstH) ?: return null
        return try {
            Bitmap.createBitmap(dstPx, dstW, dstH, Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * 就地后处理（S 曲线色阶 LUT + 锐化），合并为单趟 getPixels/setPixels。
     * 若位图不可变（如某些特殊来源），尝试拷贝一份可变副本；失败则原样返回。
     */
    private fun applyPostProcess(
        bmp: Bitmap,
        contrast: PixelMath.ContrastLevel,
        sharpenAmount: Float
    ): Long {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3) return 0L
        val t0 = System.currentTimeMillis()
        val px = try {
            IntArray(w * h)
        } catch (e: Throwable) {
            return 0L
        }
        try {
            bmp.getPixels(px, 0, w, 0, 0, w, h)
        } catch (e: Throwable) {
            return 0L
        }
        if (contrast != PixelMath.ContrastLevel.OFF) {
            PixelMath.applyToneLut(px, w, h, PixelMath.toneLut(contrast))
        }
        if (sharpenAmount > 0f) {
            PixelMath.sharpen(px, w, h, sharpenAmount)
        }
        try {
            bmp.setPixels(px, 0, w, 0, 0, w, h)
        } catch (e: Throwable) {
            return 0L
        }
        return System.currentTimeMillis() - t0
    }

    /**
     * 连续减半，直到再减一次就会小于目标。
     *
     * 用 `filter = true`（双线性）而不是 false：减半时双线性正好等价于
     * 2×2 面积平均，噪声与网点都不会像最近邻那样丢点。
     */
    private fun halveTo(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val n = PixelMath.halvings(src.width, src.height, dstW, dstH)
        if (n <= 0) return src
        var cur = src
        repeat(n) {
            val w = (cur.width / 2).coerceAtLeast(1)
            val h = (cur.height / 2).coerceAtLeast(1)
            val next = try {
                Bitmap.createScaledBitmap(cur, w, h, true)
            } catch (e: Throwable) {
                null
            } ?: return cur
            if (next !== cur) recycleQuietly(cur)
            cur = next
        }
        return cur
    }

    /**
     * 在缩略图上找内容框，再映射回原图坐标。
     * 缩略图上误判 1px ≈ 原图 3~4px，用 margin 兜住，避免切掉贴边描边。
     * [reasonOut] 透传给 [PixelMath.contentRect] 贴退出原因标签（诊断用，不改判据）。
     */
    private fun detectContent(
        bmp: Bitmap,
        level: PixelMath.CropLevel,
        reasonOut: IntArray? = null
    ): IntArray? {
        val scale = if (bmp.width > SCAN_W) bmp.width.toFloat() / SCAN_W else 1f
        val tw = max(1, (bmp.width / scale).toInt())
        val th = max(1, (bmp.height / scale).toInt())

        val px = try {
            IntArray(tw * th)
        } catch (e: Throwable) {
            reasonOut?.set(0, PixelMath.CROP_REASON_GUARD)
            return null
        }

        // 用逐行近邻步进采样替代双线性 createScaledBitmap：
        //  1. 零整图内存峰值（仅一行缓冲）；
        //  2. 不把 1~2px 灰尘平滑成大片暗斑，使标准档 8 邻域去噪真正生效。
        val ok = try {
            val rowBuf = IntArray(bmp.width)
            for (ty in 0 until th) {
                val sy = (ty * scale).toInt().coerceIn(0, bmp.height - 1)
                bmp.getPixels(rowBuf, 0, bmp.width, 0, sy, bmp.width, 1)
                val outOff = ty * tw
                for (tx in 0 until tw) {
                    val sx = (tx * scale).toInt().coerceIn(0, bmp.width - 1)
                    px[outOff + tx] = rowBuf[sx]
                }
            }
            true
        } catch (e: Throwable) {
            false
        }
        if (!ok) {
            reasonOut?.set(0, PixelMath.CROP_REASON_GUARD)
            return null
        }

        val r = PixelMath.contentRect(tw, th, px, margin = 1, level = level, reasonOut = reasonOut)
            ?: return null

        val marginPx = max(2, (scale * 2).toInt())
        val left = ((r[0] * scale).toInt() - marginPx).coerceIn(0, bmp.width - 1)
        val top = ((r[1] * scale).toInt() - marginPx).coerceIn(0, bmp.height - 1)
        val right = ((r[2] * scale).toInt() + marginPx).coerceIn(left + 1, bmp.width)
        val bottom = ((r[3] * scale).toInt() + marginPx).coerceIn(top + 1, bmp.height)
        return intArrayOf(left, top, right, bottom)
    }

    /** 按目标框算解码选项（各 PageSource 共用，保证三种包走同一条画质链路） */
    fun sampleOptions(
        srcW: Int,
        srcH: Int,
        boxW: Int,
        boxH: Int,
        fitWidth: Boolean = false
    ): BitmapFactory.Options {
        val fit = if (fitWidth) PixelMath.fitWidth(srcW, srcH, boxW)
        else PixelMath.fitSize(srcW, srcH, boxW, boxH)
        return BitmapFactory.Options().apply {
            // 采样只认「不小于目标」；适应宽度模式下高度会超框，用 fit[1] 参与
            // 约束会让采样变粗，所以宽高都按实际目标算
            inSampleSize = PixelMath.sampleSize(srcW, srcH, fit[0], fit[1])
            // 1.3.6 起用 ARGB_8888：RGB_565 的灰度只有 32 级，先量化一次，
            // 再撞墨水屏驱动的 16 级灰就是二次量化 —— 中间调发脏、台阶明显。
            // 也让锐化有足够精度做加减（565 上做 unsharp 会断阶/溢出）。
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    }

    fun recycleQuietly(b: Bitmap?) {
        if (b == null || b.isRecycled) return
        try {
            b.recycle()
        } catch (e: Throwable) {
        }
    }
}

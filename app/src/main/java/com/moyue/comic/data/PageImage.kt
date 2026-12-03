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
     * 1.3.4 是 240：一张 1200 宽的扫描页缩到 240 后，1~2px 的细线会淡到接近纸白，
     * 再叠加「允许 1% 非白」，细线稿就被判成白边了。1.3.5 提到 360，并配合
     * [PixelMath.PAPER_LUMA] 的零容忍判白：宁可多花几毫秒，也不能把线稿扫没。
     * 360×540 的取像素数组约 0.8MB，A7 上多花的时间在解码总耗时里可以忽略。
     */
    private const val SCAN_W = 360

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
        val cropNote: String = "off"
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
        marginPct: Int = 0
    ): Result {
        var bmp = decoded
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return Result(null, false)
        }
        if (boxW <= 0 || boxH <= 0) return Result(bmp, false)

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
            // 大倍率降采样先分步减半：一次 4 倍双线性会让网点拍频糊成灰，
            // 每次只缩一半则采到全部像素，网点纹理能保住。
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

        // 适应宽度分页：只有真的溢出才扫像素找切点（一次 getPixels，A7 上几毫秒）
        var cuts = intArrayOf(0)
        if (fitWidth && bmp.height > boxH) {
            val chunked = fitChunks(bmp, boxH)
            bmp = chunked.first
            cuts = chunked.second
        }

        // 锐化必须排在最后一步：作用在「已经是显示尺寸」的位上，代价只跟屏幕
        // 像素数有关，跟原图多大无关
        val sharpenMs = if (PixelMath.shouldSharpen(srcW, bmp.width, sharpen.amount)) {
            applySharpen(bmp, sharpen.amount)
        } else {
            0L
        }
        return Result(bmp, cropped, sharpenMs, cuts, cropNote)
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
     * 就地锐化一张位图。失败（不可变位图、内存不够）就原样返回，绝不抛出去
     * —— 锐化是加分项，不能因为它让整页打不开。
     *
     * 整图取出 IntArray 而不是逐行 getPixels/setPixels：一次 JNI 拷贝比
     * 2200 次行级调用快得多，代价是 768×1100 约 3.4MB 的瞬时数组。
     */
    private fun applySharpen(bmp: Bitmap, amount: Float): Long {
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
        PixelMath.sharpen(px, w, h, amount)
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

        val thumb = try {
            if (tw == bmp.width && th == bmp.height) bmp
            else Bitmap.createScaledBitmap(bmp, tw, th, true)
        } catch (e: Throwable) {
            reasonOut?.set(0, PixelMath.CROP_REASON_GUARD)
            return null
        }

        val px = IntArray(tw * th)
        val ok = try {
            thumb.getPixels(px, 0, tw, 0, 0, tw, th)
            true
        } catch (e: Throwable) {
            false
        }
        if (thumb !== bmp) recycleQuietly(thumb)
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

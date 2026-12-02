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
 * 用 `createScaledBitmap` 缩到**恰好**目标尺寸，绘制时就是 1:1 贴图。
 *
 * 代价是多一次 bitmap 拷贝（479×718 RGB_565 约 690KB，A7 上约 3~8ms）。
 */
object PageImage {

    /** 白边检测用的缩略图宽度上限：越小越快，判断精度足够 */
    private const val SCAN_W = 240

    /** 处理结果：位图 + 是否真的裁掉了白边（诊断面板要显示） */
    data class Result(val bitmap: Bitmap?, val cropped: Boolean)

    /**
     * @param decoded 已按 [PixelMath.sampleSize] 降采样过的位图（可能被本函数回收）
     * @param boxW/boxH 图片可用区域的像素尺寸（已扣除工具栏）
     * @param crop 是否自动裁白边
     */
    fun prepare(decoded: Bitmap?, boxW: Int, boxH: Int, crop: Boolean): Result {
        var bmp = decoded
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return Result(null, false)
        }
        if (boxW <= 0 || boxH <= 0) return Result(bmp, false)

        var cropped = false
        if (crop) {
            val rect = detectContent(bmp)
            if (rect != null) {
                val cut = try {
                    Bitmap.createBitmap(bmp, rect[0], rect[1], rect[2] - rect[0], rect[3] - rect[1])
                } catch (e: Throwable) {
                    null
                }
                if (cut != null && cut !== bmp) {
                    recycleQuietly(bmp)
                    bmp = cut
                    cropped = true
                }
            }
        }

        // 已经等于目标尺寸就没必要再拷一次（翻到同尺寸页时能省一次分配）
        val fit = PixelMath.fitSize(bmp.width, bmp.height, boxW, boxH)
        if (fit[0] == bmp.width && fit[1] == bmp.height) return Result(bmp, cropped)

        val scaled = try {
            Bitmap.createScaledBitmap(bmp, fit[0], fit[1], true)
        } catch (e: Throwable) {
            null
        } ?: return Result(bmp, cropped)
        if (scaled !== bmp) recycleQuietly(bmp)
        return Result(scaled, cropped)
    }

    /**
     * 在缩略图上找内容框，再映射回原图坐标。
     * 缩略图上误判 1px ≈ 原图 4~5px，用 margin 兜住，避免切掉贴边描边。
     */
    private fun detectContent(bmp: Bitmap): IntArray? {
        val scale = if (bmp.width > SCAN_W) bmp.width.toFloat() / SCAN_W else 1f
        val tw = max(1, (bmp.width / scale).toInt())
        val th = max(1, (bmp.height / scale).toInt())

        val thumb = try {
            if (tw == bmp.width && th == bmp.height) bmp
            else Bitmap.createScaledBitmap(bmp, tw, th, true)
        } catch (e: Throwable) {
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
        if (!ok) return null

        val r = PixelMath.contentRect(tw, th, px, margin = 1) ?: return null

        val marginPx = max(2, (scale * 2).toInt())
        val left = ((r[0] * scale).toInt() - marginPx).coerceIn(0, bmp.width - 1)
        val top = ((r[1] * scale).toInt() - marginPx).coerceIn(0, bmp.height - 1)
        val right = ((r[2] * scale).toInt() + marginPx).coerceIn(left + 1, bmp.width)
        val bottom = ((r[3] * scale).toInt() + marginPx).coerceIn(top + 1, bmp.height)
        return intArrayOf(left, top, right, bottom)
    }

    /** 按目标框算解码选项（各 PageSource 共用，保证三种包走同一条画质链路） */
    fun sampleOptions(srcW: Int, srcH: Int, boxW: Int, boxH: Int): BitmapFactory.Options {
        val fit = PixelMath.fitSize(srcW, srcH, boxW, boxH)
        return BitmapFactory.Options().apply {
            inSampleSize = PixelMath.sampleSize(srcW, srcH, fit[0], fit[1])
            inPreferredConfig = Bitmap.Config.RGB_565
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

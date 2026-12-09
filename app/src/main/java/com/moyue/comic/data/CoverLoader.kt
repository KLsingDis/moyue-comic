package com.moyue.comic.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import com.moyue.comic.model.VirtualSeries
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 封面加载：取包内首页解码成缩略图并落盘缓存。
 *
 * 之所以自己解码而不是交给图片库：包内页面只能通过 [PageSource] 拿，
 * 而 PageSource 已经统一了 ZIP / RAR / PDF 三种来源，这里直接复用。
 */
object CoverLoader {

    private const val DIR = "covers"
    private const val MAX_CACHE_BYTES = 256L * 1024 * 1024

    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val inflight = ConcurrentHashMap<String, Boolean>()

    fun coverDir(ctx: Context): File =
        File(ctx.cacheDir, DIR).apply { if (!exists()) mkdirs() }

    fun coverFile(ctx: Context, seriesId: String): File = File(coverDir(ctx), "$seriesId.jpg")

    fun cacheBytes(ctx: Context): Long =
        (coverDir(ctx).listFiles() ?: emptyArray()).sumOf { it.length() }

    fun clear(ctx: Context) {
        (coverDir(ctx).listFiles() ?: emptyArray()).forEach {
            try { it.delete() } catch (e: Exception) { }
        }
    }

    /** 包被删除后移除对应封面，避免缓存目录里留下永远打不开的图 */
    fun remove(ctx: Context, seriesId: String) {
        try { coverFile(ctx.applicationContext, seriesId).delete() } catch (e: Exception) { }
    }

    /**
     * 异步取封面。回调在主线程；ctx 内部转 applicationContext，避免持有 Activity。
     * @param targetPx 目标宽度像素（高度按比例）
     */
    fun load(ctx: Context, series: VirtualSeries, targetPx: Int, cb: (Bitmap?) -> Unit) {
        val app = ctx.applicationContext
        val w = targetPx.coerceIn(64, 1024)

        // 命中磁盘缓存：仍然丢线程池解码。250px 的 jpg 解码本身不贵，
        // 但书架一次要绑 10+ 张卡，串在主线程就是可见的「先白一下再出图」。
        val cached = coverFile(app, series.seriesId)
        if (cached.exists() && cached.length() > 0) {
            if (inflight.putIfAbsent(series.seriesId, true) != null) return
            pool.execute {
                val bmp = decodeFile(cached, w)
                if (bmp == null) {
                    try { cached.delete() } catch (e: Exception) { }
                }
                inflight.remove(series.seriesId)
                main.post { cb(bmp) }
            }
            return
        }

        if (inflight.putIfAbsent(series.seriesId, true) != null) return

        pool.execute {
            var out: Bitmap? = null
            try {
                val file = SourceResolver.resolve(app, series.packagePath, series.sourceType)
                if (file != null) {
                    val names = series.entries.map { it.path }
                    val src = PageSources.open(file, series.format, names, PasswordStore.get(series.packageId))
                    try {
                        val raw = src.decode(0, w, (w * 3) / 2)
                        if (raw != null) {
                            out = scaleDown(raw, w)
                            saveJpeg(out, coverFile(app, series.seriesId))
                            prune(app, coverFile(app, series.seriesId))
                        }
                    } finally {
                        try { src.close() } catch (e: Exception) { }
                    }
                }
            } catch (e: Exception) {
                out = null
            } finally {
                inflight.remove(series.seriesId)
            }
            val result = out
            main.post { cb(result) }
        }
    }

    private fun decodeFile(f: File, targetW: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        val opt = BitmapFactory.Options().apply {
            inSampleSize = ZipPageSource.sampleSize(bounds.outWidth, bounds.outHeight, targetW, targetW)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(f.absolutePath, opt)
    }

    private fun scaleDown(src: Bitmap, targetW: Int): Bitmap {
        if (src.width <= targetW) return src
        val h = (src.height.toFloat() * targetW / src.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, targetW, h, true)
        if (scaled != src) {
            try { src.recycle() } catch (e: Exception) { }
        }
        return scaled
    }

    private fun saveJpeg(bmp: Bitmap, dst: File) {
        try {
            FileOutputStream(dst).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        } catch (e: Exception) {
            try { dst.delete() } catch (ignored: Exception) { }
        }
    }

    private fun prune(ctx: Context, keep: File) {
        var files = (coverDir(ctx).listFiles() ?: emptyArray()).filter { it != keep && it.isFile }
        var total = files.sumOf { it.length() } + keep.length()
        if (total <= MAX_CACHE_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }
}

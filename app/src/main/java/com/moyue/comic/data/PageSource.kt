package com.moyue.comic.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.moyue.comic.model.ErrKind
import java.io.File
import java.util.zip.ZipFile

/**
 * 统一页源抽象：ZIP/CBZ、RAR/CBR、PDF 三种包对上层暴露同一套接口。
 *
 * 设计要点：
 *  - 只有 [pageCount] / [pageName] / [decode] 三个能力，阅读器与封面加载器都不再关心包格式。
 *  - decode 只解码目标页，按目标尺寸下采样（RGB_565），保持 PRD 6.3「按需流式解码」。
 *  - 全部实现都不落地解压（RAR 也只在流内解当前条目）。
 */
interface PageSource : java.io.Closeable {
    val pageCount: Int
    fun pageName(index: Int): String
    fun decode(index: Int, reqW: Int, reqH: Int): Bitmap?

    /** 该包是否为固实压缩（跳页需顺序解压，用于提示与灰度判断） */
    val solid: Boolean get() = false

    /** 该包是否存在加密条目（需要密码才能解出图） */
    val encrypted: Boolean get() = false
}

object PageSources {

    /**
     * @param names 扫描阶段已排好序的条目路径；为空时由实现自行枚举
     * @param password RAR 密码（只在本次打开时用，不落盘）
     */
    fun open(
        file: File,
        format: String,
        names: List<String>? = null,
        password: String? = null
    ): PageSource = when (format) {
        "pdf" -> PdfPageSource(file)
        "cbr", "rar" -> RarPageSource(file, names, password)
        else -> ZipPageSource(file, names)
    }
}

// ---------------------------------------------------------------- ZIP / CBZ

class ZipPageSource(file: File, names: List<String>?) : PageSource {

    private val zip: ZipFile = try {
        ZipFile(file)
    } catch (e: Exception) {
        throw ArchiveException(ErrKind.DAMAGED, "zip open failed")
    }

    private val entries: List<String> = names?.takeIf { it.isNotEmpty() } ?: run {
        val out = ArrayList<String>()
        val en = zip.entries()
        while (en.hasMoreElements()) {
            val e = en.nextElement()
            if (!e.isDirectory && ArchiveEngine.extName(e.name) in ArchiveEngine.IMAGE_EXT) out.add(e.name)
        }
        out.sortWith(Comparator<String> { a, b -> ArchiveEngine.compareNatural(a, b) })
        out
    }

    override val pageCount: Int get() = entries.size

    override fun pageName(index: Int): String = entries.getOrNull(index) ?: ""

    override fun decode(index: Int, reqW: Int, reqH: Int): Bitmap? {
        val name = entries.getOrNull(index) ?: return null
        val e = try { zip.getEntry(name) } catch (ex: Exception) { null } ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (ex: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opt = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return try {
            zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, opt) }
        } catch (ex: Exception) {
            null
        }
    }

    override fun close() {
        try { zip.close() } catch (e: Exception) { }
    }

    companion object {
        fun sampleSize(w: Int, h: Int, reqW: Int, reqH: Int): Int {
            if (w <= 0 || h <= 0 || reqW <= 0 || reqH <= 0) return 1
            var s = 1
            while (w / (s * 2) >= reqW && h / (s * 2) >= reqH) s *= 2
            return s
        }
    }
}

// ---------------------------------------------------------------- RAR / CBR

class RarPageSource(file: File, names: List<String>?, password: String? = null) : PageSource {

    private val handle: RarEngine.Handle by lazy { RarEngine.open(file, password) }

    /** 无论名单来自扫描还是现场枚举，都统一走自然排序，保证 index 与识别结果一致 */
    private val entries: List<String> =
        (names?.takeIf { it.isNotEmpty() } ?: RarEngine.imageNames(file, password))
            .sortedWith(Comparator<String> { a, b -> ArchiveEngine.compareNatural(a, b) })

    override val pageCount: Int get() = entries.size

    override val solid: Boolean
        get() = try { handle.solid } catch (e: Exception) { false }

    override val encrypted: Boolean
        get() = try { handle.encrypted } catch (e: Exception) { false }

    override fun pageName(index: Int): String = entries.getOrNull(index) ?: ""

    /** junrar 的 Archive 不是线程安全的，连点翻页会并发解码 —— 这里串行化 */
    @Synchronized
    override fun decode(index: Int, reqW: Int, reqH: Int): Bitmap? =
        try {
            RarEngine.decode(handle, pageName(index), reqW, reqH)
        } catch (e: ArchiveException) {
            // 加密/损坏要让上层看到原因（能引导输入密码），不能一律吞成 null
            throw e
        } catch (e: Exception) {
            null
        }

    override fun close() {
        try { handle.closeAll() } catch (e: Exception) { }
    }
}

// ---------------------------------------------------------------- PDF

class PdfPageSource(private val file: File) : PageSource {

    private val pages: Int = try {
        // 用非空局部量，避免可空 var 在 try/finally 中失去智能转换
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val r = PdfRenderer(pfd)
        try {
            r.pageCount
        } finally {
            try { r.close() } catch (e: Exception) { }
            try { pfd.close() } catch (e: Exception) { }
        }
    } catch (e: Exception) {
        0
    }

    override val pageCount: Int get() = pages

    override fun pageName(index: Int): String = "pdf:$index"

    override fun decode(index: Int, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            try {
                val page = renderer.openPage(index)
                try {
                    // 按请求宽度渲染，避免超大位图；墨水屏用 RGB_565 足够
                    val w = if (reqW > 0) reqW else page.width * 2
                    val h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                } finally {
                    try { page.close() } catch (e: Exception) { }
                }
            } finally {
                try { renderer.close() } catch (e: Exception) { }
                try { pfd.close() } catch (e: Exception) { }
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun close() { }
}

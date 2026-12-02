package com.moyue.comic.data

import android.content.Context
import com.moyue.comic.model.ErrKind
import com.moyue.comic.model.VirtualSeries
import java.io.File

/**
 * 包中包（zip 里套 zip）按需解出到缓存。
 *
 * 为什么要解：本产品所有性能假设都建立在「可随机访问的本地文件」上（ZipFile 中央目录、
 * PdfRenderer 的 fd、RAR 条目 seek），内层包只有一条**解压流**，无法随机访问。
 * 所以想看里面那本书，必须先把内层包落成文件。
 *
 * 三条克制：
 *  1. **点开才解**，不预解——一个 2GB 的合集里可能塞着几十个包；
 *  2. 单包超过 [MAX_ENTRY_BYTES] 不解，明确提示「过大，请单独解压」，而不是 OOM；
 *  3. 缓存总量超 [MAX_CACHE_BYTES] 按最久未访问淘汰，绝不删当前正在用的那个。
 *
 * 缓存键 = sha1(外层包 packageId + 大小 + 修改时间 + 条目路径)：
 * 源包换了内容，键就变，不会读到上一次解出来的旧书。
 */
object SubArchiveCache {

    private const val CACHE_DIR = "sub_archive"
    private const val MAX_CACHE_BYTES = 512L * 1024 * 1024      // 512 MB
    private const val MAX_ENTRY_BYTES = 200L * 1024 * 1024      // 单条 200 MB

    fun cacheDir(ctx: Context): File =
        File(ctx.cacheDir, CACHE_DIR).apply { if (!exists()) mkdirs() }

    fun cacheBytes(ctx: Context): Long =
        (cacheDir(ctx).listFiles() ?: emptyArray()).sumOf { it.length() }

    fun clear(ctx: Context) {
        (cacheDir(ctx).listFiles() ?: emptyArray()).forEach {
            try { it.delete() } catch (e: Exception) { }
        }
    }

    /** 单条超过这个大小就不自动解（0 = 大小未知，放行，靠实际解出量兜底） */
    fun tooLarge(info: InnerArchiveInfo): Boolean =
        info.size > MAX_ENTRY_BYTES

    /**
     * 取出内层包对应的本地文件。
     *
     * @param outer 外层包（已物化的本地文件）
     * @param info 内层条目
     * @param password 外层包密码（RAR 需要）
     * @return 本地文件；解不出返回 null，调用方给 [ErrKind.DAMAGED]
     */
    fun materialize(
        ctx: Context,
        outer: File,
        outerPackageId: String,
        info: InnerArchiveInfo,
        password: String? = null
    ): File? {
        val dir = cacheDir(ctx)
        val ext = info.name.substringAfterLast('.', "bin").lowercase()
        val key = ArchiveEngine.sha1(
            "$outerPackageId|${outer.length()}|${outer.lastModified()}|${info.path}"
        ).take(20)
        val dst = File(dir, "$key.$ext")

        if (dst.exists() && dst.length() > 0) {
            dst.setLastModified(System.currentTimeMillis())   // 访问时间，供 LRU 淘汰
            return dst
        }

        val fmt = ArchiveEngine.ext(outer)
        val ok = ArchiveEngine.extractEntry(outer, fmt, info.path, dst, password)
        if (!ok) {
            try { dst.delete() } catch (e: Exception) { }
            return null
        }
        prune(ctx, keep = dst)
        return dst
    }

    /**
     * 把已解出的内层包包装成一个可直接阅读的 [VirtualSeries]。
     *
     * seriesId 里带上外层 packageId 与条目路径：同一个内层包从不同外层包进来，
     * 进度各自独立，不会串书。
     */
    fun toSeries(
        local: File,
        outerPackageId: String,
        info: InnerArchiveInfo,
        virtualSeriesOn: Boolean,
        threshold: String
    ): List<VirtualSeries> {
        val key = "$outerPackageId#${info.path}"
        val base = ArchiveEngine.openSeries(
            local, virtualSeriesOn, threshold,
            VirtualSeries.SOURCE_FILE, local.absolutePath
        )
        // 重写身份：内层包的 seriesId 必须能定位到「外层包里的这一条」
        val pkgId = ArchiveEngine.sha1(key).take(16)
        return base.map { s ->
            s.copy(
                seriesId = ArchiveEngine.sha1("$pkgId|${s.seriesId}").take(16),
                packageId = pkgId,
                title = if (base.size == 1) info.name.substringBeforeLast('.') else s.title,
                packagePath = local.absolutePath,
                sourceType = VirtualSeries.SOURCE_FILE
            )
        }
    }

    /** 总量超限时按最后访问时间从旧到新删，绝不删当前正在用的那个 */
    private fun prune(ctx: Context, keep: File) {
        val dir = cacheDir(ctx)
        var files = (dir.listFiles() ?: emptyArray()).filter {
            it != keep && it.isFile && !it.name.endsWith(".part")
        }
        var total = files.sumOf { it.length() } + keep.length()
        if (total <= MAX_CACHE_BYTES) return
        files = files.sortedBy { it.lastModified() }
        for (f in files) {
            if (total <= MAX_CACHE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }
}

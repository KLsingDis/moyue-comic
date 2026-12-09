package com.moyue.comic.data

import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.ErrKind
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

class ArchiveException(val kind: ErrKind, msg: String) : Exception(msg)

/**
 * 包内嵌套的压缩包条目（包中包）。
 *
 * @param size 解压后大小；RAR 头里拿不到时为 0（此时按「大小未知」处理，不拦）
 */
data class InnerArchiveInfo(val path: String, val size: Long) {
    val name: String get() = path.substringAfterLast('/')
}

/** 内存中的系列仓库：扫描时填充，页面跳转只传 seriesId */
object SeriesRepo {
    // 删除文件在 IO 线程清记录，书架/阅读器可能在主线程同时读，必须是并发安全的
    private val map = java.util.concurrent.ConcurrentHashMap<String, VirtualSeries>()
    fun put(s: VirtualSeries) { map[s.seriesId] = s }
    fun putAll(list: List<VirtualSeries>) { list.forEach { put(it) } }
    fun get(id: String): VirtualSeries? = map[id]
    fun all(): List<VirtualSeries> = map.values.toList()
    fun clear() = map.clear()
    fun removePackage(packageId: String) {
        map.entries.removeAll { it.value.packageId == packageId }
    }
}

object ArchiveEngine {
    val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic")
    private val ARCHIVE = setOf("cbz", "zip", "cbr", "rar", "7z", "cb7")
    private val PDF = setOf("pdf")

    /** 视为「包中包」的扩展名：条目名命中即说明这个包里还套着别的可读包 */
    private val INNER_ARCHIVE = ARCHIVE + PDF

    fun ext(f: File): String = f.name.substringAfterLast('.', "").lowercase()
    fun isArchive(f: File): Boolean = f.isFile && ext(f) in ARCHIVE
    fun isPdf(f: File): Boolean = f.isFile && ext(f) in PDF
    fun isReadable(f: File): Boolean = isArchive(f) || isPdf(f)

    /**
     * 包标识。sourceKey 用于 SAF（uri）与普通文件路径共存时仍能稳定区分；
     * 同一文件内容不变（size + mtime 一致）则 ID 稳定，进度不会丢。
     *
     * SAF 例外：导入缓存里的副本 mtime 是拷贝时间，混入会让同一文档每次算出不同 ID
     * （进度直接丢），而 uri 本身已唯一标识文档，所以 SAF 只按 uri 计算。
     */
    fun packageId(f: File, sourceType: String = VirtualSeries.SOURCE_FILE, sourceKey: String = ""): String {
        val key = if (sourceKey.isNotEmpty()) sourceKey else f.absolutePath
        if (sourceType == VirtualSeries.SOURCE_SAF) return safPackageId(key)
        return sha1(key + "|" + f.length() + "|" + f.lastModified()).take(16)
    }

    /** SAF 文档的稳定 ID（与 [packageId] 的 SAF 分支必须一致） */
    fun safPackageId(uri: String): String = sha1(uri).take(16)

    /** 扫描普通目录，返回全部虚拟系列（同时写入 SeriesRepo） */
    fun scan(
        root: File,
        virtualSeriesOn: Boolean,
        threshold: String,
        sourceType: String = VirtualSeries.SOURCE_FILE,
        excluded: Set<String> = emptySet()
    ): List<VirtualSeries> {
        val out = ArrayList<VirtualSeries>()
        if (!root.exists() || !root.canRead()) return out
        val files = ArrayList<File>()
        collect(root, files, 0, excluded)
        for (f in files) {
            try {
                out.addAll(openSeries(f, virtualSeriesOn, threshold, sourceType, f.absolutePath))
            } catch (e: Exception) {
                // 单个坏包不阻断整次扫描
            }
        }
        SeriesRepo.putAll(out)
        return out
    }

    private fun collect(
        dir: File,
        out: MutableList<File>,
        depth: Int,
        excluded: Set<String>
    ) {
        if (depth > 6) return
        val list = dir.listFiles() ?: return
        for (f in list) {
            // 与 SAF 对齐：点开头目录/文件不参与扫描（浏览页仍然可见、可进入）
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                // 被排除的目录整棵子树不进入，包不会被打开
                if (f.absolutePath in excluded) continue
                collect(f, out, depth + 1, excluded)
            }
            // 分卷的后续卷（.r00 / part2.rar）不单独入库，由主卷一并处理
            else if (isReadable(f) && !RarVolumes.isVolumePart(f)) out.add(f)
        }
    }

    /** 按格式枚举包内图片条目（已自然排序），RAR、7Z 与 ZIP 在这里就统一了 */
    fun listImageNames(f: File, format: String, password: String? = null): List<String> {
        val names = when (format) {
            "cbr", "rar" -> RarEngine.imageNames(f, password)
            "7z", "cb7" -> SevenZPageSource.readImageNames(f, password)
            "pdf" -> emptyList()
            else -> zipImageNames(f)
        }
        val out = ArrayList(names)
        out.sortWith(Comparator<String> { a, b -> compareNatural(a, b) })
        return out
    }

    private fun zipImageNames(f: File): List<String> {
        val names = ArrayList<String>()
        try {
            ZipFile(f).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (!e.isDirectory && extName(e.name) in IMAGE_EXT) names.add(e.name)
                }
            }
        } catch (e: Exception) {
            throw ArchiveException(ErrKind.DAMAGED, "zip open failed")
        }
        if (names.isEmpty()) throw ArchiveException(ErrKind.DAMAGED, "no images")
        return names
    }

    /**
     * 包里是否还套着别的可读包（包中包）。
     *
     * 只做一次目录/条目表遍历，不解压任何内容：ZIP 读中央目录，RAR 读头部。
     * PDF 结构上没有「条目」概念，恒为 false。
     */
    fun hasInnerArchives(f: File, format: String = ext(f)): Boolean = try {
        when (format) {
            "cbr", "rar" -> RarEngine.allNames(f).any { extName(it) in INNER_ARCHIVE }
            "7z", "cb7" -> SevenZPageSource.innerArchives(f, null, INNER_ARCHIVE).isNotEmpty()
            "pdf" -> false
            else -> ZipFile(f).use { zf ->
                val en = zf.entries()
                var found = false
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (!e.isDirectory && extName(e.name) in INNER_ARCHIVE) {
                        found = true
                        break
                    }
                }
                found
            }
        }
    } catch (e: Exception) {
        false
    }

    /**
     * 路由判定：这个包是不是「单本」——是的话点开就直接进阅读器。
     *
     * 只有拆出来**恰好一本、而且这本不声称同包还有别的作品、页数有效**时才算单本。
     * 其余情况（多作品、包中包剩下的空壳、坏包）都由调用方送去「包内作品」网格。
     */
    fun directReadTarget(series: List<VirtualSeries>): VirtualSeries? =
        series.singleOrNull()?.takeIf { it.workCount <= 1 && it.pageCount > 0 }

    /**
     * 包里嵌套的可读包条目（包中包），自然排序；`size` 是解压后大小（未知时 0）。
     *
     * 只看条目表，不解压任何内容：ZIP 读中央目录，RAR 读头部，PDF 恒为空。
     */
    fun innerArchives(
        f: File,
        format: String = ext(f),
        password: String? = null
    ): List<InnerArchiveInfo> {
        val out = when (format) {
            "cbr", "rar" -> try {
                val h = RarEngine.open(f, password)
                try {
                    h.names.mapNotNull { n ->
                        if (extName(n) !in INNER_ARCHIVE) null
                        else InnerArchiveInfo(n, h.headerSize(n))
                    }
                } finally {
                    h.closeAll()
                }
            } catch (e: Exception) {
                emptyList()
            }
            "7z", "cb7" -> SevenZPageSource.innerArchives(f, password, INNER_ARCHIVE)
            "pdf" -> emptyList()
            else -> try {
                ZipFile(f).use { zf ->
                    val list = ArrayList<InnerArchiveInfo>()
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (!e.isDirectory && extName(e.name) in INNER_ARCHIVE) {
                            list.add(InnerArchiveInfo(e.name, e.size))
                        }
                    }
                    list
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
        val sorted = out.toMutableList()
        sorted.sortWith(Comparator<InnerArchiveInfo> { a, b -> compareNatural(a.path, b.path) })
        return sorted
    }

    /**
     * 把一个内层包条目解到 [dst]（先写 .part 再改名，避免半截文件被当成完整缓存）。
     *
     * @return 成功与否；调用方负责判断大小上限与失败提示
     */
    fun extractEntry(
        src: File,
        format: String,
        entryPath: String,
        dst: File,
        password: String? = null
    ): Boolean {
        val tmp = File(dst.absolutePath + ".part")
        try {
            val opened = when (format) {
                "cbr", "rar" -> {
                    val h = try {
                        RarEngine.open(src, password)
                    } catch (e: Exception) {
                        return false
                    }
                    try {
                        h.openStream(entryPath)?.use { input ->
                            FileOutputStream(tmp).use { input.copyTo(it, 128 * 1024) }
                        } ?: return false
                    } finally {
                        h.closeAll()
                    }
                    true
                }
                "7z", "cb7" -> SevenZPageSource.extractEntry(src, entryPath, tmp, password)
                else -> {
                    val zf = try {
                        ZipFile(src)
                    } catch (e: Exception) {
                        return false
                    }
                    try {
                        val e = zf.getEntry(entryPath) ?: return false
                        zf.getInputStream(e).use { input ->
                            FileOutputStream(tmp).use { input.copyTo(it, 128 * 1024) }
                        }
                    } finally {
                        try { zf.close() } catch (e: Exception) { }
                    }
                    true
                }
            }
            if (!opened || tmp.length() <= 0) {
                try { tmp.delete() } catch (e: Exception) { }
                return false
            }
            if (!tmp.renameTo(dst)) {
                try { tmp.delete() } catch (e: Exception) { }
                return false
            }
            return true
        } catch (e: Exception) {
            try { tmp.delete() } catch (ignored: Exception) { }
            return false
        }
    }

    /**
     * 打开一个物理包 → 一个或多个虚拟系列。
     * RAR/CBR 与 ZIP/CBZ 走完全相同的识别规则（P1/P2/P3 + 防误拆），只是条目来源不同。
     */
    fun openSeries(
        f: File,
        virtualSeriesOn: Boolean,
        threshold: String,
        sourceType: String = VirtualSeries.SOURCE_FILE,
        sourceKey: String = ""
    ): List<VirtualSeries> {
        val fmt = ext(f)
        val pkgId = packageId(f, sourceType, sourceKey)

        // PDF：单作品单条目，页数由渲染器提供
        if (fmt == "pdf") {
            val pages = PdfPageSource(f).pageCount
            if (pages <= 0) throw ArchiveException(ErrKind.DAMAGED, "pdf unreadable")
            val entry = ArchiveEntry(f.name, f.name, false, pages, 0)
            return listOf(
                VirtualSeries(
                    seriesId = sha1(pkgId + "|pdf").take(16),
                    title = f.nameWithoutExtension,
                    packagePath = sourceKey.ifEmpty { f.absolutePath },
                    packageId = pkgId,
                    innerRoot = "",
                    splitMode = SplitMode.P3,
                    splitReason = "single_pdf",
                    workCount = 1,
                    entries = listOf(entry),
                    coverEntryPath = entry.path,
                    format = "pdf",
                    sourceType = sourceType
                )
            )
        }

        // RAR 分卷由 RarEngine 逐卷打开并合并条目（拼接方案已废弃，实测会丢后续卷的页）
        val names = listImageNames(f, fmt, PasswordStore.get(pkgId))
        if (names.isEmpty()) throw ArchiveException(ErrKind.DAMAGED, "no images")

        return split(f, pkgId, names, virtualSeriesOn, threshold, fmt, sourceType, sourceKey)
    }

    /** P1 顶层子目录 → P2 文件名前缀 → P3 单作品；不足阈值的小目录并入「其他」防丢页 */
    private fun split(
        f: File,
        pkgId: String,
        names: List<String>,
        virtualSeriesOn: Boolean,
        threshold: String,
        fmt: String,
        sourceType: String,
        sourceKey: String
    ): List<VirtualSeries> {
        if (!virtualSeriesOn) {
            return listOf(buildSeries(f, pkgId, names, "", SplitMode.P3, "disabled", 1, fmt, sourceType, sourceKey))
        }

        val minGroup = when (threshold) {
            "low" -> 2
            "high" -> 5
            else -> 3
        }

        // P1：顶层子目录法
        val dirGroups = LinkedHashMap<String, MutableList<String>>()
        for (n in names) {
            if (n.contains('/')) {
                val top = n.substringBefore('/')
                dirGroups.getOrPut(top) { ArrayList() }.add(n)
            }
        }
        if (dirGroups.size >= 2 && dirGroups.values.count { it.size >= minGroup } >= 2) {
            val list = ArrayList<VirtualSeries>()
            val leftovers = ArrayList<String>()
            for ((dir, items) in dirGroups) {
                if (items.size < minGroup) {
                    leftovers.addAll(items)
                    continue
                }
                list.add(buildSeries(f, pkgId, items, "$dir/", SplitMode.P1, "top_dir",
                    dirGroups.size, fmt, sourceType, sourceKey))
            }
            if (leftovers.isNotEmpty()) {
                leftovers.sortWith(Comparator<String> { a, b -> compareNatural(a, b) })
                list.add(buildSeries(f, pkgId, leftovers, "", SplitMode.P1, "top_dir_leftover",
                    dirGroups.size, fmt, sourceType, sourceKey))
            }
            if (list.isNotEmpty()) return list
        }

        // P2：文件名前缀法
        val prefixGroups = LinkedHashMap<String, MutableList<String>>()
        for (n in names) {
            val key = prefixKey(n.substringAfterLast('/'))
            prefixGroups.getOrPut(key) { ArrayList() }.add(n)
        }
        if (prefixGroups.size >= 2 && prefixGroups.values.count { it.size >= minGroup } >= 2) {
            val list = ArrayList<VirtualSeries>()
            val leftovers = ArrayList<String>()
            for ((key, items) in prefixGroups) {
                if (items.size < minGroup) {
                    leftovers.addAll(items)
                    continue
                }
                // 前缀即作品名：不传的话各作品会一起叫「压缩包文件名」，且 seriesId 相同 → 进度互相覆盖
                list.add(buildSeries(f, pkgId, items, "", SplitMode.P2, "name_prefix",
                    prefixGroups.size, fmt, sourceType, sourceKey, key))
            }
            // 不够阈值的前缀组并进「其他」，宁可难看也不能丢页
            if (list.isNotEmpty()) {
                if (leftovers.isNotEmpty()) {
                    leftovers.sortWith(Comparator<String> { a, b -> compareNatural(a, b) })
                    list.add(buildSeries(f, pkgId, leftovers, "", SplitMode.P2, "name_prefix_leftover",
                        prefixGroups.size, fmt, sourceType, sourceKey, "其他"))
                }
                return list
            }
        }

        // P3：单作品
        return listOf(buildSeries(f, pkgId, names, "", SplitMode.P3, "single", 1, fmt, sourceType, sourceKey))
    }

    private fun buildSeries(
        f: File,
        pkgId: String,
        items: List<String>,
        innerRoot: String,
        mode: SplitMode,
        reason: String,
        workCount: Int,
        fmt: String,
        sourceType: String,
        sourceKey: String,
        titleOverride: String? = null
    ): VirtualSeries {
        val entries = items.mapIndexed { i, n -> ArchiveEntry(n, n.substringAfterLast('/'), false, 1, i) }
        val title = titleOverride?.takeIf { it.isNotBlank() }
            ?: if (innerRoot.isNotEmpty()) innerRoot.trimEnd('/').substringAfterLast('/')
            else f.nameWithoutExtension
        // title 参与哈希：同包内不同作品必须得到不同 seriesId，否则进度会互相覆盖
        val sid = sha1(pkgId + "|" + innerRoot + "|" + title).take(16)
        return VirtualSeries(
            seriesId = sid,
            title = title.ifBlank { f.nameWithoutExtension },
            packagePath = sourceKey.ifEmpty { f.absolutePath },
            packageId = pkgId,
            innerRoot = innerRoot,
            splitMode = mode,
            splitReason = reason,
            workCount = workCount,
            entries = entries,
            coverEntryPath = entries.firstOrNull()?.path,
            format = when (fmt) {
                "cbr", "rar" -> "cbr"
                "7z", "cb7" -> "7z"
                else -> "zip"
            },
            sourceType = sourceType
        )
    }

    // ---------- 工具 ----------

    fun extName(n: String): String = n.substringAfterLast('.', "").lowercase()

    /**
     * 文件名 → 作品前缀（P2 的分组键）。
     *
     * 关键：只剥**末尾**的页码，不能"从第一个数字往后全砍"。
     * 后者会把 `1_001.jpg / 2_001.jpg` 的卷号一起砍掉，四卷合集塌成一本；
     * 只剥末尾页码则可得到 `1 / 2 / 3 / 4`，正好是卷号。
     * 纯页码文件名（001.jpg）剥完为空 → 归入「其他」，不会被误拆。
     */
    fun prefixKey(base: String): String {
        val noExt = base.substringBeforeLast('.')
        val withoutPage = noExt.replace(Regex("[0-9]+$"), "")
        val k = withoutPage.trim().trim('-', '_', ' ').trim()
        return k.ifBlank { "其他" }
    }

    fun compareNatural(a: String, b: String): Int {
        val ta = tok(a)
        val tb = tok(b)
        var i = 0
        while (i < ta.size && i < tb.size) {
            val x = ta[i]
            val y = tb[i]
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y, true)
            if (c != 0) return c
            i++
        }
        return ta.size - tb.size
    }

    private fun tok(s: String): List<String> =
        Regex("[0-9]+|[^0-9]+").findAll(s).map { it.value }.toList()

    fun sha1(s: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val d = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }
}

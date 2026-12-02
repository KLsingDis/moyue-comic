package com.moyue.comic.data

import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.ErrKind
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

class ArchiveException(val kind: ErrKind, msg: String) : Exception(msg)

/** 内存中的系列仓库：扫描时填充，页面跳转只传 seriesId */
object SeriesRepo {
    private val map = HashMap<String, VirtualSeries>()
    fun put(s: VirtualSeries) { map[s.seriesId] = s }
    fun putAll(list: List<VirtualSeries>) { list.forEach { put(it) } }
    fun get(id: String): VirtualSeries? = map[id]
    fun all(): List<VirtualSeries> = map.values.toList()
    fun clear() = map.clear()
}

object ArchiveEngine {
    val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic")
    private val ARCHIVE = setOf("cbz", "zip", "cbr", "rar")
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
        sourceType: String = VirtualSeries.SOURCE_FILE
    ): List<VirtualSeries> {
        val out = ArrayList<VirtualSeries>()
        if (!root.exists() || !root.canRead()) return out
        val files = ArrayList<File>()
        collect(root, files, 0)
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

    private fun collect(dir: File, out: MutableList<File>, depth: Int) {
        if (depth > 6) return
        val list = dir.listFiles() ?: return
        for (f in list) {
            if (f.isDirectory) collect(f, out, depth + 1)
            // 分卷的后续卷（.r00 / part2.rar）不单独入库，由主卷一并处理
            else if (isReadable(f) && !RarVolumes.isVolumePart(f)) out.add(f)
        }
    }

    /** 按格式枚举包内图片条目（已自然排序），RAR 与 ZIP 在这里就统一了 */
    fun listImageNames(f: File, format: String): List<String> {
        val names = when (format) {
            "cbr", "rar" -> RarEngine.imageNames(f)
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
     * 点一个包时该「进包内文件树」还是「直接开读」。
     *
     * 默认直接开读 —— 单行本占绝大多数，多跳一层文件树只是多一次点击。
     * 只有下面两种「包里确实不止一本」的情形才值得先进树：
     *  1. 包中包（里面还有 zip/rar/pdf，得让用户选具体哪一本）；
     *  2. [openSeries] 拆出多个虚拟系列（合集）；
     *  3. 扫描阶段已标记 `workCount > 1`（同包多作品）。
     *
     * @param known 扫描阶段已算好的系列列表（可省一次开包）；null 时现场解析
     */
    fun needsTreeEntry(
        f: File,
        known: List<VirtualSeries>? = null,
        virtualSeriesOn: Boolean = true,
        threshold: String = "medium"
    ): Boolean {
        if (!isArchive(f)) return false   // PDF 单条目，一定直读
        if (known != null) {
            if (known.size > 1) return true
            if ((known.firstOrNull()?.workCount ?: 1) > 1) return true
            return hasInnerArchives(f)
        }
        val series = try {
            openSeries(f, virtualSeriesOn, threshold)
        } catch (e: Exception) {
            emptyList<VirtualSeries>()
        }
        if (series.size > 1) return true
        if ((series.firstOrNull()?.workCount ?: 1) > 1) return true
        return hasInnerArchives(f)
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
        val names = listImageNames(f, fmt)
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

        val minGroup = if (threshold == "low") 2 else 3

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
            format = if (fmt == "cbr" || fmt == "rar") "cbr" else "zip",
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

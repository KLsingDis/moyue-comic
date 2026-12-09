package com.moyue.comic.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import java.io.File
import java.io.FileOutputStream

/** SAF 树里的一个节点 */
data class SafNode(
    val name: String,
    val isDir: Boolean,
    val uri: Uri,
    val size: Long,
    val lastModified: Long,
    val relPath: String
)

/** SAF 文档删除结果：区分「没写权限」和「真删失败」，好给用户不同提示 */
enum class DeleteResult { OK, NO_PERMISSION, FAILED }

/**
 * SAF（单目录授权）支持。
 *
 * 第一性问题：SAF 只给「流」，而本产品全部性能假设建立在「随机访问」上
 * （ZipFile 中央目录、PdfRenderer 的 fd、RAR 条目 seek 都需要可 seek 的 File）。
 * 因此这里不做「流式读包」这种会毁掉跳页体验的妥协，而是走行业通行的
 * **导入缓存**：首次打开把包复制到应用私有缓存，之后索引/解码/封面全部走本地文件。
 *
 * - 缓存键 = sha1(uri|size|mtime)，源文件变化自动失效，不会读到旧内容。
 * - 缓存有总量上限，超出按最久未访问淘汰；设置页可手动清空。
 */
object SafScanner {

    private const val CACHE_DIR = "saf_import"
    private const val MAX_CACHE_BYTES = 3L * 1024 * 1024 * 1024     // 3 GB
    private const val MAX_SINGLE_BYTES = 2L * 1024 * 1024 * 1024    // 单包 2 GB

    fun isSafRoot(root: String): Boolean = root.startsWith("content://")

    fun cacheDir(ctx: Context): File =
        File(ctx.cacheDir, CACHE_DIR).apply { if (!exists()) mkdirs() }

    fun cacheBytes(ctx: Context): Long {
        val dir = cacheDir(ctx)
        return (dir.listFiles() ?: emptyArray()).sumOf { it.length() }
    }

    fun clearCache(ctx: Context) {
        (cacheDir(ctx).listFiles() ?: emptyArray()).forEach {
            try { it.delete() } catch (e: Exception) { }
        }
    }

    // ---------------- 树遍历 ----------------

    fun treeRoot(ctx: Context, treeUri: String): DocumentFile? = try {
        DocumentFile.fromTreeUri(ctx, Uri.parse(treeUri))
    } catch (e: Exception) {
        null
    }

    fun dirOf(ctx: Context, treeUri: String, relPath: String): DocumentFile? {
        var d = treeRoot(ctx, treeUri) ?: return null
        if (relPath.isBlank()) return d
        for (seg in relPath.split('/')) {
            if (seg.isBlank()) continue
            val child = try { d.findFile(seg) } catch (e: Exception) { null } ?: return null
            if (!child.isDirectory) return null
            d = child
        }
        return d
    }

    /** 列出一个 SAF 目录的子项：目录在前，同类按自然序 */
    fun listChildren(ctx: Context, treeUri: String, relPath: String): List<SafNode> {
        val dir = dirOf(ctx, treeUri, relPath) ?: return emptyList()
        val children = try { dir.listFiles() } catch (e: Exception) { emptyArray() }

        val dirs = ArrayList<SafNode>()
        val files = ArrayList<SafNode>()
        for (c in children) {
            val name = c.name ?: continue
            if (name.startsWith(".")) continue
            val node = SafNode(
                name = name,
                isDir = c.isDirectory,
                uri = c.uri,
                size = if (c.isDirectory) 0L else c.length(),
                lastModified = c.lastModified(),
                relPath = if (relPath.isBlank()) name else "$relPath/$name"
            )
            if (c.isDirectory) dirs.add(node) else files.add(node)
        }
        dirs.sortWith(Comparator { a, b -> ArchiveEngine.compareNatural(a.name, b.name) })
        files.sortWith(Comparator { a, b -> ArchiveEngine.compareNatural(a.name, b.name) })
        return dirs + files
    }

    /** 递归收集 SAF 树里所有可读的包/PDF（只读元数据，不复制） */
    fun walkReadable(
        ctx: Context,
        treeUri: String,
        maxDepth: Int = 6,
        excluded: Set<String> = emptySet()
    ): List<SafNode> {
        val root = treeRoot(ctx, treeUri) ?: return emptyList()
        val out = ArrayList<SafNode>()
        walk(root, "", 0, maxDepth, out, excluded)
        return out
    }

    private fun walk(
        dir: DocumentFile, relPath: String,
        depth: Int, maxDepth: Int, out: MutableList<SafNode>,
        excluded: Set<String>
    ) {
        if (depth > maxDepth) return
        val children = try { dir.listFiles() } catch (e: Exception) { emptyArray() }
        for (c in children) {
            val name = c.name ?: continue
            if (name.startsWith(".")) continue
            val childRel = if (relPath.isBlank()) name else "$relPath/$name"
            if (c.isDirectory) {
                if (c.uri.toString() in excluded) continue
                walk(c, childRel, depth + 1, maxDepth, out, excluded)
            } else if (isReadableName(name)) {
                out.add(
                    SafNode(
                        name = name,
                        isDir = false,
                        uri = c.uri,
                        size = c.length(),
                        lastModified = c.lastModified(),
                        relPath = childRel
                    )
                )
            }
        }
    }

    fun isReadableName(name: String): Boolean {
        if (RarVolumes.isVolumePartName(name)) return false
        val e = name.substringAfterLast('.', "").lowercase()
        return e in setOf("cbz", "zip", "cbr", "rar", "7z", "cb7", "pdf")
    }

    // ---------------- 物化（导入缓存） ----------------

    fun materialize(ctx: Context, node: SafNode): File? =
        copyToCache(ctx, node.uri, node.name, node.size, node.lastModified)

    fun materializeUri(ctx: Context, docUri: String): File? {
        val uri = try { Uri.parse(docUri) } catch (e: Exception) { return null }
        val df = try { DocumentFile.fromSingleUri(ctx, uri) } catch (e: Exception) { null }
        val name = df?.name ?: docUri.substringAfterLast('/')
        val size = try { df?.length() ?: 0L } catch (e: Exception) { 0L }
        val mtime = try { df?.lastModified() ?: 0L } catch (e: Exception) { 0L }
        return copyToCache(ctx, uri, name, size, mtime)
    }

    private fun copyToCache(ctx: Context, uri: Uri, name: String, size: Long, mtime: Long): File? {
        if (size > MAX_SINGLE_BYTES) return null
        val dir = cacheDir(ctx)
        val ext = name.substringAfterLast('.', "bin").lowercase()
        val key = ArchiveEngine.sha1("$uri|$size|$mtime").take(20)
        val dst = File(dir, "$key.$ext")

        if (dst.exists() && dst.length() > 0) {
            dst.setLastModified(System.currentTimeMillis())   // 访问时间，供 LRU 淘汰
            return dst
        }

        val tmp = File(dir, "$key.part")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, 128 * 1024)
                }
            } ?: return null
            if (tmp.length() <= 0) {
                tmp.delete()
                return null
            }
            if (!tmp.renameTo(dst)) {
                tmp.delete()
                return null
            }
            prune(ctx, keep = dst)
            return dst
        } catch (e: Exception) {
            try { tmp.delete() } catch (ignored: Exception) { }
            return null
        }
    }

    /** 总量超限时按最后访问时间从旧到新删，绝不删当前正在用的那个 */
    private fun prune(ctx: Context, keep: File) {
        val dir = cacheDir(ctx)
        var files = (dir.listFiles() ?: emptyArray()).filter { it != keep && it.isFile }
        var total = files.sumOf { it.length() } + keep.length()
        if (total <= MAX_CACHE_BYTES) return
        files = files.sortedBy { it.lastModified() }
        for (f in files) {
            if (total <= MAX_CACHE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    /**
     * 扫描整个已授权目录 → 虚拟系列。
     *
     * @param lazy true 时走 [scanLazy]（只读元数据出占位卡）。默认 false 保留「一次到位」的老行为，
     *             两者用设置里的「按需导入」开关切换。
     */
    fun scan(
        ctx: Context,
        treeUri: String,
        virtualSeriesOn: Boolean,
        threshold: String,
        lazy: Boolean = false,
        excluded: Set<String> = emptySet()
    ): List<VirtualSeries> {
        if (lazy) return scanLazy(ctx, treeUri, excluded)

        val out = ArrayList<VirtualSeries>()
        for (node in walkReadable(ctx, treeUri, excluded = excluded)) {
            val local = materialize(ctx, node) ?: continue
            try {
                out.addAll(
                    ArchiveEngine.openSeries(
                        local, virtualSeriesOn, threshold,
                        VirtualSeries.SOURCE_SAF, node.uri.toString()
                    )
                )
            } catch (e: Exception) {
                // 单个坏包不影响整次扫描
            }
        }
        SeriesRepo.putAll(out)
        return out
    }

    /**
     * 按需导入：首扫只遍历目录、读元数据，**一个字节都不拷贝**。
     *
     * 时间成本从「与库里总量成正比」降到「与包数量成正比」——对几十 GB 的囤积库是数量级差别。
     * 已经导入过索引过的包从 [SafIndexer] 的内存缓存取，回书架不会退回占位。
     */
    fun scanLazy(
        ctx: Context,
        treeUri: String,
        excluded: Set<String> = emptySet()
    ): List<VirtualSeries> {
        val out = ArrayList<VirtualSeries>()
        for (node in walkReadable(ctx, treeUri, excluded = excluded)) {
            val pid = ArchiveEngine.safPackageId(node.uri.toString())
            val hit = SafIndexer.cached(pid)
            if (hit != null) out.addAll(hit) else out.add(placeholder(node, pid))
        }
        SeriesRepo.putAll(out)
        return out
    }

    /** 占位卡：标题/格式来自文件名，其余留空，等点开时再补 */
    private fun placeholder(node: SafNode, pid: String): VirtualSeries {
        val ext = node.name.substringAfterLast('.', "").lowercase()
        val fmt = when (ext) {
            "cbr", "rar" -> "cbr"
            "pdf" -> "pdf"
            else -> "zip"
        }
        return VirtualSeries(
            seriesId = "saf:$pid",
            title = node.name.substringBeforeLast('.').ifBlank { node.name },
            packagePath = node.uri.toString(),
            packageId = pid,
            innerRoot = "",
            splitMode = SplitMode.P3,
            splitReason = "saf_pending",
            workCount = 1,
            entries = emptyList(),
            coverEntryPath = null,
            format = fmt,
            sourceType = VirtualSeries.SOURCE_SAF,
            indexed = false
        )
    }

    // ---------------- 删除 ----------------

    /** 取文档的显示名（确认框里给用户看的是文件名，不是一串 uri） */
    fun displayName(ctx: Context, docUri: String): String? = try {
        DocumentFile.fromSingleUri(ctx, Uri.parse(docUri))?.name
    } catch (e: Exception) {
        null
    }

    /**
     * 从授权目录里真正删除一个文档，并顺带清掉它的导入缓存。
     *
     * 删除前先按 uri+size+mtime 算好缓存键：文档删掉后元数据就查不到了，顺序反过来会漏删。
     * 只拿到读权限（老版本授权）时系统抛 SecurityException，返回 [DeleteResult.NO_PERMISSION]，
     * 由调用方提示用户重新授权目录（重新授权会把写权限一起带上）。
     */
    fun deleteDocument(ctx: Context, docUri: String): DeleteResult {
        val uri = try {
            Uri.parse(docUri)
        } catch (e: Exception) {
            return DeleteResult.FAILED
        }
        val cacheKey = try {
            val df = DocumentFile.fromSingleUri(ctx, uri)
            ArchiveEngine.sha1("$uri|${df?.length() ?: 0L}|${df?.lastModified() ?: 0L}").take(20)
        } catch (e: Exception) {
            null
        }
        val result = try {
            if (DocumentsContract.deleteDocument(ctx.contentResolver, uri)) DeleteResult.OK
            else DeleteResult.FAILED
        } catch (e: SecurityException) {
            DeleteResult.NO_PERMISSION
        } catch (e: Exception) {
            DeleteResult.FAILED
        }
        if (result == DeleteResult.OK && cacheKey != null) {
            (cacheDir(ctx).listFiles() ?: emptyArray())
                .filter { it.name.startsWith("$cacheKey.") }
                .forEach { try { it.delete() } catch (e: Exception) { } }
        }
        return result
    }
}

/**
 * 包路径 → 可随机访问的本地文件。
 * 普通路径直接用；SAF uri 先查/写导入缓存。所有需要打开包的地方都从这里走。
 *
 * 这里不再做分卷拼合：拼接方案已废弃（会丢后续卷的页），分卷由 [RarEngine] 逐卷打开。
 * SAF 下只物化了首卷，兄弟卷不在缓存里，[RarEngine.open] 会明确报 MULTIVOLUME 而不是静默少页。
 */
object SourceResolver {

    fun resolve(ctx: Context, packagePath: String, sourceType: String): File? {
        val raw = if (sourceType == VirtualSeries.SOURCE_SAF || packagePath.startsWith("content://")) {
            SafScanner.materializeUri(ctx, packagePath)
        } else {
            val f = File(packagePath)
            if (f.exists()) f else null
        } ?: return null

        return raw
    }
}

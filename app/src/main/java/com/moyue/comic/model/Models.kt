package com.moyue.comic.model

/** 识别规则命中类型 */
enum class SplitMode(val code: String) {
    P1("p1"),   // 顶层子目录法
    P2("p2"),   // 文件名前缀法
    P3("p3")    // 单作品
}

/** 包内一个可读条目（图片 = 1 页；PDF 条目 pageCount 为总页数） */
data class ArchiveEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val pageCount: Int,
    val order: Int
)

/**
 * 虚拟系列：从一个物理包内按结构识别出的逻辑作品，不落盘、不改原包。
 * entries 已按自然序排好，index 即阅读页序号。
 */
data class VirtualSeries(
    val seriesId: String,
    val title: String,
    val packagePath: String,
    val packageId: String,
    val innerRoot: String,
    val splitMode: SplitMode,
    val splitReason: String,
    val workCount: Int,
    val entries: List<ArchiveEntry>,
    val coverEntryPath: String?,
    val format: String,
    /** 来源类型：file = 普通文件路径；saf = SAF document uri（packagePath 存 uri） */
    val sourceType: String = SOURCE_FILE,
    /**
     * 是否已完成索引。
     * SAF 按需导入时，书架先出「占位卡」（entries 为空、indexed=false），
     * 用户点开才真正导入并索引。普通目录扫描出来的结果恒为 true。
     */
    val indexed: Boolean = true
) {
    val pageCount: Int
        get() = if (format == "pdf") (entries.firstOrNull()?.pageCount ?: 0) else entries.size
    val isSaf: Boolean get() = sourceType == SOURCE_SAF
    val isSolidFormat: Boolean get() = format == "cbr" || format == "rar"

    companion object {
        const val SOURCE_FILE = "file"
        const val SOURCE_SAF = "saf"
    }
}

/** 错误分类，对应错误页各分支 */
enum class ErrKind {
    DAMAGED,
    ENCRYPTED,
    SOLID,
    UNSUPPORTED,
    /** 分卷压缩包：需要从主卷打开，或 RAR5 分卷需先合并 */
    MULTIVOLUME
}

/** 作品级进度（统一进度表的作品视图） */
data class WorkProgress(
    val pageIndex: Int,
    val totalPages: Int,
    val updatedAt: Long,
    /**
     * 「适应宽度」分页下的段号（0 基，1.3.8）。
     * 旧记录没有这个字段，默认 0 = 从页首开始；整页模式恒 0。
     */
    val segIndex: Int = 0
) {
    val ratio: Float
        get() = if (totalPages <= 0) 0f else (pageIndex.toFloat() / totalPages).coerceIn(0f, 1f)
    val hasProgress: Boolean get() = pageIndex > 0
}

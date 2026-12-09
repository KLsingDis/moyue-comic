package com.moyue.comic.data

import com.moyue.comic.model.VirtualSeries
import com.moyue.comic.model.WorkProgress

/**
 * 书架过滤、状态分类与排序的纯 JVM 逻辑（无 Android Context 依赖，便于单测）。
 */
object ShelfFilterSort {

    fun isFinished(p: WorkProgress?): Boolean =
        p != null && p.totalPages > 0 && p.pageIndex >= p.totalPages

    fun isReading(p: WorkProgress?): Boolean =
        p != null && p.hasProgress && !isFinished(p)

    fun isUnread(p: WorkProgress?): Boolean =
        p == null || !p.hasProgress

    fun apply(
        list: List<VirtualSeries>,
        hidden: Set<String>,
        pinned: Set<String>,
        filter: String,
        sort: String,
        query: String,
        progressLookup: (VirtualSeries) -> WorkProgress?
    ): List<VirtualSeries> {
        val q = query.trim().lowercase()
        val out = list.filter { s ->
            if (s.packageId in hidden) return@filter false
            if (q.isNotEmpty()) {
                val titleHit = s.title.lowercase().contains(q)
                val fileHit = s.packagePath.substringAfterLast('/').lowercase().contains(q)
                if (!titleHit && !fileHit) return@filter false
            }
            when (filter) {
                Prefs.FILTER_READING -> isReading(progressLookup(s))
                Prefs.FILTER_UNREAD -> isUnread(progressLookup(s))
                Prefs.FILTER_FINISHED -> isFinished(progressLookup(s))
                else -> true
            }
        }
        return out.sortedWith(Comparator { a, b ->
            val pa = pinned.contains("${a.packageId}:${a.seriesId}")
            val pb = pinned.contains("${b.packageId}:${b.seriesId}")
            if (pa != pb) return@Comparator if (pa) -1 else 1
            if (sort == Prefs.SORT_RECENT) {
                val ta = progressLookup(a)?.updatedAt ?: 0L
                val tb = progressLookup(b)?.updatedAt ?: 0L
                if (ta != tb) return@Comparator if (tb > ta) 1 else -1
            }
            ArchiveEngine.compareNatural(a.title, b.title)
        })
    }
}

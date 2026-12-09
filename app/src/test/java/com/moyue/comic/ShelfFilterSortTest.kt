package com.moyue.comic

import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ShelfFilterSort
import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import com.moyue.comic.model.WorkProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfFilterSortTest {

    private fun series(
        id: String,
        title: String,
        path: String = "/sdcard/comic/$title.cbz",
        pkgId: String = "pkg_$id"
    ) = VirtualSeries(
        seriesId = id,
        title = title,
        packagePath = path,
        packageId = pkgId,
        innerRoot = "",
        splitMode = SplitMode.P3,
        splitReason = "single",
        workCount = 1,
        entries = listOf(ArchiveEntry("001.jpg", "001.jpg", false, 1, 0)),
        coverEntryPath = "001.jpg",
        format = "zip"
    )

    @Test
    fun statusPredicates_areMutuallyExclusiveAndComplete() {
        val unreadNull: WorkProgress? = null
        val unreadZero = WorkProgress(0, 10, 100L)
        val reading = WorkProgress(5, 10, 200L)
        val finished = WorkProgress(10, 10, 300L)

        assertTrue(ShelfFilterSort.isUnread(unreadNull))
        assertTrue(ShelfFilterSort.isUnread(unreadZero))
        assertFalse(ShelfFilterSort.isReading(unreadZero))
        assertFalse(ShelfFilterSort.isFinished(unreadZero))

        assertTrue(ShelfFilterSort.isReading(reading))
        assertFalse(ShelfFilterSort.isUnread(reading))
        assertFalse(ShelfFilterSort.isFinished(reading))

        assertTrue(ShelfFilterSort.isFinished(finished))
        assertFalse(ShelfFilterSort.isReading(finished))
        assertFalse(ShelfFilterSort.isUnread(finished))
    }

    @Test
    fun apply_filtersByHiddenQueryAndStatus() {
        val a = series("a", "第2卷", "/sdcard/comic/vol2.cbz")
        val b = series("b", "第10卷", "/sdcard/comic/kakao_extra.cbz")
        val c = series("c", "隐藏作品", "/sdcard/comic/hidden.cbz", pkgId = "pkg_hidden")
        val d = series("d", "已完结", "/sdcard/comic/done.cbz")

        val progress = mapOf(
            "a" to WorkProgress(3, 20, 100L),
            "d" to WorkProgress(20, 20, 500L)
        )

        val reading = ShelfFilterSort.apply(
            listOf(a, b, c, d),
            hidden = setOf("pkg_hidden"),
            pinned = emptySet(),
            filter = Prefs.FILTER_READING,
            sort = Prefs.SORT_TITLE,
            query = "",
            progressLookup = { progress[it.seriesId] }
        )
        assertEquals(listOf("a"), reading.map { it.seriesId })

        val unread = ShelfFilterSort.apply(
            listOf(a, b, c, d),
            hidden = setOf("pkg_hidden"),
            pinned = emptySet(),
            filter = Prefs.FILTER_UNREAD,
            sort = Prefs.SORT_TITLE,
            query = "",
            progressLookup = { progress[it.seriesId] }
        )
        assertEquals(listOf("b"), unread.map { it.seriesId })

        val finished = ShelfFilterSort.apply(
            listOf(a, b, c, d),
            hidden = setOf("pkg_hidden"),
            pinned = emptySet(),
            filter = Prefs.FILTER_FINISHED,
            sort = Prefs.SORT_TITLE,
            query = "",
            progressLookup = { progress[it.seriesId] }
        )
        assertEquals(listOf("d"), finished.map { it.seriesId })

        // 按文件名匹配（忽略大小写）
        val searchByFile = ShelfFilterSort.apply(
            listOf(a, b, c, d),
            hidden = setOf("pkg_hidden"),
            pinned = emptySet(),
            filter = Prefs.FILTER_ALL,
            sort = Prefs.SORT_TITLE,
            query = "KAKAO",
            progressLookup = { progress[it.seriesId] }
        )
        assertEquals(listOf("b"), searchByFile.map { it.seriesId })
    }

    @Test
    fun apply_sortsByPinnedThenRecentOrNaturalTitle() {
        val v2 = series("v2", "第2卷")
        val v10 = series("v10", "第10卷")
        val v1 = series("v1", "第1卷")
        val pinned = setOf("${v10.packageId}:${v10.seriesId}")
        val progress = mapOf(
            "v1" to WorkProgress(1, 10, 100L),
            "v2" to WorkProgress(5, 10, 900L)
        )

        val byTitle = ShelfFilterSort.apply(
            listOf(v10, v2, v1),
            hidden = emptySet(),
            pinned = pinned,
            filter = Prefs.FILTER_ALL,
            sort = Prefs.SORT_TITLE,
            query = "",
            progressLookup = { progress[it.seriesId] }
        )
        assertEquals(listOf("v10", "v1", "v2"), byTitle.map { it.seriesId })

        val byRecent = ShelfFilterSort.apply(
            listOf(v1, v10, v2),
            hidden = emptySet(),
            pinned = pinned,
            filter = Prefs.FILTER_ALL,
            sort = Prefs.SORT_RECENT,
            query = "",
            progressLookup = { progress[it.seriesId] }
        )
        // v10 置顶排第一；其余按 updatedAt 降序：v2(900) > v1(100)
        assertEquals(listOf("v10", "v2", "v1"), byRecent.map { it.seriesId })
    }
}

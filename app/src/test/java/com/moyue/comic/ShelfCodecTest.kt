package com.moyue.comic

import com.moyue.comic.data.ShelfCodec
import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架快照编解码（冷启动缓存）纯 JVM 逻辑。
 *
 * 这里钉死的是「什么都能存回来、坏了不能把书架画错」：
 * 路径/标题里的制表符、换行、百分号、分号、逗号、中文都必须原样往返；
 * 坏表头 / 版本不认识 / 签名不一致一律返回 null 让调用方重扫；
 * 单行截断只丢那一行，不影响其余作品。
 */
class ShelfCodecTest {

    private fun entry(path: String, pageCount: Int = 1, order: Int = 0) =
        ArchiveEntry(path, path.substringAfterLast('/'), false, pageCount, order)

    private fun series(
        id: String,
        title: String = "Vol $id",
        pkg: String = "pkg$id",
        entries: List<ArchiveEntry> = listOf(entry("$id/1.jpg"), entry("$id/2.jpg")),
        mode: SplitMode = SplitMode.P1,
        format: String = "zip",
        sourceType: String = VirtualSeries.SOURCE_FILE,
        indexed: Boolean = true
    ) = VirtualSeries(
        seriesId = id,
        title = title,
        packagePath = "/storage/emulated/0/Comics/$title.cbz",
        packageId = pkg,
        innerRoot = "卷 $id/",
        splitMode = mode,
        splitReason = "top_dir",
        workCount = 3,
        entries = entries,
        coverEntryPath = entries.firstOrNull()?.path,
        format = format,
        sourceType = sourceType,
        indexed = indexed
    )

    @Test
    fun roundTrip_keepsEveryFieldAndEscapesAwkwardChars() {
        val nastyPath = "第 1 卷/a,b;c%d#e&f\tg\nh (copy).jpg"
        val s = VirtualSeries(
            seriesId = "abc123",
            title = "Vol\t1\n100% #2 & 漫画",
            packagePath = "/sdcard/我的 漫画/a b#1%2.cbz",
            packageId = "pkg9",
            innerRoot = "第 1 卷/",
            splitMode = SplitMode.P2,
            splitReason = "name_prefix",
            workCount = 2,
            entries = listOf(
                entry(nastyPath, order = 0),
                entry("第 1 卷/002.jpg", order = 1)
            ),
            coverEntryPath = nastyPath,
            format = "cbr",
            sourceType = VirtualSeries.SOURCE_SAF,
            indexed = false
        )
        val text = ShelfCodec.encode("root|x|true|saf", listOf(s))
        // 表头签名和字段不能出现原始换行/制表符
        assertEquals(2, text.trimEnd('\n').split('\n').size)

        val back = ShelfCodec.decode(text, "root|x|true|saf")
        assertNotNull(back)
        assertEquals(listOf(s), back)
        // 派生字段 name 也要对得上，阅读器靠它取扩展名
        assertEquals(nastyPath.substringAfterLast('/'), back!![0].entries[0].name)
    }

    @Test
    fun roundTrip_emptyShelfIsNotNull() {
        val text = ShelfCodec.encode("sig", emptyList())
        assertEquals(emptyList<VirtualSeries>(), ShelfCodec.decode(text, "sig"))
    }

    @Test
    fun decode_badHeaderReturnsNull() {
        assertNull(ShelfCodec.decode(""))
        assertNull(ShelfCodec.decode("not-a-shelf\t1\tsig\n"))
        assertNull(ShelfCodec.decode("moyue-shelf\t999\tsig\n"))
        assertNull(ShelfCodec.decode("moyue-shelf\tx\tsig\n"))
        // 只有魔数没有版本
        assertNull(ShelfCodec.decode("moyue-shelf\n"))
    }

    @Test
    fun decode_sigMismatchReturnsNull() {
        val text = ShelfCodec.encode("old|sig", listOf(series("a")))
        assertNull(ShelfCodec.decode(text, "new|sig"))
        // 不传期望签名时仍可解出（设置页/调试用）
        assertEquals(1, ShelfCodec.decode(text)?.size)
    }

    @Test
    fun decode_truncatedLineIsSkipped() {
        val text = ShelfCodec.encode("sig", listOf(series("a"), series("b")))
        // 表头 + 第一条完整 + 第二行只开头几个字符，模拟写盘中途被杀
        val header = text.substringBefore('\n')
        val firstLine = text.substringAfter('\n').substringBefore('\n')
        val cut = "$header\n$firstLine\nmoyu"
        val back = ShelfCodec.decode(cut, "sig")
        assertNotNull(back)
        assertEquals(1, back!!.size)
        assertEquals("a", back[0].seriesId)
    }

    @Test
    fun decode_unknownSplitModeFallsBackToSingle() {
        val text = ShelfCodec.encode("sig", listOf(series("a", mode = SplitMode.P1)))
        assertTrue(text.contains("\tp1\t"))
        val patched = text.replace("\tp1\t", "\tp9\t")
        val back = ShelfCodec.decode(patched, "sig")
        assertNotNull(back)
        assertEquals(SplitMode.P3, back!![0].splitMode)
    }

    @Test
    fun decode_pdfPageCountAndPlaceholderSurvive() {
        val pdf = series(
            "p",
            entries = listOf(entry("book.pdf", pageCount = 321, order = 0)),
            mode = SplitMode.P3,
            format = "pdf",
            sourceType = VirtualSeries.SOURCE_SAF,
            indexed = false
        )
        val back = ShelfCodec.decode(ShelfCodec.encode("sig", listOf(pdf)), "sig")
        assertEquals(321, back!![0].entries[0].pageCount)
        assertEquals(321, back[0].pageCount)
        assertEquals(false, back[0].indexed)
        assertEquals(VirtualSeries.SOURCE_SAF, back[0].sourceType)
    }
}

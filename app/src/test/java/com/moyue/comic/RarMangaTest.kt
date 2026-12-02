package com.moyue.comic

import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.RarEngine
import com.moyue.comic.data.RarVolumes
import com.moyue.comic.model.SplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 端到端验证「漫画 CBR / 分卷 RAR」这条链路。
 *
 * 样本是 `tools/make_rar4.py` 手写生成的 RAR4（存储模式）：
 *  - `单卷漫画.cbr`   12 页，页名 p1..p12（不补零，用来验自然排序）
 *  - `旧式分卷.rar` + `.r00`：第 1 页跨两卷切开，其余 7 页在卷二
 *  - `数字分卷.000.rar` + `.001.rar`：同上，但用 WinRAR 的数字命名
 *
 * 官方 junrar 样本全是 txt/pdf，覆盖不到「图片过滤 / 页序 / 封面」，
 * 这一组补的正是从「扫描 → 识别 → 条目 → 封面」的产品级路径。
 */
class RarMangaTest {

    private fun sample(rel: String): File {
        val url = javaClass.getResource("/rar/manga/$rel") ?: throw IllegalStateException("样本缺失: $rel")
        return File(url.toURI())
    }

    /** 单卷 CBR：能拆出一个作品，页序按自然排序（不是字典序 p1,p10,p11,p2…） */
    @Test
    fun singleCbr_endToEnd() {
        val series = ArchiveEngine.openSeries(sample("单卷漫画.cbr"), false, "normal")
        assertEquals(1, series.size)

        val s = series[0]
        assertEquals(12, s.entries.size)
        assertEquals(SplitMode.P3, s.splitMode)
        assertEquals("cbr", s.format)
        assertTrue("封面条目必须指向包内真实路径", !s.coverEntryPath.isNullOrBlank())

        val expected = (1..12).map { "p$it.png" }
        assertEquals("页序必须是自然序", expected, s.entries.map { it.path })
    }

    /** 旧式分卷 .rar + .r00：8 页分布在两卷，必须全部出现 */
    @Test
    fun oldStyleSplit_mergesPagesFromBothVolumes() {
        val series = ArchiveEngine.openSeries(sample("旧式分卷.rar"), false, "normal")
        assertEquals(1, series.size)
        assertEquals("卷一 1 页 + 卷二 7 页", 8, series[0].entries.size)
        assertEquals((1..8).map { "p$it.png" }, series[0].entries.map { it.path })
    }

    /** 数字分卷 .000.rar + .001.rar：同样要合并 */
    @Test
    fun numberStyleSplit_mergesPagesFromBothVolumes() {
        val series = ArchiveEngine.openSeries(sample("数字分卷.000.rar"), false, "normal")
        assertEquals(8, series[0].entries.size)
    }

    /**
     * 从后续卷（.r00）打开，RarEngine 也会自己找回首卷读整包。
     * 扫描阶段 .r00 本来就不入库，这条保的是「用户通过其他入口点进后续卷」时不至于只读半本。
     */
    @Test
    fun openingSecondVolume_stillReadsWholePackage() {
        assertEquals(8, RarEngine.imageNames(sample("旧式分卷.r00")).size)
    }

    /** 跨卷的那一页必须能完整解出（前半在第 1 卷、后半在第 2 卷） */
    @Test
    fun crossVolumePage_extractsFully() {
        val h = RarEngine.open(sample("旧式分卷.rar"))
        try {
            val holder = h.holderOf("p1.png") ?: throw IllegalStateException("p1.png 不在条目表里")
            val bo = ByteArrayOutputStream()
            holder.archive.extractFile(holder.header, bo)
            val bytes = bo.toByteArray()

            assertEquals("跨卷页必须解出完整长度", holder.header.unpSize, bytes.size.toLong())
            assertEquals("PNG 签名", 0x89.toByte(), bytes[0])
        } finally {
            h.closeAll()
        }
    }

    /** 分卷组识别：三组样本各自的卷数 */
    @Test
    fun volumesOf_findsEveryPart() {
        assertEquals(1, RarVolumes.volumesOf(sample("单卷漫画.cbr")).size)
        assertEquals(2, RarVolumes.volumesOf(sample("旧式分卷.rar")).size)
        assertEquals(2, RarVolumes.volumesOf(sample("数字分卷.000.rar")).size)
    }

    /** 分卷的后续卷不能单独入库，否则书架会出现一堆残缺包 */
    @Test
    fun laterVolumes_areNotIndexedSeparately() {
        assertTrue(RarVolumes.isVolumePart(sample("旧式分卷.r00")))
        assertTrue(RarVolumes.isVolumePart(sample("数字分卷.001.rar")))
        assertTrue(!RarVolumes.isVolumePart(sample("旧式分卷.rar")))
        assertTrue(!RarVolumes.isVolumePart(sample("数字分卷.000.rar")))
        assertTrue(!RarVolumes.isVolumePart(sample("单卷漫画.cbr")))
    }
}

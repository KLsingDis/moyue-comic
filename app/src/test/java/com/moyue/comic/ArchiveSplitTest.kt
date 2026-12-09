package com.moyue.comic

import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.model.SplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * U1 虚拟系列识别（多作品合集）用构造包验证。
 *
 * 真实样本都是单行本，全落 P3，覆盖不到 P1/P2/阈值/中文名，所以这里造包补齐。
 * 造的是"结构"，不是"内容"：只验证识别规则与页序，不假装测过真实漫画解码。
 */
class ArchiveSplitTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeZip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val f = File(tmp.root, name)
        ZipOutputStream(f.outputStream().buffered()).use { zos ->
            entries.forEach { (path, bytes) ->
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return f
    }

    private fun img(n: Int) = ByteArray(64) { n.toByte() }

    private fun pages(dir: String, count: Int): List<Pair<String, ByteArray>> =
        (1..count).map {
            val name = if (dir.isEmpty()) "%03d.jpg".format(it) else "$dir%03d.jpg".format(it)
            name to img(it)
        }

    private fun pagesFlat(names: List<String>): List<Pair<String, ByteArray>> =
        names.map { it to img(it.length) }

    @Test
    fun p1_topDirs_splitIntoWorks() {
        val f = makeZip(
            "作者合集.zip",
            pages("作品A/", 4) + pages("作品B/", 5) + pages("作品C/", 3)
        )
        val series = ArchiveEngine.openSeries(f, true, "normal")

        assertEquals("三个顶层目录应拆成三个作品", 3, series.size)
        assertEquals(setOf("作品A", "作品B", "作品C"), series.map { it.title }.toSet())
        assertTrue("必须命中 P1", series.all { it.splitMode == SplitMode.P1 })
        assertTrue("必须记为 top_dir", series.all { it.splitReason == "top_dir" })
        assertEquals(listOf(3, 4, 5), series.map { it.entries.size }.sorted())
        // 每个作品页序独立从 1 开始，且不做跨作品混排
        series.forEach { s ->
            assertTrue(s.entries.all { it.path.startsWith(s.innerRoot) })
            assertEquals(s.innerRoot.trimEnd('/'), s.title)
        }
        // 同包不同作品必须有不同的 seriesId，否则进度会串
        assertEquals(3, series.map { it.seriesId }.toSet().size)
        assertEquals(1, series.map { it.packageId }.toSet().size)
    }

    @Test
    fun p1_smallDirGoesToLeftover() {
        // 两个够阈值的大目录 + 一个不足阈值的短篇目录：短篇不能丢，并入 leftover
        val f = makeZip(
            "合集带短篇.zip",
            pages("长篇上/", 4) + pages("长篇下/", 4) + pages("短篇/", 1)
        )
        val series = ArchiveEngine.openSeries(f, true, "normal")

        assertEquals("2 个长篇 + 1 个 leftover", 3, series.size)
        val leftover = series.first { it.splitReason == "top_dir_leftover" }
        assertEquals("短篇页不能丢", 1, leftover.entries.size)
        assertTrue(leftover.entries[0].path.startsWith("短篇/"))
        assertEquals("页数总和不能变", 9, series.sumOf { it.entries.size })
    }

    @Test
    fun singleTopDir_staysSingleWork() {
        // 一个目录 + 根目录散图：P1 要求至少两个候选目录，这里不拆（避免把一本拆成两半）
        val f = makeZip("单目录加散图.zip", pages("本篇/", 5) + pagesFlat(listOf("封面.jpg")))
        val series = ArchiveEngine.openSeries(f, true, "normal")
        assertEquals("只有一个顶层目录时不应拆分", 1, series.size)
        assertEquals(6, series[0].entries.size)
        assertEquals("不能丢根目录的散页", 6, series[0].entries.size)
    }

    @Test
    fun p2_namePrefix_splitIntoWorks() {
        val flat = listOf(
            "夏日 01.jpg", "夏日 02.jpg", "夏日 03.jpg",
            "冬日 01.jpg", "冬日 02.jpg", "冬日 03.jpg"
        ).map { it to img(it.hashCode()) }
        val f = makeZip("按前缀.zip", flat)
        val series = ArchiveEngine.openSeries(f, true, "normal")

        assertEquals("两组同前缀应拆成两个作品", 2, series.size)
        assertTrue(series.all { it.splitMode == SplitMode.P2 })
        assertTrue(series.all { it.splitReason == "name_prefix" })
        assertEquals(setOf("夏日", "冬日"), series.map { it.title }.toSet())
        // 标题必须能区分，seriesId 也必须不同，否则两张卡进度串在一起
        assertEquals(2, series.map { it.seriesId }.toSet().size)
        assertEquals(1, series.map { it.packageId }.toSet().size)
    }

    @Test
    fun thresholdLow_splitsSmallerGroups() {
        val f = makeZip("两组各两张.zip", pages("甲/", 2) + pages("乙/", 2))

        val normal = ArchiveEngine.openSeries(f, true, "normal")
        assertEquals("默认阈值 3 张，2 张的目录不拆", 1, normal.size)
        assertEquals(SplitMode.P3, normal[0].splitMode)

        val low = ArchiveEngine.openSeries(f, true, "low")
        assertEquals("低阈值 2 张，应拆成两个", 2, low.size)
        assertTrue(low.all { it.splitMode == SplitMode.P1 })
    }

    @Test
    fun utf8EntryNames_surviveIndexing() {
        val names = listOf(
            "第1话/001 表紙.jpg",
            "第1话/002 本文.jpg",
            "第1话/010 あとがき.jpg"
        )
        val f = makeZip("中文目录.zip", names.map { it to img(1) })
        val got = ArchiveEngine.listImageNames(f, "zip")

        assertEquals("非 ASCII 路径不能被吞", 3, got.size)
        assertEquals("条目名必须原样保留", names.sorted(), got.sorted())
        // 自然序：002 在 010 前
        assertEquals("第1话/002 本文.jpg", got[1])
        assertEquals("第1话/010 あとがき.jpg", got[2])
    }

    @Test
    fun numericVolumePrefix_splitsFourVolumes() {
        // 真实样本 [赤月屋] …1-4 的结构：1_001.jpg … 4_090.jpg，四卷平铺在一个包里
        val entries = (1..4).flatMap { vol ->
            (1..9).map { page -> "%d_%03d.jpg".format(vol, page) to img(vol * 100 + page) }
        }
        val f = makeZip("四卷合集.zip", entries)
        val series = ArchiveEngine.openSeries(f, true, "normal")

        assertEquals("数字卷号前缀必须能拆开", 4, series.size)
        assertEquals(setOf("1", "2", "3", "4"), series.map { it.title }.toSet())
        assertTrue(series.all { it.splitMode == SplitMode.P2 })
        assertEquals("页数不能丢", 36, series.sumOf { it.entries.size })
        assertEquals(4, series.map { it.seriesId }.toSet().size)
        // 每卷内部页序独立
        series.forEach { s ->
            val nos = s.entries.map { it.path.substringAfter('_').substringBefore('.').toInt() }
            assertEquals((1..9).toList(), nos)
        }
    }

    @Test
    fun p2_smallPrefixGroupNotLost() {
        // 两个够阈值的组触发拆分后，不足阈值的那组不能直接消失（原实现会丢页）
        val entries = (1..9).map { "甲 %02d.jpg".format(it) to img(it) } +
            (1..5).map { "乙 %02d.jpg".format(it) to img(it) } +
            listOf("丙 01.jpg" to img(1))
        val f = makeZip("前缀带零散.zip", entries)
        val series = ArchiveEngine.openSeries(f, true, "normal")

        assertEquals("两组 + leftover 组", 3, series.size)
        assertEquals("15 页一页都不能丢", 15, series.sumOf { it.entries.size })
        assertTrue(series.any { it.splitReason == "name_prefix_leftover" })
    }

    @Test
    fun prefixKey_rules() {
        // 纯页码 → 其他（避免把一本书拆成 N 份）
        assertEquals("其他", ArchiveEngine.prefixKey("001.jpg"))
        assertEquals("p", ArchiveEngine.prefixKey("p12.png"))
        // 文字前缀
        assertEquals("夏日", ArchiveEngine.prefixKey("夏日 01.jpg"))
        assertEquals("v2c", ArchiveEngine.prefixKey("v2c10.jpg"))
        // 数字卷号 + 下划线
        assertEquals("1", ArchiveEngine.prefixKey("1_001.jpg"))
        assertEquals("12", ArchiveEngine.prefixKey("12_001.jpg"))
        // 无页码后缀的文件名保持原样
        assertEquals("001_cover", ArchiveEngine.prefixKey("001_cover.jpg"))
    }

    @Test
    fun hasInnerArchives_detectsNestedPackages() {
        val nested = makeZip("包中包.zip", listOf(
            "第1卷.zip" to img(1),
            "第2卷.cbz" to img(2),
            "说明.txt" to img(3)
        ))
        assertTrue(
            "条目里出现 .zip/.cbz 就该进文件树",
            ArchiveEngine.hasInnerArchives(nested, "zip")
        )

        val plain = makeZip("单行本.zip", pages("", 5))
        assertFalse(
            "纯图片包不该被判成包中包",
            ArchiveEngine.hasInnerArchives(plain, "zip")
        )
    }

    @Test
    fun directReadTarget_onlyForSingleWork() {
        val single = makeZip("单行本.zip", pages("", 6))
        val singleSeries = ArchiveEngine.openSeries(single, true, "normal")
        assertEquals(
            "单行本必须直接开读",
            singleSeries.first().seriesId,
            ArchiveEngine.directReadTarget(singleSeries)?.seriesId
        )

        val collection = makeZip("两卷合集.zip", pages("第一卷/", 4) + pages("第二卷/", 4))
        val many = ArchiveEngine.openSeries(collection, true, "normal")
        assertEquals(2, many.size)
        assertNull(
            "拆出多个作品就不能直读，要进作品网格",
            ArchiveEngine.directReadTarget(many)
        )

        assertNull("空列表没有可直读目标", ArchiveEngine.directReadTarget(emptyList()))
    }

    @Test
    fun innerArchives_listsNestedPackagesWithNames() {
        val nested = makeZip("包中包.zip", listOf(
            "第1卷.zip" to img(1),
            "第2卷.cbz" to img(2),
            "说明.txt" to img(3)
        ))
        val inner = ArchiveEngine.innerArchives(nested, "zip")
        assertEquals("说明.txt 不是可读包，不能进卡片", 2, inner.size)
        assertEquals(listOf("第1卷.zip", "第2卷.cbz"), inner.map { it.name })
        assertTrue("ZIP 条目大小应从中央目录读到", inner.all { it.size > 0 })

        // 自然排序：第10卷要排在第9卷之后，不能按字典序排到第1卷后面
        val numbered = makeZip("编号.zip", (1..12).map { "第${it}卷.zip" to img(it) })
        assertEquals(
            (1..12).map { "第${it}卷.zip" },
            ArchiveEngine.innerArchives(numbered, "zip").map { it.name }
        )

        val plain = makeZip("单行本.zip", pages("", 5))
        assertTrue("纯图片包没有内层包", ArchiveEngine.innerArchives(plain, "zip").isEmpty())
    }

    @Test
    fun naturalSort_handlesRealWorldNumbering() {
        val names = listOf(
            "p1.jpg", "p2.jpg", "p10.jpg", "p20.jpg", "p3.jpg",
            "v2c10.jpg", "v2c2.jpg", "v10c1.jpg"
        ).sortedWith(Comparator { a, b -> ArchiveEngine.compareNatural(a, b) })
        assertEquals(
            listOf("p1.jpg", "p2.jpg", "p3.jpg", "p10.jpg", "p20.jpg", "v2c2.jpg", "v2c10.jpg", "v10c1.jpg"),
            names
        )
    }

    @Test
    fun singleWork_packageIdStableAndDistinctPerPackage() {
        val a = makeZip("书A.zip", pages("", 3))
        val b = makeZip("书B.zip", pages("", 3))
        assertEquals(ArchiveEngine.packageId(a), ArchiveEngine.packageId(a))
        assertNotEquals(ArchiveEngine.packageId(a), ArchiveEngine.packageId(b))
        // 换内容即换 ID：进度不会串到另一本书
        val a2 = makeZip("书A改.zip", pages("", 4))
        assertNotEquals(ArchiveEngine.packageId(a), ArchiveEngine.packageId(a2))
    }

    @Test
    fun thresholdHigh_requiresFivePagesPerGroup() {
        val entries = pages("作品A/", 4) + pages("作品B/", 4)
        val z = makeZip("高阈值合集.zip", entries)
        // 默认阈值(3)会拆成两部；high 阈值要求每组 >=5 页，4 页不拆
        val med = ArchiveEngine.openSeries(z, virtualSeriesOn = true, threshold = "medium")
        val high = ArchiveEngine.openSeries(z, virtualSeriesOn = true, threshold = "high")
        assertEquals(2, med.size)
        assertEquals(1, high.size)
        assertEquals(8, high[0].pageCount)
    }
}

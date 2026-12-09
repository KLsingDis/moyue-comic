package com.moyue.comic

import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.CropConfig
import com.moyue.comic.data.PixelMath
import com.moyue.comic.data.ScanFilter
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.ShelfCodec
import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 全局端到端数据与画质管线回归测试。
 *
 * 串联验证：目录扫描 + ScanFilter 剪枝 + 隐藏目录跳过 + P1/P2/P3 虚拟系列拆分 +
 * 包中包解出 + ShelfCodec 快照往返 + PDF 页数模型 + Crop 3.0/CropConfig/留白 +
 * 线性光面积平均缩小 + 分页切点 + S 曲线色阶 LUT + 锐化全流程。
 */
class GlobalPipelineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeZip(file: File, entries: List<Pair<String, ByteArray>>): File {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream().buffered()).use { zos ->
            entries.forEach { (path, bytes) ->
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    private fun argb(gray: Int, alpha: Int = 0xFF): Int =
        (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray

    @Test
    fun e2e_scanFilterSnapshotAndInnerArchiveExtract() {
        SeriesRepo.clear()
        val root = tmp.newFolder("library")

        // 1) 普通单行本
        val singleZip = makeZip(
            File(root, "单行本.cbz"),
            (1..4).map { "%03d.jpg".format(it) to ByteArray(32) { it.toByte() } }
        )

        // 2) 多作品合集
        val multiZip = makeZip(
            File(root, "合集.zip"),
            (1..3).map { "短篇甲/%02d.jpg".format(it) to ByteArray(24) { it.toByte() } } +
                (1..4).map { "短篇乙/%02d.jpg".format(it) to ByteArray(24) { it.toByte() } }
        )

        // 3) 点开头隐藏目录（应被扫描跳过）
        makeZip(
            File(root, ".hidden/隐藏书.cbz"),
            listOf("001.jpg" to ByteArray(16))
        )

        // 4) 被 ScanFilter 排除的目录及其子目录（应被整棵剪枝）
        val skipDir = File(root, "草稿箱")
        makeZip(File(skipDir, "废稿.zip"), listOf("001.jpg" to ByteArray(16)))
        makeZip(File(skipDir, "子目录/废稿2.zip"), listOf("001.jpg" to ByteArray(16)))

        // 5) 包中包（外层无直接图片，内层包含可读子包）
        val innerBytes = File(tmp.root, "inner_src.cbz").let { f ->
            makeZip(f, (1..5).map { "p$it.png" to ByteArray(40) { it.toByte() } })
            f.readBytes()
        }
        val nestedZip = makeZip(
            File(root, "合集包中包.zip"),
            listOf("第一卷.cbz" to innerBytes, "说明.txt" to "readme".toByteArray())
        )

        val excluded = ScanFilter.effective(
            listOf(ScanFilter.Entry(root.absolutePath, skipDir.absolutePath)),
            root.absolutePath
        )
        val scanned = ArchiveEngine.scan(
            root = root,
            virtualSeriesOn = true,
            threshold = "medium",
            excluded = excluded
        )

        // 应只扫出：单行本(1) + 合集(2) = 3 部（隐藏目录、排除目录均不入库；纯包中包顶层无图不入库）
        assertEquals(3, scanned.size)
        assertTrue(scanned.any { it.title == "单行本" && it.pageCount == 4 })
        assertEquals(2, scanned.count { it.packagePath == multiZip.absolutePath })
        assertFalse(scanned.any { it.title.contains("隐藏") || it.title.contains("废稿") })

        // 快照编解码往返一致，且过滤摘要纳入签名后换名单立即失效
        val sig = "${root.absolutePath}|true|medium|false|${ScanFilter.digest(excluded)}"
        val encoded = ShelfCodec.encode(sig, scanned)
        val decoded = ShelfCodec.decode(encoded, sig)
        assertEquals(scanned, decoded)
        assertNull(ShelfCodec.decode(encoded, sig + "_changed"))

        // 路由判定：单本直读、多作品进网格
        val singleSeries = ArchiveEngine.openSeries(singleZip, true, "medium")
        assertNotNull(ArchiveEngine.directReadTarget(singleSeries))
        val multiSeries = ArchiveEngine.openSeries(multiZip, true, "medium")
        assertNull(ArchiveEngine.directReadTarget(multiSeries))

        // 包中包枚举与按需解出
        assertTrue(ArchiveEngine.hasInnerArchives(nestedZip, "zip"))
        val inners = ArchiveEngine.innerArchives(nestedZip, "zip")
        assertEquals(1, inners.size)
        assertEquals("第一卷.cbz", inners[0].name)

        val dst = File(tmp.root, "extracted.cbz")
        assertTrue(ArchiveEngine.extractEntry(nestedZip, "zip", inners[0].path, dst))
        val innerOpened = ArchiveEngine.openSeries(dst, true, "medium")
        assertEquals(1, innerOpened.size)
        assertEquals(5, innerOpened[0].pageCount)
    }

    @Test
    fun e2e_pdfVirtualSeriesReportsFullPageCount() {
        val pdfSeries = VirtualSeries(
            seriesId = "pdf1",
            title = "测试PDF",
            packagePath = "/sdcard/book.pdf",
            packageId = "pkgpdf",
            innerRoot = "",
            splitMode = SplitMode.P3,
            splitReason = "single_pdf",
            workCount = 1,
            entries = listOf(ArchiveEntry("book.pdf", "book.pdf", false, 188, 0)),
            coverEntryPath = "book.pdf",
            format = "pdf"
        )
        assertEquals(188, pdfSeries.pageCount)
    }

    @Test
    fun e2e_fullRenderMathPipeline_cropLinearDownsampleCutsToneAndSharpen() {
        // 构造 1200×1800 合成漫画页：
        //  - 外圈 4px 扫描黑边
        //  - 四周 40px 浅灰纸白 (luma 245)
        //  - 上下两格各 700px 高（50% 网点内容），中间留 30px 横向白沟 (y=850..879)
        //  - 底部 25px 处有一个孤立小页码
        val sw = 600
        val sh = 900
        val px = IntArray(sw * sh) { argb(245) }

        // 4px 外圈黑线
        for (y in 0 until sh) {
            for (x in 0..3) px[y * sw + x] = argb(10)
            for (x in sw - 4 until sw) px[y * sw + x] = argb(10)
        }
        for (y in 0..3) for (x in 0 until sw) px[y * sw + x] = argb(10)
        for (y in sh - 4 until sh) for (x in 0 until sw) px[y * sw + x] = argb(10)

        // 上格 y=40..419，下格 y=445..824（内部用 50% 网点棋盘格）
        for (y in 40 until 420) {
            for (x in 40 until sw - 40) {
                px[y * sw + x] = if (((x + y) and 1) == 0) argb(20) else argb(245)
            }
        }
        for (y in 445 until 825) {
            for (x in 40 until sw - 40) {
                px[y * sw + x] = if (((x + y) and 1) == 0) argb(20) else argb(245)
            }
        }
        // 页底孤立小页码 y=865..875, x=290..310
        for (y in 865 until 875) {
            for (x in 290 until 310) px[y * sw + x] = argb(0)
        }

        // 1) 标准档裁边：剥离黑边 + 穿透页码，保留上格与下格内容
        val cfg = CropConfig.resolve(
            page = 1,
            global = PixelMath.CropLevel.STANDARD,
            lvlCode = null,
            marginPct = 10,
            pageRect = null, oddRect = null, evenRect = null, allRect = null
        )
        val rect = PixelMath.contentRect(sw, sh, px, margin = 1, level = cfg.level)!!
        val withMargin = CropConfig.applyMargin(rect, CropConfig.marginBands(rect, sw, sh), cfg.marginPct, sw, sh)
        assertTrue("裁切必须包含主版心左缘", withMargin[0] <= 40)
        assertTrue("裁切必须包含主版心上缘", withMargin[1] <= 40)
        assertTrue("裁切必须包含主版心右缘", withMargin[2] >= sw - 40)
        assertTrue("裁切必须包含主版心下缘", withMargin[3] >= 825)
        assertTrue("留白 10% 不得缩窄原裁切框", withMargin[0] <= rect[0] && withMargin[2] >= rect[2])

        // 裁切后子图
        val cw = withMargin[2] - withMargin[0]
        val ch = withMargin[3] - withMargin[1]
        val cropped = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(px, (withMargin[1] + y) * sw + withMargin[0], cropped, y * cw, cw)
        }

        // 2) 适应宽度目标尺寸 (boxW=400, boxH=350) + 线性光面积平均缩小
        val fit = PixelMath.fitWidth(cw, ch, 400)
        val scaled = PixelMath.downsampleAreaLinear(cropped, cw, ch, fit[0], fit[1])!!
        assertEquals(fit[0] * fit[1], scaled.size)

        // 3) 分页切点（在横白沟处切分，不切穿网点格）
        val thr = PixelMath.paperThreshold(fit[0], fit[1], scaled)
        val cuts = PixelMath.pageCuts(fit[0], fit[1], scaled, 350, thr)
        assertEquals("应按中间白沟切成两段", 2, cuts.size)
        assertEquals(0, cuts[0])
        assertTrue("切点应落在白沟附近", cuts[1] in 180..350)

        // 4) S 曲线色阶 LUT + 锐化后处理
        val lut = PixelMath.toneLut(PixelMath.ContrastLevel.LIGHT)
        PixelMath.applyToneLut(scaled, fit[0], fit[1], lut)
        PixelMath.sharpen(scaled, fit[0], fit[1], PixelMath.SharpenLevel.LIGHT.amount)

        // 验证输出全部合法（alpha=0xFF，RGB in 0..255）
        for (p in scaled) {
            assertEquals(0xFF, (p ushr 24) and 0xFF)
        }
    }

    @Test
    fun e2e_sevenZArchiveReadAndSplit() {
        val cb7 = File(tmp.root, "测试7z合集.cb7")
        org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(cb7).use { out ->
            val payload = byteArrayOf(1, 2, 3, 4)
            for (name in listOf("01.jpg", "02.jpg", "03.jpg")) {
                val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                entry.name = name
                entry.size = payload.size.toLong()
                out.putArchiveEntry(entry)
                out.write(payload)
                out.closeArchiveEntry()
            }
        }
        assertTrue(com.moyue.comic.data.ArchiveEngine.isReadable(cb7))
        val list = com.moyue.comic.data.ArchiveEngine.openSeries(cb7, true, "medium")
        assertEquals(1, list.size)
        assertEquals("7z", list[0].format)
        assertEquals(3, list[0].pageCount)
    }
}

package com.moyue.comic

import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.model.VirtualSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * 用真实漫画包跑数据层全流程（不依赖设备/模拟器）。
 *
 * 覆盖：目录扫描 → 包内条目枚举 → P1/P2/P3 作品识别 → 页序自然排序 → packageId 稳定性。
 * 样本目录可用 -DsamplesDir=... 或环境变量 MOYUE_SAMPLES 指定，默认 ./samples。
 *
 * 跑法：
 *   gradle -p <工程> testReleaseUnitTest --tests "com.moyue.comic.RealArchiveTest" -PsamplesDir=/path/to/comics
 */
class RealArchiveTest {

    private val samples: File =
        File(System.getProperty("samplesDir") ?: System.getenv("MOYUE_SAMPLES") ?: "./samples")

    /** 只看真正下载完的包：跳过未完成的下载分片文件 */
    private fun zips(): List<File> =
        samples.listFiles { f: File -> f.isFile && f.name.lowercase().endsWith(".zip") }
            ?.sortedBy { it.name }
            ?: emptyList()

    private fun zipImageCount(f: File): Int =
        ZipFile(f).use { zf ->
            var n = 0
            val en = zf.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (!e.isDirectory && ArchiveEngine.extName(e.name) in setOf(
                        "jpg", "jpeg", "png", "webp", "bmp", "gif"
                    )
                ) n++
            }
            n
        }

    @Test
    fun realZips_fullIndexFlow() {
        assumeTrue("样本目录不存在：${samples.absolutePath}", samples.isDirectory)
        val files = zips()
        assumeTrue("样本目录下没有 .zip", files.isNotEmpty())

        println()
        println("========== 真实漫画包 · 数据层全流程 ==========")
        println("样本目录：${samples.absolutePath}")
        println("包数量：${files.size}")
        println()

        var totalImages = 0
        val rows = ArrayList<String>()

        for (f in files.sortedBy { it.length() }) {
            val sizeMb = f.length() / 1024.0 / 1024.0

            // 1) 独立数一遍图片，作为"不丢页"的基准
            val rawImages = zipImageCount(f)

            // 2) 走真实识别流程（等价点开书架上的这个包）
            val t0 = System.nanoTime()
            val series = ArchiveEngine.openSeries(f, true, "normal", VirtualSeries.SOURCE_FILE, f.absolutePath)
            val ms = (System.nanoTime() - t0) / 1_000_000

            assertTrue("${f.name} 未识别出任何作品", series.isNotEmpty())
            assertTrue("${f.name} 图片数为 0", rawImages > 0)

            // 3) 不丢页：所有作品条目数之和 == 包内图片总数
            val sumEntries = series.sumOf { it.entries.size }
            assertEquals("${f.name} 条目数之和与包内图片数不一致（丢页）", rawImages, sumEntries)

            // 4) 每个作品都有页、有封面、有标题
            series.forEach { s ->
                assertTrue("${f.name} 存在空作品", s.entries.isNotEmpty())
                assertTrue("${f.name} 存在空标题", s.title.isNotBlank())
                assertTrue("${f.name} 缺封面条目", s.coverEntryPath != null)
                assertEquals("seriesId 长度异常", 16, s.seriesId.length)
            }

            // 5) 页序必须是自然序（1,2,10 而不是 1,10,2）
            series.forEach { s ->
                val paths = s.entries.map { it.path }
                for (i in 1 until paths.size) {
                    assertTrue(
                        "${f.name} 页序未按自然序：'${paths[i - 1]}' 排在 '${paths[i]}' 前",
                        ArchiveEngine.compareNatural(paths[i - 1], paths[i]) <= 0
                    )
                }
            }

            // 6) packageId 稳定性：同一文件连算两次必须一致（否则进度会丢）
            val id1 = ArchiveEngine.packageId(f)
            val id2 = ArchiveEngine.packageId(f)
            assertEquals("${f.name} packageId 不稳定", id1, id2)
            assertEquals("${f.name} 作品包 ID 与物理包 ID 不一致", id1, series.first().packageId)

            totalImages += rawImages
            val mode = series.groupingBy { it.splitMode.code }.eachCount()
            rows.add(
                String.format(
                    "%-58s %7.1fMB  图%5d 作品%2d  %s  %5dms",
                    f.name.take(58), sizeMb, rawImages, series.size,
                    mode.entries.joinToString(",") { "${it.key}×${it.value}" }, ms
                )
            )
        }

        println("包名                                                         大小      图片  作品  识别模式      耗时")
        rows.forEach { println(it) }
        println()
        println("合计：${files.size} 个包 / ${totalImages} 张图 / 无丢页")
        println("==============================================")
    }

    /** 大包的索引耗时必须与"库总量"无关，只与单个包的条目数有关 */
    @Test
    fun realZips_indexIsFastEnough() {
        assumeTrue("样本目录不存在", samples.isDirectory)
        val files = zips()
        assumeTrue("样本目录下没有 .zip", files.isNotEmpty())

        val worst = files.maxByOrNull { it.length() } ?: return
        // 冷启动一次，取第二次（模拟用户从书架再点一次）
        ArchiveEngine.openSeries(worst, true, "normal")
        val t0 = System.nanoTime()
        val s = ArchiveEngine.openSeries(worst, true, "normal")
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("最大包 ${worst.name}（${worst.length() / 1024 / 1024}MB）二次索引耗时 ${ms}ms，作品 ${s.size} 个")
        assertTrue("单包索引超过 3000ms（${ms}ms），打开会明显卡顿", ms < 3000)
    }

    /**
     * 真实图片内容验证：从字节头解析 JPEG/PNG 尺寸，确认封面与采样页是真图片而不是空文件/网页。
     * （Android 单测的编译类路径里没有 javax.imageio，所以自己解析头部，不依赖 ImageIO。）
     */
    @Test
    fun realCovers_areDecodableImages() {
        assumeTrue("样本目录不存在", samples.isDirectory)
        val files = zips()
        assumeTrue("样本目录下没有 .zip", files.isNotEmpty())

        var checkedPkgs = 0
        var noRaster = 0
        for (f in files) {
            val verified = ZipFile(f).use { zf ->
                val imgs = ArrayList<String>()
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (!e.isDirectory && ArchiveEngine.extName(e.name) in setOf("jpg", "jpeg", "png", "webp")) {
                        imgs.add(e.name)
                    }
                }
                if (imgs.isEmpty()) return@use emptyList<String>()
                imgs.sortWith(Comparator<String> { a, b -> ArchiveEngine.compareNatural(a, b) })
                val picks = listOf(imgs.first(), imgs[imgs.size / 2], imgs.last()).distinct()
                val infos = ArrayList<String>()
                for (p in picks) {
                    val bytes = zf.getInputStream(zf.getEntry(p)).use { it.readBytes() }
                    assertTrue("$p 条目为空", bytes.isNotEmpty())
                    val size = imageSize(bytes)
                    assertTrue("$p 不是可识别的 JPEG/PNG（头部异常）", size != null)
                    assertTrue("$p 尺寸异常：$size", size != null && size.first > 0 && size.second > 0)
                    infos.add("${p.takeLast(18)}=${size!!.first}x${size.second}")
                }
                infos
            }
            if (verified.isEmpty()) noRaster++ else {
                checkedPkgs++
                println("封面/采样 OK：${f.name.take(34)} → ${verified.joinToString("，")}")
            }
        }
        println("图片内容验证：$checkedPkgs 个包通过（jpg/png/webp 头部解析）；$noRaster 个包没有 jpg/png/webp")
        assertTrue("没有任何包通过图片头验证", checkedPkgs > 0)
    }

    /** 返回 (宽, 高)；认 JPEG / PNG / WEBP */
    private fun imageSize(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 24) return null
        // PNG: 89 50 4E 47 ... IHDR 在 16..23
        if (b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte()) {
            fun be32(i: Int) = ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
                ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            return be32(16) to be32(20)
        }
        // WEBP: RIFF + "WEBP" + VP8/VP8L/VP8X
        if (b.size >= 30 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) {
            val chunk = String(b, 12, 4, Charsets.US_ASCII)
            fun u(i: Int) = b[i].toInt() and 0xFF
            return when (chunk) {
                // 有损：0x9D 0x01 0x2A 之后是 14bit 宽高
                "VP8 " -> ((u(26) or (u(27) shl 8)) and 0x3FFF) to ((u(28) or (u(29) shl 8)) and 0x3FFF)
                // 无损：21..24 打包成 14bit 宽高，各加 1
                "VP8L" -> {
                    val bits = u(21) or (u(22) shl 8) or (u(23) shl 16) or (u(24) shl 24)
                    ((bits and 0x3FFF) + 1) to (((bits shr 14) and 0x3FFF) + 1)
                }
                // 扩展：24bit 宽高，各减 1 存
                "VP8X" -> {
                    val w = u(24) or (u(25) shl 8) or (u(26) shl 16)
                    val h = u(27) or (u(28) shl 8) or (u(29) shl 16)
                    (w + 1) to (h + 1)
                }
                else -> null
            }
        }
        // JPEG: FFD8 开头，扫描 SOFn 段取尺寸
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < b.size) {
                if (b[i] != 0xFF.toByte()) { i++; continue }
                val marker = b[i + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0x01 || (marker in 0xD0..0xD7)) { i += 2; continue }
                val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
                if (len < 2) return null
                // SOF0..SOF3 / SOF5..SOF7 / SOF9..SOF11 / SOF13..SOF15
                if (marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)) {
                    val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                    val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
                    return w to h
                }
                i += 2 + len
            }
        }
        return null
    }

    /** 关闭虚拟系列时应退化为 P3 单作品；打开时若命中 P1/P2 才能拆 */
    @Test
    fun virtualSeriesSwitchChangesResult() {
        assumeTrue("样本目录不存在", samples.isDirectory)
        val files = zips()
        assumeTrue("样本目录下没有 .zip", files.isNotEmpty())

        var checked = 0
        for (f in files) {
            val on = ArchiveEngine.openSeries(f, true, "normal")
            val off = ArchiveEngine.openSeries(f, false, "normal")
            assertEquals("关闭虚拟系列后必须只剩单作品", 1, off.size)
            assertEquals("关闭后页数应等于打开时的总页数", on.sumOf { it.entries.size }, off[0].entries.size)
            if (on.size > 1) checked++
        }
        println("虚拟系列开关验证：${files.size} 个包，其中 ${checked} 个包在多作品模式下被拆成多个")
        assertFalse(files.isEmpty())
    }
}

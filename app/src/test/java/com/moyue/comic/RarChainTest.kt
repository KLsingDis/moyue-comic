package com.moyue.comic

import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.RarEngine
import com.moyue.comic.data.RarVolumes
import com.moyue.comic.model.ErrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * RAR / CBR 链路回归测试，样本来自 junrar 7.5.5 官方测试集（`src/test/resources/rar/`）。
 *
 * 这些样本都很小（45 B ~ 30 KB），但覆盖了真实世界最会出问题的几类：
 * 加密（文件加密 / 头加密）、固实、分卷（part 式与数字式）、损坏。
 *
 * 每一条断言都对应一个实测确认过的 junrar 行为，改动实现前先看这里的注释。
 */
class RarChainTest {

    private fun sample(rel: String): File {
        val url = javaClass.getResource("/rar/$rel") ?: throw IllegalStateException("样本缺失: $rel")
        return File(url.toURI())
    }

    private fun names(rel: String, password: String? = null): List<String> {
        val h = RarEngine.open(sample(rel), password)
        return try { h.names } finally { h.closeAll() }
    }

    /** 用产品代码选出的 Holder 去解压，验证「跨卷条目回到了正确的卷」 */
    private fun extract(rel: String, name: String, password: String? = null): ByteArray {
        val h = RarEngine.open(sample(rel), password)
        try {
            val holder = h.holderOf(name) ?: throw IllegalStateException("条目不存在: $name")
            val bo = ByteArrayOutputStream()
            holder.archive.extractFile(holder.header, bo)
            return bo.toByteArray()
        } finally {
            h.closeAll()
        }
    }

    // ---------------- 基础 ----------------

    @Test
    fun plainRar4_listsAllEntries() {
        val h = RarEngine.open(sample("rar4.rar"))
        try {
            assertEquals(2, h.names.size)
            assertTrue("普通包不该被标记加密", !h.encrypted)
            assertTrue("普通包不该被标记固实", !h.solid)
        } finally {
            h.closeAll()
        }
    }

    /** 旧实现在 Archive 上反射 isSolid()，而 junrar 的标记在 MainHeader 上 → 固实包一直被误判 */
    @Test
    fun solidRar4_isReportedAsSolid() {
        val (solid, _) = RarEngine.probe(sample("solid/rar4-solid.rar"))
        assertTrue("固实包必须被识别出来，否则跳页会静默变慢", solid)
    }

    // ---------------- 加密 ----------------

    /** 文件加密：条目能列出（头部未加密），但不是明文，需要密码才能解 */
    @Test
    fun fileEncrypted_canListButNeedsPassword() {
        val h = RarEngine.open(sample("password/rar4-password-junrar.rar"))
        try {
            assertEquals(1, h.names.size)
            assertTrue("加密条目必须被标记", h.encrypted)
        } finally {
            h.closeAll()
        }

        val plain = extract("password/rar4-password-junrar.rar", "file1.txt", "junrar")
        assertEquals("file1\n", String(plain))
    }

    /**
     * 头加密：无密码时 junrar **不抛异常**，只返回 0 个条目。
     * 旧实现会把它当成「没有图片的空包」；必须自己判 MHD_PASSWORD。
     */
    @Test
    fun headerEncrypted_withoutPassword_raisesEncrypted() {
        try {
            RarEngine.open(sample("password/rar4-encrypted-junrar.rar"))
            fail("头加密包在无密码时必须报 ENCRYPTED")
        } catch (e: ArchiveException) {
            assertEquals(ErrKind.ENCRYPTED, e.kind)
        }
    }

    @Test
    fun headerEncrypted_withPassword_opensAndExtracts() {
        val plain = extract("password/rar4-encrypted-junrar.rar", "file1.txt", "junrar")
        assertEquals("file1\n", String(plain))
    }

    /** 错密码在加密条目上表现为 CRC 失败，必须归类成「密码不对」而不是「文件损坏」 */
    @Test
    fun wrongPassword_isReportedAsEncryptedNotDamaged() {
        val h = RarEngine.open(sample("password/rar4-password-junrar.rar"), "wrong")
        try {
            val holder = h.holderOf("file1.txt")!!
            try {
                holder.archive.extractFile(holder.header, ByteArrayOutputStream())
                fail("错密码不该解出内容")
            } catch (e: Exception) {
                assertEquals(
                    "错密码必须映射成 ENCRYPTED，用户才看得到「密码不对」而不是「文件损坏」",
                    ErrKind.ENCRYPTED, RarEngine.mapExtractError(e)
                )
            }
        } finally {
            h.closeAll()
        }
    }

    // ---------------- 不支持 / 损坏 ----------------

    /**
     * junrar 7.5.5 完全不支持 RAR5（异常 message 还是 null）。
     * 必须按签名提前判成 UNSUPPORTED，否则用户看到的是「文件损坏」，方向全错。
     */
    @Test
    fun rar5_isUnsupportedNotDamaged() {
        for (rel in listOf("rar5.rar", "solid/rar5-solid.rar", "password/rar5-password-junrar.rar")) {
            try {
                RarEngine.open(sample(rel))
                fail("RAR5 不该能打开: $rel")
            } catch (e: ArchiveException) {
                assertEquals("$rel 应报 UNSUPPORTED", ErrKind.UNSUPPORTED, e.kind)
            }
        }
    }

    @Test
    fun corruptFiles_areDamaged() {
        for (rel in listOf("abnormal/corrupt-header.rar", "abnormal/mainHeaderNull.rar")) {
            try {
                RarEngine.open(sample(rel))
                fail("损坏包不该能打开: $rel")
            } catch (e: ArchiveException) {
                assertEquals("$rel 应报 DAMAGED", ErrKind.DAMAGED, e.kind)
            }
        }
    }

    // ---------------- 分卷 ----------------

    /**
     * 核心回归：junrar 的 getFileHeaders() **只列当前卷内开始的条目**。
     * 只开首卷只有 5 条，逐卷合并后是 9 条——后者才是包内真实内容。
     */
    @Test
    fun partVolumes_mergeEntriesFromEveryVolume() {
        val n = names("volumes/new-part/test-documents.part1.rar")
        assertEquals("逐卷合并后应有 9 个条目", 9, n.size)
        assertEquals(
            listOf(
                "testXML.xml", "testEXCEL.xls", "testHTML.html", "testOpenOffice2.odt",
                "testPDF.pdf", "testPPT.ppt", "testRTF.rtf", "testTXT.txt", "testWORD.doc"
            ),
            n
        )
        assertTrue("只在第 2 卷出现的条目不能丢", n.contains("testPPT.ppt"))
        assertTrue("只在第 3 卷出现的条目不能丢", n.contains("testWORD.doc"))
    }

    /** 跨卷条目要回到「开始它的那一卷」去解，且能自动续读到下一卷 */
    @Test
    fun partVolumes_crossVolumeEntryExtractsFully() {
        val pdf = extract("volumes/new-part/test-documents.part1.rar", "testPDF.pdf")
        assertEquals("跨卷条目必须完整解出", 34824, pdf.size)

        val ppt = extract("volumes/new-part/test-documents.part1.rar", "testPPT.ppt")
        assertEquals("起点在第 2 卷、结尾在第 3 卷", 16384, ppt.size)
    }

    /** WinRAR `-vn` 的数字分卷命名（.000.rar / .001.rar），原实现完全不识别 */
    @Test
    fun numberVolumes_areRecognizedAndMerged() {
        assertEquals(9, names("volumes/new-numbers/test-documents.000.rar").size)

        val n = RarVolumes.inspect(sample("volumes/new-numbers/test-documents.000.rar"))
        assertEquals(RarVolumes.Kind.NUM, n.kind)
        assertEquals("首卷是 .000", 0, n.index)
        assertEquals(3, n.parts.size)
    }

    @Test
    fun volumePartNames_areRecognized() {
        // 三种命名的「非首卷」
        assertTrue(RarVolumes.isVolumePartName("漫画.r00"))
        assertTrue(RarVolumes.isVolumePartName("漫画.r12"))
        assertTrue(RarVolumes.isVolumePartName("漫画.part2.rar"))
        assertTrue(RarVolumes.isVolumePartName("漫画.001.rar"))
        assertTrue(RarVolumes.isVolumePartName("漫画.012.cbr"))
        // 首卷与普通单卷必须能入库
        assertTrue(!RarVolumes.isVolumePartName("漫画.rar"))
        assertTrue(!RarVolumes.isVolumePartName("漫画.cbr"))
        assertTrue(!RarVolumes.isVolumePartName("漫画.part1.rar"))
        assertTrue(!RarVolumes.isVolumePartName("漫画.000.rar"))
        assertTrue(!RarVolumes.isVolumePartName("漫画 第01卷.rar"))
    }

    /** 从后续卷点进来也要能正常读到整包（inspect 会把首卷找出来） */
    @Test
    fun openingLaterVolume_stillResolvesFirstVolume() {
        val n = names("volumes/new-part/test-documents.part2.rar")
        assertEquals(9, n.size)
    }

    /** 只有首卷、兄弟卷缺失（典型是 SAF 只物化了首卷）→ 明确报 MULTIVOLUME，不能静默少页 */
    @Test
    fun missingSiblingVolumes_raisesMultiVolume() {
        val tmp = Files.createTempDirectory("rar_alone").toFile()
        try {
            val only = File(tmp, "test-documents.part1.rar")
            sample("volumes/new-part/test-documents.part1.rar").copyTo(only, overwrite = true)

            try {
                RarEngine.open(only)
                fail("缺卷时不该装作完整")
            } catch (e: ArchiveException) {
                assertEquals(ErrKind.MULTIVOLUME, e.kind)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 条目不存在时不能崩，返回 null 由上层显示占位 */
    @Test
    fun decode_unknownEntry_returnsNull() {
        val h = RarEngine.open(sample("rar4.rar"))
        try {
            assertNull(h.holderOf("不存在.jpg"))
            assertNotNull(h.holderOf("FILE1.TXT"))
        } finally {
            h.closeAll()
        }
    }

    @Test
    fun open_unknownSignature_throwsDamaged() {
        val fake = File.createTempFile("bad_sig", ".rar")
        try {
            fake.writeBytes("NOT_A_RAR_ARCHIVE_AT_ALL".toByteArray())
            val err = try {
                RarEngine.open(fake)
                null
            } catch (e: ArchiveException) {
                e
            }
            assertEquals(ErrKind.DAMAGED, err?.kind)
        } finally {
            fake.delete()
        }
    }
}

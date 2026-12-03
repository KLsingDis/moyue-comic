package com.moyue.comic

import com.moyue.comic.data.ScanFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 扫描过滤（1.4.1）纯 JVM 逻辑。
 *
 * 名单条目是 `(root, key)` 两段编码：root 让「换书库后旧条目失效」变成一次
 * 字符串比较；key 用文件绝对路径或 SAF document uri。这里钉死编码容错、
 * 生效范围、后代判断的路径边界，以及摘要对顺序不敏感。
 */
class ScanFilterTest {

    // ---------------- 编码 ----------------

    @Test
    fun encodeDecode_roundTripAndTrailingSlash() {
        val e = ScanFilter.encode("/storage/emulated/0/Comics/", "/storage/emulated/0/Comics/其他/")
        assertEquals(
            ScanFilter.Entry("/storage/emulated/0/Comics", "/storage/emulated/0/Comics/其他"),
            ScanFilter.decode(e)
        )
        // 根路径 "/" 不能被剥成空串
        assertEquals("/", ScanFilter.normalize("/"))
        // uri 目录一般不带尾斜杠，有也归一化掉
        assertEquals(
            ScanFilter.Entry("content://tree/a", "content://tree/a/b"),
            ScanFilter.decode(ScanFilter.encode("content://tree/a", "content://tree/a/b/"))
        )
    }

    @Test
    fun decode_badDataReturnsNull() {
        // 没有分隔符 / 分隔符在首尾 / 空段，都当坏数据丢弃，绝不抛异常
        assertNull(ScanFilter.decode("/a/b"))
        assertNull(ScanFilter.decode("\n/a/b"))
        assertNull(ScanFilter.decode("/a/b\n"))
        assertNull(ScanFilter.decode("/a/b\n\n"))
        // 多出来的换行属于 key 的一部分（路径/uri 本身不含换行，属防御性行为）
        assertEquals(
            ScanFilter.Entry("/a", "/b\n/c"),
            ScanFilter.decode("/a\n/b\n/c")
        )
    }

    // ---------------- 生效范围 ----------------

    @Test
    fun effective_onlyCurrentRootAndNeverRootItself() {
        val entries = listOf(
            ScanFilter.Entry("/lib", "/lib/skip"),
            ScanFilter.Entry("/lib", "/lib"),          // 浏览页排不了根，视为无效
            ScanFilter.Entry("/other", "/other/skip"), // 别的书库不生效
            ScanFilter.Entry("/lib", "/lib/deep/nested")
        )
        assertEquals(
            setOf("/lib/skip", "/lib/deep/nested"),
            ScanFilter.effective(entries, "/lib/")
        )
        assertTrue(ScanFilter.effective(entries, "").isEmpty())
        assertTrue(ScanFilter.effective(entries, "/unknown").isEmpty())
    }

    @Test
    fun digest_isOrderInsensitiveAndChangesWithSet() {
        val a = setOf("/lib/b", "/lib/a")
        val b = setOf("/lib/a", "/lib/b")
        assertEquals(ScanFilter.digest(a), ScanFilter.digest(b))
        assertNotEquals(ScanFilter.digest(a), ScanFilter.digest(setOf("/lib/a")))
        assertNotEquals(ScanFilter.digest(a), ScanFilter.digest(emptySet()))
        assertEquals("-", ScanFilter.digest(emptySet()))
    }

    // ---------------- 后代判断（整棵剪枝的依据） ----------------

    @Test
    fun isDescendant_filePathRespectsSeparator() {
        assertTrue(ScanFilter.isDescendant("/lib/a", "/lib/a"))
        assertTrue(ScanFilter.isDescendant("/lib/a/b", "/lib/a"))
        // 同前缀但不是子目录：不能把 /lib/abc 一起剪掉
        assertFalse(ScanFilter.isDescendant("/lib/abc", "/lib/a"))
        assertFalse(ScanFilter.isDescendant("/lib/a", "/lib/a/b"))
        assertFalse(ScanFilter.isDescendant("/lib/a", ""))
        assertFalse(ScanFilter.isDescendant("/lib/a", "/"))
    }

    @Test
    fun isDescendant_safUriHandlesEncodedSlashAndQuery() {
        val root = "content://com.android.externalstorage.documents/tree/primary%3AComics"
        assertTrue(ScanFilter.isDescendant("$root%2Fsub", root))
        assertTrue(ScanFilter.isDescendant("$root/document/primary%3AComics%2Fsub", root))
        assertTrue(ScanFilter.isDescendant("$root?x=1", root))
        assertFalse(ScanFilter.isDescendant("${root}X", root))
        // document uri 的父节点同样按编码斜杠判断
        val doc = "content://com.android.externalstorage.documents/document/primary%3AComics"
        assertTrue(ScanFilter.isDescendant("$doc%2Fsub", doc))
        assertFalse(ScanFilter.isDescendant("${doc}Extra", doc))
    }

    // ---------------- 展示与存在性 ----------------

    @Test
    fun label_relativeForCurrentRootAbsoluteOtherwise() {
        assertEquals(
            "其他/扫描件",
            ScanFilter.label("/storage/emulated/0/Comics/其他/扫描件", "/storage/emulated/0/Comics")
        )
        // 跨根：退回绝对路径，不猜
        assertEquals(
            "/mnt/old/skip",
            ScanFilter.label("/mnt/old/skip", "/storage/emulated/0/Comics")
        )

        val root = "content://com.android.externalstorage.documents/tree/primary%3AComics"
        val key = "$root%2F%E5%85%B6%E4%BB%96" // primary:Comics/其他
        assertEquals("其他", ScanFilter.label(key, root))
        // 百分号解码不能把 `+` 当空格
        val plus = "$root%2Fa%2Bb"
        assertEquals("a+b", ScanFilter.label(plus, root))
    }

    @Test
    fun missing_fileChecksDiskAndSafNeverGuesses() {
        assertNull(ScanFilter.missing("content://tree/a/b"))

        val dir = File(System.getProperty("java.io.tmpdir"), "scanfilter_${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            assertEquals(false, ScanFilter.missing(dir.absolutePath))
            assertEquals(true, ScanFilter.missing(File(dir, "gone").absolutePath))
        } finally {
            dir.delete()
        }
    }
}

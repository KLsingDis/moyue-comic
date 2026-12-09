package com.moyue.comic

import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.SevenZPageSource
import com.moyue.comic.model.ErrKind
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SevenZTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun create7z(name: String, entries: List<Pair<String, ByteArray>>): File {
        val f = File(tmp.root, name)
        SevenZOutputFile(f).use { out ->
            for ((entryName, bytes) in entries) {
                val e = SevenZArchiveEntry()
                e.name = entryName
                e.size = bytes.size.toLong()
                out.putArchiveEntry(e)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return f
    }

    @Test
    fun naturalSortAndInnerArchiveExtract_workOn7z() {
        val innerZip = File(tmp.root, "vol1.cbz").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val f = create7z(
            "合集.cb7",
            listOf(
                "10.jpg" to byteArrayOf(10),
                "2.jpg" to byteArrayOf(2),
                "1.png" to byteArrayOf(1),
                "nested/第一卷.cbz" to innerZip.readBytes()
            )
        )

        val names = SevenZPageSource.readImageNames(f)
        assertEquals(listOf("1.png", "2.jpg", "10.jpg"), names)

        assertTrue(ArchiveEngine.hasInnerArchives(f, "cb7"))
        val inner = ArchiveEngine.innerArchives(f, "cb7")
        assertEquals(1, inner.size)
        assertEquals("nested/第一卷.cbz", inner[0].path)

        val dst = File(tmp.root, "out.cbz")
        assertTrue(ArchiveEngine.extractEntry(f, "cb7", "nested/第一卷.cbz", dst))
        assertEquals(5L, dst.length())
    }

    @Test
    fun emptyOrCorrupt7z_throwsDamaged() {
        val empty7z = create7z("empty.7z", listOf("readme.txt" to "hi".toByteArray()))
        val errEmpty = try {
            SevenZPageSource.readImageNames(empty7z)
            null
        } catch (e: ArchiveException) {
            e
        }
        assertEquals(ErrKind.DAMAGED, errEmpty?.kind)

        val corrupt = File(tmp.root, "bad.cb7").apply { writeBytes("not a 7z archive".toByteArray()) }
        val errCorrupt = try {
            SevenZPageSource.readImageNames(corrupt)
            null
        } catch (e: ArchiveException) {
            e
        }
        assertEquals(ErrKind.DAMAGED, errCorrupt?.kind)
    }
}

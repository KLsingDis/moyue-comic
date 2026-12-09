package com.moyue.comic.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.moyue.comic.model.ErrKind
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.FileOutputStream

/**
 * 7Z / CB7 页源（基于 Apache Commons Compress + XZ，不落地解压）。
 *
 * 7z 默认常为固实压缩，跳页需从块头顺序解压；这里在初始化时只读中央头收集条目表，
 * 解码时按目标分辨率做两段采样（先 bounds 再 ARGB_8888 解码），避免 OOM。
 */
class SevenZPageSource(
    private val file: File,
    names: List<String>? = null,
    private val password: String? = null
) : PageSource {

    override val solid: Boolean = true
    override val encrypted: Boolean
        get() = isEncryptedFlag

    private var isEncryptedFlag = false
    private val entries: List<String>

    init {
        entries = names?.takeIf { it.isNotEmpty() } ?: readImageNames(file, password) { enc ->
            isEncryptedFlag = enc
        }
    }

    override val pageCount: Int get() = entries.size

    override fun pageName(index: Int): String = entries.getOrNull(index) ?: ""

    @Synchronized
    override fun decode(index: Int, reqW: Int, reqH: Int, fitWidth: Boolean): Bitmap? {
        val target = entries.getOrNull(index) ?: return null
        val bytes = readEntryBytes(file, target, password) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opt = PageImage.sampleOptions(bounds.outWidth, bounds.outHeight, reqW, reqH, fitWidth)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt)
    }

    override fun close() = Unit

    companion object {
        private fun openSevenZ(file: File, password: String?): SevenZFile {
            val b = SevenZFile.builder().setFile(file)
            if (!password.isNullOrEmpty()) {
                b.setPassword(password.toCharArray())
            }
            return b.get()
        }

        fun readImageNames(
            file: File,
            password: String? = null,
            onEncrypted: ((Boolean) -> Unit)? = null
        ): List<String> {
            val out = ArrayList<String>()
            try {
                openSevenZ(file, password).use { sz ->
                    var entry: SevenZArchiveEntry? = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && ArchiveEngine.extName(entry.name) in ArchiveEngine.IMAGE_EXT) {
                            out.add(entry.name)
                        }
                        entry = sz.nextEntry
                    }
                }
            } catch (e: PasswordRequiredException) {
                onEncrypted?.invoke(true)
                throw ArchiveException(ErrKind.ENCRYPTED, "7z encrypted")
            } catch (e: ArchiveException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message?.lowercase() ?: ""
                if (msg.contains("password") || msg.contains("encrypt")) {
                    onEncrypted?.invoke(true)
                    throw ArchiveException(ErrKind.ENCRYPTED, "7z encrypted")
                }
                throw ArchiveException(ErrKind.DAMAGED, "7z open failed")
            }
            if (out.isEmpty()) throw ArchiveException(ErrKind.DAMAGED, "no images")
            out.sortWith(Comparator<String> { a, b -> ArchiveEngine.compareNatural(a, b) })
            return out
        }

        fun innerArchives(file: File, password: String? = null, innerExts: Set<String>): List<InnerArchiveInfo> {
            val list = ArrayList<InnerArchiveInfo>()
            return try {
                openSevenZ(file, password).use { sz ->
                    var entry: SevenZArchiveEntry? = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && ArchiveEngine.extName(entry.name) in innerExts) {
                            list.add(InnerArchiveInfo(entry.name, entry.size))
                        }
                        entry = sz.nextEntry
                    }
                }
                list
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun extractEntry(file: File, entryPath: String, dst: File, password: String? = null): Boolean {
            return try {
                openSevenZ(file, password).use { sz ->
                    var entry: SevenZArchiveEntry? = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name == entryPath) {
                            sz.getInputStream(entry).use { input ->
                                FileOutputStream(dst).use { input.copyTo(it, 128 * 1024) }
                            }
                            return true
                        }
                        entry = sz.nextEntry
                    }
                }
                false
            } catch (e: Exception) {
                false
            }
        }

        private fun readEntryBytes(file: File, entryPath: String, password: String?): ByteArray? {
            return try {
                openSevenZ(file, password).use { sz ->
                    var entry: SevenZArchiveEntry? = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name == entryPath) {
                            return sz.getInputStream(entry).use { it.readBytes() }
                        }
                        entry = sz.nextEntry
                    }
                }
                null
            } catch (e: PasswordRequiredException) {
                throw ArchiveException(ErrKind.ENCRYPTED, "7z encrypted")
            } catch (e: Exception) {
                null
            }
        }
    }
}

package com.moyue.comic.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import com.moyue.comic.model.ErrKind
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * RAR / CBR 解码封装（junrar 7.5.5）。
 *
 * 四个与 ZIP 不同的点，都在这里收口：
 *
 *  1. **没有中央目录**：junrar 解条目要按块顺序走过来。非固实包成本可接受；
 *     固实包每次跳页都可能从头解，[Handle.solid] 为 true 时阅读器给明确提示（PRD 6.4-C）。
 *  2. **分卷**：junrar 能"跨卷读"（解一个从卷 1 开始、到卷 2 结束的条目会自动续读），
 *     但 `getFileHeaders()` **只列当前卷内开始的条目**。所以必须逐卷打开、合并条目表，
 *     并用 `splitBefore` 去掉续写片段——只开首卷会静默丢掉后面所有卷的页。
 *  3. **加密**：密码必须在**构造 Archive 时**传入。junrar 7.x 没有 setPassword，
 *     事后反射注入是无效的（旧实现就是栽在这里）。头部加密的包无密码时不会抛异常，
 *     只会返回 0 个条目，必须自己判 MHD_PASSWORD 位。
 *  4. **RAR5 完全不支持**：junrar 7.5.5 抛 `UnsupportedRarV5Exception` 且 message 为 null。
 *     必须按签名提前识别成 UNSUPPORTED，否则会被当成"文件损坏"误导用户。
 *
 * 从不落地解压到磁盘，只在流内解当前条目。
 */
object RarEngine {

    /** 条目 → 它所属的那个 Archive 实例（跨卷条目必须回到「开始它的那一卷」去解） */
    class Holder(val archive: Archive, val header: FileHeader)

    class Handle(
        private val archives: List<Archive>,
        private val items: Map<String, Holder>,
        val solid: Boolean,
        /** 包内是否存在加密条目（需要密码才能解出图） */
        val encrypted: Boolean
    ) {
        val names: List<String> get() = items.keys.toList()

        fun holderOf(name: String): Holder? = items[name]

        fun headerOf(name: String): FileHeader? = items[name]?.header

        /** 条目解压后大小；头里读不出来时给 0 */
        fun headerSize(name: String): Long = try {
            items[name]?.header?.fullUnpackSize ?: 0L
        } catch (e: Exception) {
            0L
        }

        /** 打开条目的解压流（包中包按需解出时用）；不支持 seek 的条目返回 null */
        fun openStream(name: String): InputStream? {
            val holder = items[name] ?: return null
            return try {
                holder.archive.getInputStream(holder.header)
            } catch (e: Exception) {
                null
            }
        }

        fun closeAll() {
            for (a in archives) {
                try { a.close() } catch (e: Exception) { }
            }
        }
    }

    private const val SIG_RAR4 = 4
    private const val SIG_RAR5 = 5
    private const val SIG_UNKNOWN = 0

    fun open(file: File, password: String? = null): Handle {
        val parts = RarVolumes.volumesOf(file)
        val first = parts.first()

        val sig = signatureOf(first)
        if (sig == SIG_UNKNOWN) {
            throw ArchiveException(ErrKind.DAMAGED, "未知或已损坏的 RAR 文件头")
        }
        // RAR5：签名先判，别让 junrar 的 null message 变成一个"损坏"的误导
        if (sig == SIG_RAR5) {
            throw ArchiveException(ErrKind.UNSUPPORTED, "暂不支持 RAR5 格式，可先转成 CBZ")
        }
        // 用户点的是 .r00 / .001.rar 这类后续卷
        if (RarVolumes.isVolumePart(first)) {
            throw ArchiveException(ErrKind.MULTIVOLUME, "请从首卷（.rar）打开")
        }

        val headerEnc = headerEncrypted(first)
        if (headerEnc && password.isNullOrEmpty()) {
            throw ArchiveException(ErrKind.ENCRYPTED, "此包需要密码")
        }

        val archives = ArrayList<Archive>(parts.size)
        val items = LinkedHashMap<String, Holder>()
        var solid = false

        try {
            for (p in parts) {
                val ar = try {
                    if (password.isNullOrEmpty()) Archive(p) else Archive(p, password)
                } catch (e: Throwable) {
                    throw ArchiveException(mapOpenError(e, headerEnc), "rar open failed: ${e.javaClass.simpleName}")
                }
                archives.add(ar)

                if (!solid && solidOf(ar)) solid = true

                val hs = try {
                    ar.fileHeaders ?: emptyList()
                } catch (e: Throwable) {
                    emptyList()
                }
                for (h in hs) {
                    if (h.isDirectory) continue
                    // splitBefore = 上一卷已开始的续写片段，完整头已经在前面的卷里登记过
                    if (h.isSplitBefore) continue
                    val n = h.fileName.replace('\\', '/')
                    items.putIfAbsent(n, Holder(ar, h))
                }
            }

            // 只有一"卷"但有条目声明后面还有内容 = 分卷缺卷（比如 SAF 只物化了首卷）
            if (parts.size == 1 && items.values.any { it.header.isSplitAfter }) {
                throw ArchiveException(ErrKind.MULTIVOLUME, "分卷不完整，请把同一目录下的所有卷一起导入")
            }

            // 头加密但条目仍是空的 → 密码不对（junrar 对错密码有时只是静默返回空）
            if (items.isEmpty() && headerEnc) {
                throw ArchiveException(ErrKind.ENCRYPTED, "密码可能不正确")
            }

            val encrypted = headerEnc || items.values.any { isEncryptedHeader(it.header) }
            return Handle(archives, items, solid, encrypted)
        } catch (e: Throwable) {
            for (a in archives) {
                try { a.close() } catch (ignored: Exception) { }
            }
            throw e
        }
    }

    /**
     * 包内全部条目名（不筛图片，路径统一为 `/` 分隔）；跨卷条目已合并。
     * 判「包里还有没有子压缩包」要看全量条目，光看图片名是看不出来的。
     */
    fun allNames(file: File, password: String? = null): List<String> {
        val h = open(file, password)
        return try {
            h.names
        } finally {
            h.closeAll()
        }
    }

    /** 包内图片条目名（未排序，路径统一为 `/` 分隔）；跨卷条目已合并 */
    fun imageNames(file: File, password: String? = null): List<String> =
        allNames(file, password).filter { ArchiveEngine.extName(it) in ArchiveEngine.IMAGE_EXT }

    /** 固实标记 + 是否加密，一次性读出来（打开后立即关句柄，避免文件锁泄漏） */
    fun probe(file: File, password: String? = null): Pair<Boolean, Boolean> {
        val h = open(file, password)
        return try {
            Pair(h.solid, h.encrypted)
        } finally {
            h.closeAll()
        }
    }

    /** 只解目标条目；两遍流读取（先量尺寸再按采样率解码） */
    fun decode(handle: Handle, name: String, reqW: Int, reqH: Int, fitWidth: Boolean = false): Bitmap? {
        val holder = handle.holderOf(name) ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            stream(holder).use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opt = PageImage.sampleOptions(bounds.outWidth, bounds.outHeight, reqW, reqH, fitWidth)
        return try {
            stream(holder).use { BitmapFactory.decodeStream(it, null, opt) }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun stream(holder: Holder): InputStream =
        try {
            holder.archive.getInputStream(holder.header)
        } catch (e: Exception) {
            throw ArchiveException(mapExtractError(e), "rar extract failed: ${e.javaClass.simpleName}")
        }

    // ---------------- 头部探测 ----------------

    /** 按文件签名判 RAR4 / RAR5；认不出就是未知（交给上层按损坏处理） */
    private fun signatureOf(f: File): Int {
        val b = ByteArray(8)
        val n = try {
            FileInputStream(f).use { it.read(b) }
        } catch (e: Exception) {
            return SIG_UNKNOWN
        }
        if (n < 7) return SIG_UNKNOWN
        if (b[0] != 0x52.toByte() || b[1] != 0x61.toByte() ||
            b[2] != 0x72.toByte() || b[3] != 0x21.toByte() ||
            b[4] != 0x1A.toByte() || b[5] != 0x07.toByte()
        ) return SIG_UNKNOWN
        return if (n >= 8 && b[6] == 0x01.toByte()) SIG_RAR5 else SIG_RAR4
    }

    /**
     * 主头是否带 MHD_PASSWORD(0x0080)。
     * 必须自己判：junrar 对头部加密的包在无密码时**不抛异常**，只返回空条目表。
     */
    private fun headerEncrypted(f: File): Boolean {
        val b = ByteArray(14)
        val n = try {
            FileInputStream(f).use { it.read(b) }
        } catch (e: Exception) {
            return false
        }
        if (n < 14) return false
        // MarkHead 7 字节 + HEAD_CRC(2) + HEAD_TYPE(1)，flags 在 10..11
        val flags = (b[10].toInt() and 0xFF) or ((b[11].toInt() and 0xFF) shl 8)
        return (flags and 0x0080) != 0
    }

    /**
     * 固实标记。junrar 的 `Archive` **没有** isSolid()，标记在 MainHeader 上；
     * 旧实现在 Archive 上反射，永远返回 false（固实包一直被当非固实）。
     */
    private fun solidOf(archive: Archive): Boolean {
        return try {
            archive.mainHeader?.isSolid ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** 条目是否加密：优先 isEncrypted()，退化到读 flags 的 0x04 位 */
    private fun isEncryptedHeader(h: FileHeader): Boolean {
        return try {
            h.isEncrypted
        } catch (e: Throwable) {
            false
        }
    }

    // ---------------- 错误归类 ----------------

    private fun mapOpenError(e: Throwable, headerEnc: Boolean): ErrKind {
        val cn = e.javaClass.simpleName
        if (cn.contains("V5") || cn.contains("Unsupported")) return ErrKind.UNSUPPORTED
        // 主头本来就是加密的，构造失败只可能是密码不对
        if (headerEnc) return ErrKind.ENCRYPTED
        val msg = ((e.message ?: "") + " " + (e.cause?.message ?: "")).lowercase()
        return when {
            msg.contains("password") || msg.contains("encrypt") -> ErrKind.ENCRYPTED
            else -> ErrKind.DAMAGED
        }
    }

    internal fun mapExtractError(e: Throwable): ErrKind {
        val cn = e.javaClass.simpleName
        val msg = ((e.message ?: "") + " " + (e.cause?.message ?: "")).lowercase()
        return when {
            // 文件加密但没给密码：junrar 抛 InitDeciphererFailedException
            cn.contains("Decipherer") || msg.contains("password should be specified") -> ErrKind.ENCRYPTED
            // 密码不对时 CRC 校验失败；这一条在加密条目上是「密码错」的可靠信号
            cn.contains("CrcError") -> ErrKind.ENCRYPTED
            msg.contains("password") || msg.contains("encrypt") -> ErrKind.ENCRYPTED
            else -> ErrKind.DAMAGED
        }
    }
}

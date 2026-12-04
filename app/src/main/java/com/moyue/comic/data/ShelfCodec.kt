package com.moyue.comic.data

import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 书架快照编解码（纯 JVM，无 Android 依赖，可被单测直接覆盖）。
 *
 * 使用它的唯一理由是冷启动：一次完整扫描要把每个包打开读条目表，几百个包就是几秒白屏。
 * 把上次扫描结果落盘，启动时先画出来，再在后台重扫——重扫结果与快照一致时连重绘都不做
 * （墨水屏整屏刷一次要好几秒，还会留残影）。
 *
 * 格式是一行表头 + 每部作品一行，字段用制表符分隔，字段值用 URL 编码（Java 的
 * form-urlencoded 会把 `\t` `\n` `%` `;` `,` `|` 全部转义，路径里有什么都不会串行）：
 * ```
 * moyue-shelf\t1\t<sig 的 URL 编码>
 * <seriesId>\t<title>\t<packagePath>\t...\t<entries>\t<coverEntryPath>\t...
 * ```
 * `entries` 字段内：条目之间用 `;`，条目内部用 `,`，子字段仍各自 URL 编码。
 *
 * 兼容策略：版本号不认识、表头不匹配、签名不匹配都返回 null（调用方回退到真实扫描）；
 * 单行字段缺失只跳过该行，不让一个坏行毁掉整张书架。
 */
object ShelfCodec {

    const val MAGIC = "moyue-shelf"
    const val VERSION = 1

    /** 序列化：sig 也参与校验，书库根 / 拆分参数 / 排除名单任一变化都不复用旧快照 */
    fun encode(sig: String, list: List<VirtualSeries>): String {
        val sb = StringBuilder(64 + list.size * 160)
        sb.append(MAGIC).append('\t').append(VERSION).append('\t').append(enc(sig)).append('\n')
        for (s in list) {
            sb.append(enc(s.seriesId)).append('\t')
                .append(enc(s.title)).append('\t')
                .append(enc(s.packagePath)).append('\t')
                .append(enc(s.packageId)).append('\t')
                .append(enc(s.innerRoot)).append('\t')
                .append(enc(s.splitMode.code)).append('\t')
                .append(enc(s.splitReason)).append('\t')
                .append(s.workCount).append('\t')
                .append(encEntries(s.entries)).append('\t')
                .append(enc(s.coverEntryPath ?: "")).append('\t')
                .append(enc(s.format)).append('\t')
                .append(enc(s.sourceType)).append('\t')
                .append(if (s.indexed) "1" else "0")
                .append('\n')
        }
        return sb.toString()
    }

    /**
     * 反序列化。
     * @param expectedSig 非空时必须与表头签名一致，否则视为过期返回 null
     */
    fun decode(text: String, expectedSig: String? = null): List<VirtualSeries>? {
        val lines = text.split('\n')
        if (lines.isEmpty()) return null
        val head = lines[0].trimEnd('\r').split('\t')
        if (head.size < 3 || head[0] != MAGIC) return null
        if (head[1].toIntOrNull() != VERSION) return null
        val sig = try {
            dec(head[2])
        } catch (e: Exception) {
            return null
        }
        if (expectedSig != null && sig != expectedSig) return null

        val out = ArrayList<VirtualSeries>(lines.size - 1)
        for (i in 1 until lines.size) {
            val line = lines[i].trimEnd('\r')
            if (line.isEmpty()) continue
            val f = line.split('\t')
            // 最少要有到 coverEntryPath 的字段；截断行（末尾写入中断）直接跳过
            if (f.size < 11) continue
            try {
                out.add(
                    VirtualSeries(
                        seriesId = dec(f[0]),
                        title = dec(f[1]),
                        packagePath = dec(f[2]),
                        packageId = dec(f[3]),
                        innerRoot = dec(f[4]),
                        splitMode = splitModeOf(dec(f[5])),
                        splitReason = dec(f[6]),
                        workCount = f[7].toIntOrNull() ?: 1,
                        entries = decEntries(f[8]),
                        coverEntryPath = dec(f[9]).ifEmpty { null },
                        format = dec(f[10]),
                        sourceType = if (f.size > 11) dec(f[11]) else VirtualSeries.SOURCE_FILE,
                        indexed = if (f.size > 12) f[12] == "1" else true
                    )
                )
            } catch (e: Exception) {
                // 单行坏了只丢这一部，继续读后面的
            }
        }
        return out
    }

    /** 未知的拆分模式（未来版本写入的新值）回退到单作品，至少还能打开 */
    private fun splitModeOf(code: String): SplitMode =
        SplitMode.values().firstOrNull { it.code == code } ?: SplitMode.P3

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun encEntries(entries: List<ArchiveEntry>): String {
        if (entries.isEmpty()) return ""
        val sb = StringBuilder(entries.size * 24)
        for (i in entries.indices) {
            if (i > 0) sb.append(';')
            val e = entries[i]
            sb.append(enc(e.path)).append(',')
                .append(if (e.isDir) '1' else '0').append(',')
                .append(e.pageCount).append(',')
                .append(e.order)
        }
        return sb.toString()
    }

    private fun decEntries(raw: String): List<ArchiveEntry> {
        if (raw.isEmpty()) return emptyList()
        val out = ArrayList<ArchiveEntry>()
        for (part in raw.split(';')) {
            if (part.isEmpty()) continue
            val f = part.split(',')
            if (f.size < 4) continue
            try {
                val path = dec(f[0])
                out.add(
                    ArchiveEntry(
                        path = path,
                        // name 在工程里恒为路径末段（见 ArchiveEngine.buildSeries），不重复存
                        name = path.substringAfterLast('/'),
                        isDir = f[1] == "1",
                        pageCount = f[2].toIntOrNull() ?: 1,
                        order = f[3].toIntOrNull() ?: out.size
                    )
                )
            } catch (e: Exception) {
                // 坏条目跳过，剩余条目仍有意义
            }
        }
        return out
    }
}

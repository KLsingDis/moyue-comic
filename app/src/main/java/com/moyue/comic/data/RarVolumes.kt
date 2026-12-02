package com.moyue.comic.data

import com.moyue.comic.App
import java.io.File

/**
 * RAR 分卷识别。
 *
 * **不再做字节拼接**——实测（junrar 7.5.5 + 官方分卷样本）证明拼接是错的方向：
 *  1. 每卷都自带 `MarkHead + MainHead`，直接首尾相连会把头部字节插进数据流；
 *  2. 拼接后 `getFileHeaders()` 仍然只列**首卷**的条目，后续卷的文件全部消失；
 *  3. 拼接体的跨卷条目解压直接失败（junrar 会按 part1→part2 规则去找一个不存在的文件）。
 *
 * 正确做法是「每卷各自打开、各自列条目、按 splitBefore 去重合并」，见 [RarEngine.open]。
 * 这里只负责：识别一套分卷命名、按顺序把文件找齐。
 *
 * 三套命名（都由 WinRAR 产生，真实世界里都会遇到）：
 *  - **OLD**：`name.rar` + `name.r00` + `name.r01` …
 *  - **NEW**：`name.part1.rar` + `name.part2.rar` …（RAR4 的 part 式与 RAR5 共用这套名字，
 *    所以命名只能提示「可能是分卷」，具体能不能读由 [RarEngine] 按签名判断）
 *  - **NUM**：`name.000.rar` + `name.001.rar` …（WinRAR `-vn` 的数字编号）
 */
object RarVolumes {

    enum class Kind { NONE, OLD, NEW, NUM }

    data class Vol(
        val kind: Kind,
        /** 0 = 首卷；>0 = 后续卷 */
        val index: Int,
        val base: String,
        val parts: List<File>
    )

    private const val MAX_VOLUMES = 200

    private val OLD_PART = Regex("^(.*)\\.r(\\d{2,3})$", RegexOption.IGNORE_CASE)
    private val NEW_PART = Regex("^(.*)\\.part(\\d+)\\.(rar|cbr)$", RegexOption.IGNORE_CASE)
    private val NUM_PART = Regex("^(.*)\\.(\\d{3})\\.(rar|cbr)$", RegexOption.IGNORE_CASE)
    private val R_PART_EXT = Regex("^r\\d{2,3}$")

    // ---------------- 识别 ----------------

    /** 是否为「非首卷」的文件名（`.r00`、`part2.rar`、`.001.rar`）——这些不该单独入库 */
    fun isVolumePartName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (R_PART_EXT.matches(ext)) return true
        NEW_PART.matchEntire(name)?.let { m ->
            return (m.groupValues[2].toIntOrNull() ?: 1) > 1
        }
        NUM_PART.matchEntire(name)?.let { m ->
            return (m.groupValues[2].toIntOrNull() ?: 0) > 0
        }
        return false
    }

    fun isVolumePart(f: File): Boolean = isVolumePartName(f.name)

    /** 这套文件属于哪种分卷命名；`.rar/.cbr` 裸名要看过邻居才知道 */
    fun inspect(file: File): Vol {
        val name = file.name
        val parent = file.parentFile

        NEW_PART.matchEntire(name)?.let { m ->
            val idx = m.groupValues[2].toIntOrNull() ?: 1
            val base = m.groupValues[1]
            val parts = collectByNumber(parent, base, from = 1, sep = ".part", suffixes = listOf(".rar", ".cbr"))
            return Vol(Kind.NEW, idx - 1, base, parts)
        }
        NUM_PART.matchEntire(name)?.let { m ->
            val idx = m.groupValues[2].toIntOrNull() ?: 0
            val base = m.groupValues[1]
            val parts = collectNum(parent, base)
            return Vol(Kind.NUM, idx, base, parts)
        }
        OLD_PART.matchEntire(name)?.let { m ->
            val idx = (m.groupValues[2].toIntOrNull() ?: 0) + 1
            val base = m.groupValues[1]
            return Vol(Kind.OLD, idx, base, collectOld(parent, base))
        }
        if (ArchiveEngine.extName(name) in setOf("rar", "cbr")) {
            val base = name.substringBeforeLast('.')
            val parts = collectOld(parent, base)
            return if (parts.size > 1) Vol(Kind.OLD, 0, base, parts)
            else Vol(Kind.NONE, 0, base, emptyList())
        }
        return Vol(Kind.NONE, 0, name.substringBeforeLast('.', name), emptyList())
    }

    /** 按顺序返回全体卷；识别不出分卷就是它自己 */
    fun volumesOf(file: File): List<File> {
        val v = inspect(file)
        return if (v.parts.isEmpty()) listOf(file) else v.parts
    }

    /** 首卷（分卷的入口）。非首卷传进来也返回首卷，让阅读器总能从正确的位置开始 */
    fun firstVolume(file: File): File = volumesOf(file).first()

    // ---------------- 收集 ----------------

    private fun lowerIndex(dir: File?): Map<String, File> {
        if (dir == null || !dir.isDirectory) return emptyMap()
        val files = try { dir.listFiles() } catch (e: Exception) { null } ?: return emptyMap()
        val m = HashMap<String, File>(files.size)
        for (f in files) if (f.isFile) m[f.name.lowercase()] = f
        return m
    }

    /** `name.rar` + `name.r00..r99` */
    private fun collectOld(dir: File?, base: String): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        val lower = lowerIndex(dir)
        val out = ArrayList<File>()
        // 首卷可能叫 .rar 或 .cbr
        val main = lower[(base + ".rar").lowercase()] ?: lower[(base + ".cbr").lowercase()] ?: return emptyList()
        out.add(main)
        var i = 0
        while (i <= 99 && out.size < MAX_VOLUMES) {
            val suffix = ".r" + (if (i < 10) "0$i" else "$i")
            val hit = lower[(base + suffix).lowercase()] ?: break
            out.add(hit)
            i++
        }
        return out
    }

    /** `name.part1.rar` … 或 `name.000.rar` …：都是「前缀 + 序号 + 后缀」 */
    private fun collectByNumber(
        dir: File?, base: String, from: Int, sep: String, suffixes: List<String>
    ): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        val lower = lowerIndex(dir)
        val out = ArrayList<File>()
        var i = from
        while (i < from + MAX_VOLUMES) {
            var hit: File? = null
            for (s in suffixes) {
                hit = lower[(base + sep + i + s).lowercase()]
                if (hit != null) break
            }
            if (hit == null) break
            out.add(hit)
            i++
        }
        return out
    }

    /** `name.000.rar` + `name.001.rar` …（三位数补零） */
    private fun collectNum(dir: File?, base: String): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        val lower = lowerIndex(dir)
        val out = ArrayList<File>()
        var i = 0
        while (i < MAX_VOLUMES) {
            val num = String.format("%03d", i)
            val hit = lower[(base + "." + num + ".rar").lowercase()]
                ?: lower[(base + "." + num + ".cbr").lowercase()]
                ?: break
            out.add(hit)
            i++
        }
        return out
    }

    // ---------------- 旧版遗留 ----------------

    /**
     * 老版本把分卷拼进 `cacheDir/rar_join`（上限 1 GB）。拼接方案已废弃，
     * 这里只剩「读出来让用户清掉」和「清掉」，避免那批缓存永远占着空间。
     */
    fun cacheBytes(): Long {
        val ctx = App.ctxOrNull() ?: return 0
        val dir = File(ctx.cacheDir, "rar_join")
        return (dir.listFiles() ?: emptyArray()).sumOf { it.length() }
    }

    fun clearCache() {
        val ctx = App.ctxOrNull() ?: return
        (File(ctx.cacheDir, "rar_join").listFiles() ?: emptyArray()).forEach {
            try { it.delete() } catch (e: Exception) { }
        }
    }
}

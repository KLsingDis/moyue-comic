package com.moyue.comic.data

import java.io.File

/**
 * 扫描过滤：把用户不想在书架看到的文件夹整棵剪掉。
 *
 * 名单条目存 `(root, key)`：`root` 是当前书库根（文件绝对路径 / SAF tree uri），
 * `key` 是被排除目录的身份（文件绝对路径 / SAF document uri）。
 * 带上 `root` 之后「是否生效」就是一次字符串相等比较，换书库根时旧条目自然失效，
 * 不依赖 SAF provider 的前缀实现。
 *
 * 这里全部是纯 JVM 逻辑（不碰 Android API），便于单测。
 */
object ScanFilter {

    data class Entry(val root: String, val key: String)

    /** 去掉末尾 `/`；路径与 uri 都不含换行，所以用换行做编码分隔符 */
    fun normalize(path: String): String {
        var p = path.trim()
        while (p.length > 1 && p.endsWith('/')) p = p.substring(0, p.length - 1)
        return p
    }

    fun encode(root: String, key: String): String = normalize(root) + "\n" + normalize(key)

    /** 坏数据返回 null，绝不抛异常（SharedPreferences 里可能留着旧版本或手改过的值） */
    fun decode(raw: String): Entry? {
        val i = raw.indexOf('\n')
        if (i <= 0 || i >= raw.length - 1) return null
        val root = normalize(raw.substring(0, i))
        val key = normalize(raw.substring(i + 1))
        if (root.isEmpty() || key.isEmpty()) return null
        return Entry(root, key)
    }

    /** 当前根下真正生效的 key；`key == root` 视为无效（浏览页无法排除根） */
    fun effective(entries: List<Entry>, root: String): Set<String> {
        val r = normalize(root)
        if (r.isEmpty()) return emptySet()
        return entries.asSequence()
            .filter { it.root == r && it.key != r }
            .map { it.key }
            .toSet()
    }

    /** 扫描签名用摘要：排序后哈希，与 StringSet 的迭代顺序无关 */
    fun digest(keys: Set<String>): String {
        if (keys.isEmpty()) return "-"
        return ArchiveEngine.sha1(keys.sorted().joinToString("\u0000")).take(8)
    }

    /**
     * key 是否等于 ancestor 或位于其下。
     *
     * 文件路径用 `/` 做边界，SAF uri 还可能是 `%2F`（编码后的斜杠），
     * 所以分隔符集合放宽到 `/ % ? #`；`/a/bc` 不会被当成 `/a/b` 的后代。
     */
    fun isDescendant(key: String, ancestor: String): Boolean {
        val k = normalize(key)
        val a = normalize(ancestor)
        if (k == a) return true
        if (a.isEmpty() || !k.startsWith(a)) return false
        if (k.length <= a.length) return false
        val next = k[a.length]
        return if (a.startsWith("content://")) {
            next == '/' || next == '%' || next == '?' || next == '#'
        } else {
            next == '/'
        }
    }

    /** 设置页展示名：尽量相对当前根，跨根时退回绝对路径 */
    fun label(key: String, root: String): String {
        val k = normalize(key)
        if (!k.startsWith("content://")) {
            val r = normalize(root)
            if (r.isNotEmpty() && !r.startsWith("content://") && k.startsWith("$r/")) {
                return k.substring(r.length + 1)
            }
            return k
        }
        val rel = safPath(k)
        val rootRel = safPath(normalize(root))
        if (rootRel.isNotEmpty() && rel.startsWith("$rootRel/")) {
            return rel.substring(rootRel.length + 1)
        }
        return rel.ifEmpty { k.substringAfterLast('/') }
    }

    /** 文件模式判断路径是否还存在；SAF 不做 provider 查询，返回 null */
    fun missing(key: String): Boolean? {
        val k = normalize(key)
        if (k.startsWith("content://")) return null
        return !File(k).exists()
    }

    /**
     * SAF uri → 可读路径（`primary:Comics/其他项目` → `Comics/其他项目`）。
     *
     * 自己做百分号解码：`URLDecoder` 会把 `+` 当成空格，而漫画文件名里 `+` 很常见。
     */
    private fun safPath(uri: String): String {
        if (uri.isEmpty()) return ""
        val raw = when {
            uri.contains("/document/") -> uri.substringAfterLast("/document/")
            uri.contains("/tree/") -> uri.substringAfterLast("/tree/")
            else -> uri
        }
        val decoded = percentDecode(raw)
        val i = decoded.indexOf(':')
        return if (i >= 0) decoded.substring(i + 1) else decoded
    }

    private fun percentDecode(s: String): String {
        if (!s.contains('%')) return s
        return try {
            // 先把 `+` 换成显式编码：URLDecoder 默认会把 `+` 当空格，
            // 而漫画目录名里 `+` 很常见。解码按 UTF-8 出字节，中文不会拆坏。
            java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        } catch (e: Exception) {
            s
        }
    }
}

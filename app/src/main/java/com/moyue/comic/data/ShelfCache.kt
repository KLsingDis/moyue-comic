package com.moyue.comic.data

import android.content.Context
import com.moyue.comic.model.VirtualSeries
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 书架扫描快照的落盘缓存（冷启动先画快照，再后台重扫）。
 *
 * 放在 `filesDir` 而不是 `cacheDir`：快照只有几十 KB，系统清缓存时把它一起清掉
 * 就退回「每次开机等几秒」；而它坏了/过期了也只是多扫一次，不影响正确性。
 *
 * 写入走临时文件 + rename，进程在中途被杀不会留下半截快照。
 * 读失败（损坏、签名不匹配、权限异常）一律返回 null，调用方走真实扫描。
 */
object ShelfCache {

    private const val FILE = "shelf_snapshot"

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    fun load(ctx: Context, sig: String): List<VirtualSeries>? {
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) return null
        return try {
            val text = GZIPInputStream(FileInputStream(f)).use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }
            ShelfCodec.decode(text, sig)
        } catch (e: Exception) {
            null
        }
    }

    fun save(ctx: Context, sig: String, list: List<VirtualSeries>) {
        val dst = file(ctx)
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        try {
            GZIPOutputStream(FileOutputStream(tmp)).use { out ->
                OutputStreamWriter(out, Charsets.UTF_8).use { it.write(ShelfCodec.encode(sig, list)) }
            }
            if (!tmp.renameTo(dst)) {
                // Windows/部分文件系统上 rename 覆盖已存在文件会失败，先删再改名
                dst.delete()
                if (!tmp.renameTo(dst)) tmp.delete()
            }
        } catch (e: Exception) {
            try { tmp.delete() } catch (ignored: Exception) { }
        }
    }

    fun clear(ctx: Context) {
        try { file(ctx).delete() } catch (e: Exception) { }
        try { File(ctx.filesDir, "$FILE.tmp").delete() } catch (e: Exception) { }
    }
}

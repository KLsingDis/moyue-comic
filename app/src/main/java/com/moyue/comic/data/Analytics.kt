package com.moyue.comic.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地埋点。
 *
 * 与 PRD 第 8 节一致的红线：**全程不联网、不上传**。事件只追加到应用私有目录的一行一条 JSON，
 * 用户主动点「导出诊断日志」才会生成一个可分享文件。
 *
 * 防泄漏设计：只接受白名单字段（格式、页号、耗时、模式等枚举/数值），
 * 即使调用方误传文件名或路径，也会在入口被丢弃。
 */
object Analytics {

    private const val FILE = "events.log"
    private const val MAX_BYTES = 512 * 1024

    /** 允许落盘的字段名 */
    private val ALLOWED = setOf(
        "fmt", "pages", "mode", "ms", "ok", "kind", "index", "n",
        "ratio", "from", "to", "src", "reason", "cache", "solid", "total"
    )

    private val fmtTime = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    fun enabled(ctx: Context): Boolean = Prefs.analytics(ctx)

    fun log(ctx: Context, event: String, vararg params: Pair<String, Any?>) {
        if (!enabled(ctx)) return
        try {
            val o = JSONObject()
            o.put("t", System.currentTimeMillis())
            o.put("e", event)
            for ((k, v) in params) {
                if (k !in ALLOWED || v == null) continue
                when (v) {
                    is Boolean, is Int, is Long, is Float, is Double -> o.put(k, v)
                    else -> o.put(k, v.toString().take(24))
                }
            }
            val line = o.toString() + "\n"
            val f = file(ctx)
            if (f.exists() && f.length() + line.length > MAX_BYTES) rotate(f)
            f.appendText(line)
        } catch (e: Exception) {
            // 埋点绝不能影响主流程
        }
    }

    private fun rotate(f: File) {
        try {
            val old = File(f.parentFile, "$FILE.1")
            if (old.exists()) old.delete()
            f.renameTo(old)
        } catch (e: Exception) { }
    }

    /** 行数（设置页展示用） */
    fun lineCount(ctx: Context): Int = try {
        val f = file(ctx)
        if (!f.exists()) 0 else f.readLines().count { it.isNotBlank() }
    } catch (e: Exception) {
        0
    }

    /** 导出到外部私有目录，返回可分享的文件 */
    fun export(ctx: Context): File? {
        return try {
            val src = file(ctx)
            if (!src.exists() || src.length() == 0L) return null
            val dir = ctx.getExternalFilesDir("diag") ?: return null
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dst = File(dir, "moyue-diag-$stamp.log")
            src.copyTo(dst, overwrite = true)
            dst
        } catch (e: Exception) {
            null
        }
    }

    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
            File(ctx.filesDir, "$FILE.1").delete()
        } catch (e: Exception) { }
    }
}

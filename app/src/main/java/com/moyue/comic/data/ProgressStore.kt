package com.moyue.comic.data

import android.content.Context
import com.moyue.comic.model.WorkProgress
import org.json.JSONObject

/**
 * 统一进度存储。
 *
 * 唯一存储 = 一张 (sourcePackageId, key) -> {p, t, u} 表：
 *  - 作品级：key = seriesId，p = 当前页序号（1-based），t = 总页数
 *  - 条目级：key = "e:" + entryPath，标记该条目已读（p=t=1）
 *
 * 作品视图与包内文件树视图共用同一张表，因此两条入口读写不会产生第二份进度。
 */
object ProgressStore {
    private const val NAME = "moyue_progress"
    private const val KEY_JSON = "progress_json"

    private var cache: JSONObject? = null
    private var loaded = false

    @Synchronized
    private fun data(c: Context): JSONObject {
        if (!loaded) {
            val raw = c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(KEY_JSON, null)
            cache = try {
                if (raw.isNullOrEmpty()) JSONObject() else JSONObject(raw)
            } catch (e: Exception) {
                JSONObject()
            }
            loaded = true
        }
        return cache ?: JSONObject()
    }

    @Synchronized
    private fun persist(c: Context, sync: Boolean = false) {
        val sp = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val json = data(c).toString()
        // sync=true 走 commit()：覆盖安装 / 杀进程时 apply() 的异步写可能永远落不了盘，
        // 而进度丢了用户是能直接看出来的（「明明看到第 30 页，重装回来是第 1 页」）。
        if (sync) sp.edit().putString(KEY_JSON, json).commit()
        else sp.edit().putString(KEY_JSON, json).apply()
    }

    private fun workKey(pkg: String, seriesId: String) = "w:$pkg:$seriesId"
    private fun entryKey(pkg: String, entryPath: String) = "e:$pkg:$entryPath"

    @Synchronized
    fun getWork(c: Context, pkg: String, seriesId: String): WorkProgress? {
        val o = data(c).optJSONObject(workKey(pkg, seriesId)) ?: return null
        return WorkProgress(
            pageIndex = o.optInt("p", 0),
            totalPages = o.optInt("t", 0),
            updatedAt = o.optLong("u", 0L),
            segIndex = o.optInt("s", 0)
        )
    }

    @Synchronized
    fun setWork(
        c: Context,
        pkg: String,
        seriesId: String,
        pageIndex: Int,
        total: Int,
        segIndex: Int = 0,
        sync: Boolean = false
    ) {
        val o = JSONObject()
        o.put("p", pageIndex)
        o.put("t", total)
        // 「s」= 适应宽度分页的段号（0 基）。旧版本没有这个键，读出来是 0。
        o.put("s", segIndex.coerceAtLeast(0))
        o.put("u", System.currentTimeMillis())
        data(c).put(workKey(pkg, seriesId), o)
        persist(c, sync)
    }

    @Synchronized
    fun markEntryRead(c: Context, pkg: String, entryPath: String, sync: Boolean = false) {
        val o = JSONObject()
        o.put("p", 1)
        o.put("t", 1)
        o.put("u", System.currentTimeMillis())
        data(c).put(entryKey(pkg, entryPath), o)
        persist(c, sync)
    }

    @Synchronized
    fun isEntryRead(c: Context, pkg: String, entryPath: String): Boolean =
        data(c).has(entryKey(pkg, entryPath))

    /** 清掉作品进度（书架「重置进度」/「标记未读」用），不动包内条目已读标记 */
    @Synchronized
    fun clearWork(c: Context, pkg: String, seriesId: String, sync: Boolean = false) {
        if (data(c).remove(workKey(pkg, seriesId)) != null) persist(c, sync)
    }

    /**
     * 删除整个包（磁盘文件真的被删了）时清掉它的全部记录。
     *
     * packageId 是 16 位十六进制，不含冒号，所以 `w:<pkg>:` / `e:<pkg>:` 前缀不会误伤别的包。
     * 走 `commit()`：文件已经删了，进度留下就是脏数据。
     */
    @Synchronized
    fun clearPackage(c: Context, pkg: String, sync: Boolean = true) {
        val obj = data(c)
        val dead = ArrayList<String>()
        for (k in obj.keys()) {
            if (k.startsWith("w:$pkg:") || k.startsWith("e:$pkg:")) dead.add(k)
        }
        if (dead.isEmpty()) return
        dead.forEach { obj.remove(it) }
        persist(c, sync)
    }
}

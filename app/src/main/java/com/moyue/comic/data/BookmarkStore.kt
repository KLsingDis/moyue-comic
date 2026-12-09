package com.moyue.comic.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书签：按作品存一组页码（1-based）。
 *
 * 与 [ProgressStore] 分开存，理由很简单：进度只有一条（读到最后改哪条），
 * 书签是**一组**，塞进同一张表要额外编码，读写都更容易出错。
 * 键沿用 `packageId + seriesId`，与进度表保持同一套身份，不会串书。
 */
object BookmarkStore {
    private const val NAME = "moyue_bookmarks"
    private const val KEY_JSON = "bookmarks_json"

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
        val sp = c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_JSON, data(c).toString())
        if (sync) sp.commit() else sp.apply()
    }

    private fun key(pkg: String, seriesId: String) = "$pkg:$seriesId"

    /** 已收藏页码，升序；没有就是空表 */
    @Synchronized
    fun list(c: Context, pkg: String, seriesId: String): List<Int> {
        val arr = data(c).optJSONArray(key(pkg, seriesId)) ?: return emptyList()
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optInt(i, 0)
            if (v > 0) out.add(v)
        }
        out.sort()
        return out
    }

    @Synchronized
    fun contains(c: Context, pkg: String, seriesId: String, page: Int): Boolean =
        list(c, pkg, seriesId).contains(page)

    /** 切换收藏状态，返回切换后「是否已收藏」 */
    @Synchronized
    fun toggle(c: Context, pkg: String, seriesId: String, page: Int): Boolean {
        if (page <= 0) return false
        val cur = list(c, pkg, seriesId).toMutableList()
        val nowBookmarked = if (cur.contains(page)) {
            cur.remove(page)
            false
        } else {
            cur.add(page)
            cur.sort()
            true
        }
        val arr = JSONArray()
        cur.forEach { arr.put(it) }
        if (cur.isEmpty()) data(c).remove(key(pkg, seriesId))
        else data(c).put(key(pkg, seriesId), arr)
        persist(c)
        return nowBookmarked
    }

    @Synchronized
    fun clear(c: Context, pkg: String, seriesId: String) {
        if (data(c).remove(key(pkg, seriesId)) != null) persist(c)
    }

    /** 磁盘上的包被删除后，清掉该包所有作品的书签 */
    @Synchronized
    fun clearPackage(c: Context, pkg: String) {
        val obj = data(c)
        val dead = obj.keys().asSequence().filter { it.startsWith("$pkg:") }.toList()
        if (dead.isEmpty()) return
        dead.forEach { obj.remove(it) }
        persist(c, sync = true)
    }
}

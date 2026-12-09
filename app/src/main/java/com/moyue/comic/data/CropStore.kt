package com.moyue.comic.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 按书裁边配置（1.4.0）：档位 / 留白 / 四作用域手动框。
 *
 * 仿 [BookmarkStore]：独立 SharedPreferences + 单 JSON + 内存缓存 + @Synchronized，
 * 键沿用 `packageId:seriesId`，与进度/书签同一套身份，不串书。
 * 两点不同：
 *  1. **写走 commit()**：用户手动调框是显式投入，丢了他能直接看出来
 *     （与进度丢页同族），不能像书签那样 apply() 赌后台写盘；
 *  2. 读路径只查内存缓存（翻页零 IO），分辨率数学全部委托纯 JVM 的 [CropConfig]。
 *
 * schema（字段全可选，缺 lvl = 跟随全局，缺 mar = 0，缺框 = 无手动）：
 * ```
 * { "lvl": "conservative", "mar": 10,
 *   "all": [l,t,r,b], "odd": [...], "even": [...],
 *   "p": { "12": [l,t,r,b] } }
 * ```
 * 框是整页比例（右/下开区间，见 [CropConfig]）。整条 JSON 损坏 → 丢弃回退全局，
 * 不崩溃（与 BookmarkStore 同纪律）。
 */
object CropStore {
    private const val NAME = "moyue_crop"
    private const val KEY_JSON = "crop_json"

    /** 作用域：仅本页（键在 `p` 子对象里，按 1-based 页码） */
    const val SCOPE_PAGE = CropConfig.SCOPE_PAGE
    const val SCOPE_ALL = CropConfig.SCOPE_ALL
    const val SCOPE_ODD = CropConfig.SCOPE_ODD
    const val SCOPE_EVEN = CropConfig.SCOPE_EVEN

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
    private fun persist(c: Context) {
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_JSON, data(c).toString())
            .commit()
    }

    private fun key(pkg: String, seriesId: String) = "$pkg:$seriesId"

    /** 本书条目；不存在或损坏（不是 JSONObject）都返回 null → 回退全局 */
    private fun entry(c: Context, pkg: String, seriesId: String): JSONObject? =
        data(c).optJSONObject(key(pkg, seriesId))

    private fun readRect(arr: JSONArray?): FloatArray? {
        if (arr == null || arr.length() != 4) return null
        val out = FloatArray(4)
        for (i in 0 until 4) {
            val v = arr.optDouble(i, Double.NaN)
            if (v.isNaN()) return null
            out[i] = v.toFloat()
        }
        return out
    }

    private fun writeRect(arr: FloatArray): JSONArray {
        val out = JSONArray()
        for (v in arr) out.put(v.toDouble())
        return out
    }

    /**
     * 按页解析生效配置（优先链见 [CropConfig.resolve]）。
     * 翻页 / 预取路径调用：只查内存缓存，O(1) 零 IO。
     *
     * @param page 1-based 页码
     */
    @Synchronized
    fun resolve(
        c: Context,
        pkg: String,
        seriesId: String,
        page: Int,
        global: PixelMath.CropLevel
    ): CropConfig.Resolved {
        val e = entry(c, pkg, seriesId)
            ?: return CropConfig.Resolved(global, 0, null)
        return CropConfig.resolve(
            page = page,
            global = global,
            lvlCode = if (e.has("lvl")) e.optString("lvl") else null,
            marginPct = e.optInt("mar", 0),
            pageRect = readRect(e.optJSONObject(SCOPE_PAGE)?.optJSONArray(page.toString())),
            oddRect = readRect(e.optJSONArray(SCOPE_ODD)),
            evenRect = readRect(e.optJSONArray(SCOPE_EVEN)),
            allRect = readRect(e.optJSONArray(SCOPE_ALL))
        )
    }

    /** 本书是否已有单页手动框（本书对话框据此显示「恢复本页自动」） */
    @Synchronized
    fun hasPageRect(c: Context, pkg: String, seriesId: String, page: Int): Boolean {
        val e = entry(c, pkg, seriesId) ?: return false
        return readRect(e.optJSONObject(SCOPE_PAGE)?.optJSONArray(page.toString())) != null
    }

    /**
     * 本书档位 code；null = 跟随全局。
     * 对话框展示用：必须与 [resolve] 的结果区分开 ——「跟随全局」和「关」
     * 解析后可能都是 OFF，但 UI 上是两个不同的 chip。
     */
    @Synchronized
    fun bookLevelCode(c: Context, pkg: String, seriesId: String): String? {
        val e = entry(c, pkg, seriesId) ?: return null
        return if (e.has("lvl")) e.optString("lvl") else null
    }

    /** 本书留白百分比；缺省 0（对话框展示用） */
    @Synchronized
    fun bookMarginPct(c: Context, pkg: String, seriesId: String): Int =
        entry(c, pkg, seriesId)?.optInt("mar", 0) ?: 0

    /**
     * 存本书档位 / 留白。[lvlCode] null = 跟随全局（删字段）；
     * 留白 0 也删字段，保持「缺省即跟随」的 schema 语义。
     */
    @Synchronized
    fun setBook(c: Context, pkg: String, seriesId: String, lvlCode: String?, marginPct: Int) {
        val k = key(pkg, seriesId)
        val e = entry(c, pkg, seriesId) ?: JSONObject()
        if (lvlCode == null) e.remove("lvl") else e.put("lvl", lvlCode)
        if (marginPct <= 0) e.remove("mar") else e.put("mar", marginPct.coerceAtMost(100))
        putEntry(c, k, e)
    }

    /**
     * 存某作用域手动框。[rect] null 或整页 `[0,0,1,1]` = 删除该框记录
     * （「整页」按钮与「恢复自动」共用此出口）。
     *
     * @param scope [SCOPE_PAGE] / [SCOPE_ALL] / [SCOPE_ODD] / [SCOPE_EVEN]
     * @param page 1-based；仅 [SCOPE_PAGE] 用到
     */
    @Synchronized
    fun setRect(
        c: Context,
        pkg: String,
        seriesId: String,
        scope: String,
        page: Int,
        rect: FloatArray?
    ) {
        val k = key(pkg, seriesId)
        val e = entry(c, pkg, seriesId) ?: JSONObject()
        val fullPage = rect != null && rect.size >= 4 &&
            rect[0] == 0f && rect[1] == 0f && rect[2] == 1f && rect[3] == 1f
        if (rect == null || fullPage) {
            if (scope == SCOPE_PAGE) {
                val p = e.optJSONObject(SCOPE_PAGE)
                if (p != null) {
                    p.remove(page.toString())
                    if (p.length() == 0) e.remove(SCOPE_PAGE) else e.put(SCOPE_PAGE, p)
                }
            } else {
                e.remove(scope)
            }
        } else {
            val cleaned = CropConfig.clampFractions(rect) ?: return
            if (scope == SCOPE_PAGE) {
                val p = e.optJSONObject(SCOPE_PAGE) ?: JSONObject()
                p.put(page.toString(), writeRect(cleaned))
                e.put(SCOPE_PAGE, p)
            } else {
                e.put(scope, writeRect(cleaned))
            }
        }
        putEntry(c, k, e)
    }

    /** 删单页框（「恢复本页自动」） */
    @Synchronized
    fun clearPage(c: Context, pkg: String, seriesId: String, page: Int) =
        setRect(c, pkg, seriesId, SCOPE_PAGE, page, null)

    /** 删整条（「清除本书裁边」）：档位 / 留白 / 全部手动框一起回退全局 */
    @Synchronized
    fun clear(c: Context, pkg: String, seriesId: String) {
        if (data(c).remove(key(pkg, seriesId)) != null) persist(c)
    }

    /** 磁盘上的包被删除后，清掉该包所有作品的裁边配置 */
    @Synchronized
    fun clearPackage(c: Context, pkg: String) {
        val obj = data(c)
        val dead = obj.keys().asSequence().filter { it.startsWith("$pkg:") }.toList()
        if (dead.isEmpty()) return
        dead.forEach { obj.remove(it) }
        persist(c)
    }

    /** 空条目不落盘：整条没有任何字段时直接删键，回到「跟随全局」 */
    private fun putEntry(c: Context, k: String, e: JSONObject) {
        if (e.length() == 0) data(c).remove(k) else data(c).put(k, e)
        persist(c)
    }
}

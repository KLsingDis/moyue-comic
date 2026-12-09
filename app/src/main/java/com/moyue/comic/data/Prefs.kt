package com.moyue.comic.data

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * 设置项。
 * - libraryRoot 可能是普通目录路径，也可能是 SAF tree uri（以 content:// 开头）
 */
object Prefs {
    private const val NAME = "moyue_prefs"
    private const val K_VIRTUAL_SERIES = "virtual_series"
    private const val K_THRESHOLD = "split_threshold"
    private const val K_ROOT = "library_root"
    private const val K_GRID = "grid_mode"
    private const val K_SAF_TREE = "saf_tree_uri"
    private const val K_ANALYTICS = "analytics_local"
    private const val K_LAZY_IMPORT = "saf_lazy_import"
    private const val K_REFRESH = "refresh_mode"
    private const val K_FLASH = "refresh_flash"
    private const val K_UI_SCALE = "ui_scale_pct"
    private const val K_CONTRAST = "render_contrast"
    /** 1.3.4 及更早的裁边 key（值是布尔或档位字符串），1.3.5 起不再读取 */
    private const val K_AUTOCROP_LEGACY = "render_autocrop"
    /** 1.3.5 起的新 key：旧 key 里可能存着会裁掉浅色线稿的 "standard"，必须整体作废 */
    private const val K_AUTOCROP = "render_crop_v2"
    private const val K_FIT_MODE = "reader_fit_mode"
    /** 1.3.6 起：锐化档位 off / light / strong，默认 light */
    private const val K_SHARPEN = "render_sharpen"
    /** 2.0 起：高质量线性光面积平均缩小（默认开） */
    private const val K_HQ_SCALE = "render_hq_scale"
    /** 2.0 起：阅读方向（false = 左开 / 普通，true = 右开 / 日漫） */
    private const val K_RTL_READ = "reader_rtl"
    /** 2.0 起：音量键翻页（默认开） */
    private const val K_VOLUME_TURN = "reader_volume_turn"
    /** M1 起：双页宽图自动拆分（默认开） */
    private const val K_SPLIT_SPREAD = "reader_split_spread"
    /** M2 起：书架排序（title / recent）与状态筛选（all / reading / unread / finished） */
    private const val K_SHELF_SORT = "shelf_sort"
    private const val K_SHELF_FILTER = "shelf_filter"
    private const val K_PINNED = "shelf_pinned"
    private const val K_HIDDEN = "shelf_hidden"
    /** 被排除的文件夹，条目编码为 `root\nkey`（见 [ScanFilter]） */
    private const val K_EXCLUDED_DIRS = "shelf_excluded_dirs"

    /** 页面适配：整页适应（默认）/ 适应宽度 */
    const val FIT_PAGE = "page"
    const val FIT_WIDTH = "width"

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun virtualSeries(c: Context): Boolean = sp(c).getBoolean(K_VIRTUAL_SERIES, true)
    fun setVirtualSeries(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_VIRTUAL_SERIES, v).apply()
    }

    fun threshold(c: Context): String = sp(c).getString(K_THRESHOLD, "medium") ?: "medium"
    fun setThreshold(c: Context, v: String) {
        sp(c).edit().putString(K_THRESHOLD, v).apply()
    }

    fun gridMode(c: Context): Boolean = sp(c).getBoolean(K_GRID, true)
    fun setGridMode(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_GRID, v).apply()
    }

    /** SAF 单目录授权记录（tree uri） */
    fun safTreeUri(c: Context): String = sp(c).getString(K_SAF_TREE, "") ?: ""
    fun setSafTreeUri(c: Context, v: String) {
        sp(c).edit().putString(K_SAF_TREE, v).apply()
    }

    /** 本地使用统计（纯本地，不联网） */
    fun analytics(c: Context): Boolean = sp(c).getBoolean(K_ANALYTICS, true)
    fun setAnalytics(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_ANALYTICS, v).apply()
    }

    /**
     * SAF 按需导入（默认开）。
     * 开：首扫只读元数据，点开某包才导入 → 书架秒开
     * 关：首扫全量导入 → 书架一次到位，但首次很慢
     */
    fun lazyImport(c: Context): Boolean = sp(c).getBoolean(K_LAZY_IMPORT, true)
    fun setLazyImport(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_LAZY_IMPORT, v).apply()
    }

    /** 墨水屏全刷策略：off / n10 / n6 / each */
    fun refreshMode(c: Context): String = sp(c).getString(K_REFRESH, "n6") ?: "n6"
    fun setRefreshMode(c: Context, v: String) {
        sp(c).edit().putString(K_REFRESH, v).apply()
    }

    /** 无厂商全刷接口时，是否用黑白闪屏兜底（默认关，因为闪屏观感强烈） */
    fun flashFallback(c: Context): Boolean = sp(c).getBoolean(K_FLASH, false)
    fun setFlashFallback(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_FLASH, v).apply()
    }

    /**
     * UI 缩放档位（百分比）。0 = 自动（按 xdpi/densityDpi 归一）。
     * 可选 0 / 100 / 115 / 130 / 150。
     */
    fun uiScalePct(c: Context): Int = sp(c).getInt(K_UI_SCALE, 0)
    fun setUiScalePct(c: Context, v: Int) {
        sp(c).edit().putInt(K_UI_SCALE, v).apply()
    }

    /**
     * 阅读器对比度档位（默认「轻度」，见 [PixelMath.ContrastLevel]）。
     *
     * 1.3.1 及更早存的是 boolean（同名 key）。直接 getString 会抛
     * ClassCastException，所以这里显式兜住旧值：true → medium，false → light。
     * 旧 `false` 落到 `light` 而不是 `off`：那一版「关」等于一直发灰，
     * 升级后不该把用户留在同一状态。
     */
    fun contrastLevel(c: Context): PixelMath.ContrastLevel {
        val raw = try {
            sp(c).getString(K_CONTRAST, null)
        } catch (e: ClassCastException) {
            null
        }
        if (raw == null) {
            val legacy = try {
                sp(c).getBoolean(K_CONTRAST, false)
            } catch (e: ClassCastException) {
                false
            }
            return if (legacy) PixelMath.ContrastLevel.MEDIUM else PixelMath.ContrastLevel.LIGHT
        }
        return PixelMath.ContrastLevel.from(raw)
    }

    fun setContrastLevel(c: Context, v: PixelMath.ContrastLevel) {
        sp(c).edit().putString(K_CONTRAST, v.code).apply()
    }

    /**
     * 页面适配方式：`page` 整页适应（默认）/ `width` 适应宽度（上下可拖动）。
     */
    fun fitMode(c: Context): String {
        val v = sp(c).getString(K_FIT_MODE, FIT_PAGE) ?: FIT_PAGE
        return if (v == FIT_WIDTH) FIT_WIDTH else FIT_PAGE
    }

    fun setFitMode(c: Context, v: String) {
        sp(c).edit().putString(K_FIT_MODE, if (v == FIT_WIDTH) FIT_WIDTH else FIT_PAGE).apply()
    }

    /**
     * 阅读器裁边档位（2.0 起默认 [PixelMath.CropLevel.CONSERVATIVE]）。
     * 引入 Crop 3.0 扫描黑线剥离与近邻采样后，保守档已可安全默认开启；
     * 若用户显式选过 "off" 则尊重用户选择；认不出的值仍安全回退到 OFF。
     */
    fun cropLevel(c: Context): PixelMath.CropLevel {
        val raw = try {
            sp(c).getString(K_AUTOCROP, null)
        } catch (e: ClassCastException) {
            null
        }
        if (raw == null) return PixelMath.CropLevel.CONSERVATIVE
        return PixelMath.CropLevel.from(raw)
    }

    fun setCropLevel(c: Context, v: PixelMath.CropLevel) {
        sp(c).edit()
            .putString(K_AUTOCROP, v.code)
            .remove(K_AUTOCROP_LEGACY)
            .apply()
    }

    fun hqScale(c: Context): Boolean = sp(c).getBoolean(K_HQ_SCALE, true)
    fun setHqScale(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_HQ_SCALE, v).apply()
    }

    fun rtlRead(c: Context): Boolean = sp(c).getBoolean(K_RTL_READ, false)
    fun setRtlRead(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_RTL_READ, v).apply()
    }

    fun volumeTurn(c: Context): Boolean = sp(c).getBoolean(K_VOLUME_TURN, true)
    fun setVolumeTurn(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_VOLUME_TURN, v).apply()
    }

    fun splitSpread(c: Context): Boolean = sp(c).getBoolean(K_SPLIT_SPREAD, true)
    fun setSplitSpread(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_SPLIT_SPREAD, v).apply()
    }

    const val SORT_TITLE = "title"
    const val SORT_RECENT = "recent"

    fun shelfSort(c: Context): String =
        if (sp(c).getString(K_SHELF_SORT, SORT_TITLE) == SORT_RECENT) SORT_RECENT else SORT_TITLE

    fun setShelfSort(c: Context, v: String) {
        sp(c).edit().putString(K_SHELF_SORT, if (v == SORT_RECENT) SORT_RECENT else SORT_TITLE).apply()
    }

    const val FILTER_ALL = "all"
    const val FILTER_READING = "reading"
    const val FILTER_UNREAD = "unread"
    const val FILTER_FINISHED = "finished"

    fun shelfFilter(c: Context): String {
        return when (sp(c).getString(K_SHELF_FILTER, FILTER_ALL)) {
            FILTER_READING -> FILTER_READING
            FILTER_UNREAD -> FILTER_UNREAD
            FILTER_FINISHED -> FILTER_FINISHED
            else -> FILTER_ALL
        }
    }

    fun setShelfFilter(c: Context, v: String) {
        sp(c).edit().putString(K_SHELF_FILTER, v).apply()
    }

    /**
     * 锐化档位（1.3.6 起默认 [PixelMath.SharpenLevel.LIGHT]）。
     *
     * 与裁边不同，这里认不出来的值落到「轻」而不是「关」：锐化错了只是观感
     * 偏好，不会吃掉画面，没理由让升级用户突然失去默认收益。
     */
    fun sharpenLevel(c: Context): PixelMath.SharpenLevel {
        val raw = try {
            sp(c).getString(K_SHARPEN, null)
        } catch (e: ClassCastException) {
            null
        }
        return PixelMath.SharpenLevel.from(raw)
    }

    fun setSharpenLevel(c: Context, v: PixelMath.SharpenLevel) {
        sp(c).edit().putString(K_SHARPEN, v.code).apply()
    }

    fun libraryRoot(c: Context): String {
        val v = sp(c).getString(K_ROOT, "") ?: ""
        if (v.isNotEmpty()) return v
        val saf = safTreeUri(c)
        if (saf.isNotEmpty()) return saf
        val comics = File(Environment.getExternalStorageDirectory(), "Comics")
        return if (comics.exists()) comics.absolutePath
        else Environment.getExternalStorageDirectory().absolutePath
    }

    fun setLibraryRoot(c: Context, v: String) {
        sp(c).edit().putString(K_ROOT, v).apply()
    }

    /** 书架置顶的作品（`packageId:seriesId`），置顶的排在最前 */
    fun pinned(c: Context): Set<String> {
        val raw = sp(c).getStringSet(K_PINNED, null) ?: return emptySet()
        return HashSet(raw)
    }

    fun isPinned(c: Context, pkg: String, seriesId: String): Boolean =
        pinned(c).contains("$pkg:$seriesId")

    /** 切换置顶，返回切换后「是否已置顶」 */
    fun togglePinned(c: Context, pkg: String, seriesId: String): Boolean {
        val cur = HashSet(pinned(c))
        val key = "$pkg:$seriesId"
        val nowPinned = if (cur.contains(key)) {
            cur.remove(key)
            false
        } else {
            cur.add(key)
            true
        }
        sp(c).edit().putStringSet(K_PINNED, cur).apply()
        return nowPinned
    }

    /**
     * 书架隐藏的包（按 packageId）。
     *
     * 「删除记录」只删书架可见性，**不动磁盘上的文件** —— 一个阅读器的删除
     * 键把用户几十 GB 的包删了是不可接受的。从浏览页再点同一个包会自动取消隐藏。
     */
    fun hidden(c: Context): Set<String> =
        HashSet(sp(c).getStringSet(K_HIDDEN, null) ?: emptySet())

    fun hide(c: Context, packageId: String) {
        if (packageId.isEmpty()) return
        val cur = HashSet(hidden(c))
        if (cur.add(packageId)) sp(c).edit().putStringSet(K_HIDDEN, cur).apply()
    }

    fun unhide(c: Context, packageId: String) {
        if (packageId.isEmpty()) return
        val cur = HashSet(hidden(c))
        if (cur.remove(packageId)) sp(c).edit().putStringSet(K_HIDDEN, cur).apply()
    }

    /**
     * 磁盘文件被删除后清掉这个包的置顶/隐藏记录。
     * 不清理的话会一直占着置顶键或隐藏名单，用户看不出原因。
     */
    fun forgetPackage(c: Context, packageId: String) {
        if (packageId.isEmpty()) return
        val prefix = "$packageId:"
        val pin = pinned(c).filterNot { it.startsWith(prefix) }.toHashSet()
        val hid = hidden(c).filterNot { it == packageId }.toHashSet()
        sp(c).edit()
            .putStringSet(K_PINNED, pin)
            .putStringSet(K_HIDDEN, hid)
            .commit()
    }

    /** 当前书库根是否为 SAF 授权目录 */
    fun isSafLibrary(c: Context): Boolean = SafScanner.isSafRoot(libraryRoot(c))

    // ---------------- 扫描过滤：已排除的文件夹 ----------------

    fun excludedDirs(c: Context): List<ScanFilter.Entry> {
        val raw = sp(c).getStringSet(K_EXCLUDED_DIRS, null) ?: return emptyList()
        val out = ArrayList<ScanFilter.Entry>(raw.size)
        for (s in raw) {
            val e = ScanFilter.decode(s) ?: continue
            if (out.none { it.root == e.root && it.key == e.key }) out.add(e)
        }
        return out
    }

    /**
     * 排除一个目录。父目录已经覆盖的后代条目会被删掉，避免名单里堆冗余项。
     * 写用 `commit()`：这是低频显式动作，进程立刻被杀也不能丢。
     */
    fun addExcludedDir(c: Context, root: String, key: String) {
        val r = ScanFilter.normalize(root)
        val k = ScanFilter.normalize(key)
        if (r.isEmpty() || k.isEmpty() || k == r) return
        val cur = excludedDirs(c)
            .filterNot { it.root == r && ScanFilter.isDescendant(it.key, k) }
            .toMutableList()
        if (cur.none { it.root == r && it.key == k }) cur.add(ScanFilter.Entry(r, k))
        writeExcluded(c, cur)
    }

    fun removeExcludedDir(c: Context, root: String, key: String) {
        val r = ScanFilter.normalize(root)
        val k = ScanFilter.normalize(key)
        val cur = excludedDirs(c).filterNot { it.root == r && it.key == k }
        writeExcluded(c, cur)
    }

    fun clearExcludedDirs(c: Context) {
        sp(c).edit().remove(K_EXCLUDED_DIRS).commit()
    }

    /** 当前根下真正生效的 key 集合（已剔除 root 自身） */
    fun excludedKeysFor(c: Context, root: String): Set<String> =
        ScanFilter.effective(excludedDirs(c), root)

    private fun writeExcluded(c: Context, list: List<ScanFilter.Entry>) {
        if (list.isEmpty()) {
            sp(c).edit().remove(K_EXCLUDED_DIRS).commit()
            return
        }
        val set = HashSet<String>(list.size)
        for (e in list) set.add(ScanFilter.encode(e.root, e.key))
        sp(c).edit().putStringSet(K_EXCLUDED_DIRS, set).commit()
    }
}

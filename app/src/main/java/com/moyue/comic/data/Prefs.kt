package com.moyue.comic.data

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * 设置项。
 * - U3 开关 enter_archive_tree 默认 true（点压缩包进包内文件树）
 * - libraryRoot 可能是普通目录路径，也可能是 SAF tree uri（以 content:// 开头）
 */
object Prefs {
    private const val NAME = "moyue_prefs"
    private const val K_VIRTUAL_SERIES = "virtual_series"
    private const val K_ENTER_ARCHIVE = "enter_archive_tree"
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
    private const val K_AUTOCROP = "render_autocrop"

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun virtualSeries(c: Context): Boolean = sp(c).getBoolean(K_VIRTUAL_SERIES, true)
    fun setVirtualSeries(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_VIRTUAL_SERIES, v).apply()
    }

    fun enterArchiveTree(c: Context): Boolean = sp(c).getBoolean(K_ENTER_ARCHIVE, true)
    fun setEnterArchiveTree(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_ENTER_ARCHIVE, v).apply()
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

    /** 阅读器对比度增强（ColorMatrix，默认关：先保证中性画质） */
    fun contrast(c: Context): Boolean = sp(c).getBoolean(K_CONTRAST, false)
    fun setContrast(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_CONTRAST, v).apply()
    }

    /** 阅读器自动裁白边（默认开：漫画扫描件几乎都有白边） */
    fun autoCrop(c: Context): Boolean = sp(c).getBoolean(K_AUTOCROP, true)
    fun setAutoCrop(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_AUTOCROP, v).apply()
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

    /** 当前书库根是否为 SAF 授权目录 */
    fun isSafLibrary(c: Context): Boolean = SafScanner.isSafRoot(libraryRoot(c))
}

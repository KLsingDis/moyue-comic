package com.moyue.comic.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.data.PixelMath
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.RarVolumes
import com.moyue.comic.data.SafScanner
import com.moyue.comic.data.ScanFilter
import com.moyue.comic.data.SubArchiveCache
import com.moyue.comic.data.UiScale

class SettingsActivity : AppCompatActivity() {

    private lateinit var content: LinearLayout
    private lateinit var rootLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        render()
    }

    override fun onResume() {
        super.onResume()
        if (ScaleGate.rebuildIfChanged(this)) return
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(getString(com.moyue.comic.R.string.settings_title), onBack = { finish() })
        root.addView(header)
        root.addView(mkLine())

        val sv = ScrollView(this)
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(8), dp(16), dp(28))
        sv.addView(content)
        root.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun render() {
        content.removeAllViews()

        // 语言切换（应用内多语言：跟随系统 / 简体中文 / 繁體中文 / English / 日本語）
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_language), 14f, true, INK))
        content.addView(mkSpace(8))
        val curTag = AppCompatDelegate.getApplicationLocales().let {
            if (it.isEmpty) "" else it.toLanguageTags()
        }
        val activeLang = when {
            curTag.isEmpty() -> ""
            curTag.startsWith("zh-TW", true) || curTag.startsWith("zh-HK", true) ||
                curTag.startsWith("zh-Hant", true) -> "zh-TW"
            curTag.startsWith("zh", true) -> "zh-CN"
            curTag.startsWith("ja", true) -> "ja"
            curTag.startsWith("en", true) -> "en"
            else -> ""
        }
        val langOptions = listOf(
            "" to getString(com.moyue.comic.R.string.settings_language_system),
            "zh-CN" to getString(com.moyue.comic.R.string.settings_language_zh_cn),
            "zh-TW" to getString(com.moyue.comic.R.string.settings_language_zh_tw),
            "en" to getString(com.moyue.comic.R.string.settings_language_en),
            "ja" to getString(com.moyue.comic.R.string.settings_language_ja)
        )
        for (rowItems in langOptions.chunked(3)) {
            val lrow = LinearLayout(this)
            lrow.orientation = LinearLayout.HORIZONTAL
            for ((tag, label) in rowItems) {
                val on = tag == activeLang
                val c = mkText(label, 12f, on, if (on) PAPER else INK)
                c.gravity = Gravity.CENTER
                c.setPadding(dp(4), dp(10), dp(4), dp(10))
                c.minHeight = dp(40)
                c.setBackgroundColor(if (on) INK else CHIP)
                c.setOnClickListener {
                    if (tag != activeLang) {
                        val locales = if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList()
                        else LocaleListCompat.forLanguageTags(tag)
                        AppCompatDelegate.setApplicationLocales(locales)
                    }
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                lp.setMargins(dp(3), 0, dp(3), dp(6))
                lrow.addView(c, lp)
            }
            content.addView(lrow)
        }
        content.addView(mkSpace(6))
        content.addView(mkLine())

        // 虚拟系列自动拆分
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_virtual_series),
            getString(com.moyue.comic.R.string.settings_virtual_series_desc),
            Prefs.virtualSeries(this)
        ) {
            Prefs.setVirtualSeries(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "virtual_series", "ok" to it)
        })
        content.addView(mkLine())

        // 拆分阈值
        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_split_threshold), 14f, true, INK))
        content.addView(mkSpace(8))
        val chips = LinearLayout(this)
        chips.orientation = LinearLayout.HORIZONTAL
        val cur = Prefs.threshold(this)
        for ((key, label) in listOf(
            "high" to getString(com.moyue.comic.R.string.settings_threshold_high),
            "medium" to getString(com.moyue.comic.R.string.settings_threshold_medium),
            "low" to getString(com.moyue.comic.R.string.settings_threshold_low)
        )) {
            val c = mkText(label, 13f, key == cur, if (key == cur) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (key == cur) INK else CHIP)
            c.setOnClickListener {
                Prefs.setThreshold(this, key)
                Analytics.log(this, "setting_toggle", "mode" to "threshold", "reason" to key)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            chips.addView(c, lp)
        }
        content.addView(chips)
        content.addView(mkLine())

        // SAF 按需导入：首扫只读目录，点开才导入
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_lazy_import),
            getString(com.moyue.comic.R.string.settings_lazy_import_desc),
            Prefs.lazyImport(this)
        ) {
            Prefs.setLazyImport(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "lazy_import", "ok" to it)
        })
        content.addView(mkLine())

        // 书库目录
        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_library_dir), 14f, true, INK))
        content.addView(mkSpace(6))
        val isSaf = Prefs.isSafLibrary(this)
        rootLabel = mkText(
            if (isSaf) getString(com.moyue.comic.R.string.settings_saf_authorized) else Prefs.libraryRoot(this),
            12f, false, INK2
        )
        content.addView(rootLabel)
        content.addView(mkSpace(8))

        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        // 主次分明：「授权单目录」是推荐路径（权限更小、所有版本都可用），
        // 用实心主按钮；「输入路径」是高级/兜底路径，用浅底次按钮。
        // 旧版两个都是浅底，用户看不出该点哪个，往往先点了需要系统设置的「输入路径」。
        val bSaf = mkButton(getString(com.moyue.comic.R.string.settings_btn_saf), true) { pickSafTree() }
        btnRow.addView(bSaf, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bEdit = mkButton(getString(com.moyue.comic.R.string.settings_btn_path), false) { showRootDialog() }
        btnRow.addView(bEdit, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(btnRow)

        content.addView(mkSpace(10))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_saf_tip),
            11f, false, INK2
        ))

        // 已排除的文件夹：整棵目录不参与扫描，逐条/全部恢复
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        val libRoot = Prefs.libraryRoot(this)
        val curRoot = ScanFilter.normalize(libRoot)
        val activeKeys = Prefs.excludedKeysFor(this, libRoot)
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_excluded_title), 14f, true, INK
        ))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_excluded_desc, activeKeys.size),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val allEntries = Prefs.excludedDirs(this)
        val here = allEntries.filter { it.root == curRoot }
        val elsewhere = allEntries.filter { it.root != curRoot }
        if (allEntries.isEmpty()) {
            content.addView(mkText(
                getString(com.moyue.comic.R.string.settings_excluded_empty), 12f, false, INK2
            ))
        } else {
            for (e in here) content.addView(mkExcludedRow(e.root, e.key, libRoot))
            if (elsewhere.isNotEmpty()) {
                // 换过书库根后旧条目仍然保留（D9）：单列一组，可手动清理
                content.addView(mkSpace(10))
                content.addView(mkText(
                    getString(com.moyue.comic.R.string.settings_excluded_other_root),
                    12f, true, INK2
                ))
                content.addView(mkSpace(4))
                for (e in elsewhere) content.addView(mkExcludedRow(e.root, e.key, libRoot))
            }
            if (activeKeys.isNotEmpty()) {
                content.addView(mkSpace(10))
                val bAll = mkButton(
                    getString(com.moyue.comic.R.string.settings_excluded_restore_all), false
                ) {
                    showMoyueDialog(
                        title = getString(com.moyue.comic.R.string.settings_excluded_restore_all),
                        body = mkText(
                            getString(
                                com.moyue.comic.R.string.settings_excluded_restore_all_confirm,
                                activeKeys.size
                            ),
                            14f, false, INK
                        ),
                        actions = listOf(
                            getString(
                                com.moyue.comic.R.string.settings_excluded_restore_all
                            ) to {
                                // 只清当前根：其他书库的条目不该被这一下带走
                                for (e in activeKeys) Prefs.removeExcludedDir(this, curRoot, e)
                                Toast.makeText(
                                    this,
                                    com.moyue.comic.R.string.settings_excluded_done,
                                    Toast.LENGTH_SHORT
                                ).show()
                                render()
                            }
                        ),
                        cancel = getString(com.moyue.comic.R.string.cancel)
                    )
                }
                content.addView(bAll, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
                ))
            }
        }

        // 墨水屏刷新（厂商接口 + 策略）
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_refresh), 14f, true, INK))
        content.addView(mkSpace(4))
        val vName = EinkRefresh.vendorName(this)
        val vendorText = if (EinkRefresh.hasVendorApi())
            getString(com.moyue.comic.R.string.settings_vendor_supported, vName)
        else
            getString(com.moyue.comic.R.string.settings_vendor_fallback, vName)
        content.addView(mkText(vendorText, 11f, false, INK2))
        content.addView(mkSpace(8))
        val rchips = LinearLayout(this)
        rchips.orientation = LinearLayout.HORIZONTAL
        val curRefresh = Prefs.refreshMode(this)
        for (key in listOf(
            EinkRefresh.MODE_OFF, EinkRefresh.MODE_N10,
            EinkRefresh.MODE_N6, EinkRefresh.MODE_EACH
        )) {
            val on = key == curRefresh
            val c = mkText(EinkRefresh.modeLabel(this, key), 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                Prefs.setRefreshMode(this, key)
                Analytics.log(this, "setting_toggle", "mode" to "refresh", "reason" to key)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            rchips.addView(c, lp)
        }
        content.addView(rchips)
        content.addView(mkSpace(6))
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_flash),
            getString(com.moyue.comic.R.string.settings_flash_desc),
            Prefs.flashFallback(this)
        ) {
            Prefs.setFlashFallback(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "flash", "ok" to it)
        })
        content.addView(mkLine())

        // 阅读画质（界面缩放 / 对比度 / 自动裁边）
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_render), 14f, true, INK))
        content.addView(mkSpace(8))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_ui_scale), 13f, true, INK))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_ui_scale_desc),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val schips = LinearLayout(this)
        schips.orientation = LinearLayout.HORIZONTAL
        val curPct = Prefs.uiScalePct(this)
        for (pct in UiScale.PRESETS) {
            val on = pct == curPct
            val label = if (pct == 0)
                getString(com.moyue.comic.R.string.settings_ui_scale_auto)
            else
                "$pct%"
            val c = mkText(label, 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                if (pct == curPct) return@setOnClickListener
                Prefs.setUiScalePct(this, pct)
                UiScale.invalidate()
                Analytics.log(this, "setting_toggle", "mode" to "ui_scale", "reason" to pct.toString())
                // dp()/sp() 是构建 View 时求值的，光 render() 只重建正文、
                // 顶栏与已建好的 chip 不会跟着变；整页重建一次最省心。
                ScaleGate.markCurrent(this)
                recreate()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            schips.addView(c, lp)
        }
        content.addView(schips)
        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_contrast), 13f, true, INK))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_contrast_desc),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val cchips = LinearLayout(this)
        cchips.orientation = LinearLayout.HORIZONTAL
        val curContrast = Prefs.contrastLevel(this)
        for (lvl in PixelMath.ContrastLevel.values()) {
            val on = lvl == curContrast
            val label = when (lvl) {
                PixelMath.ContrastLevel.OFF -> getString(com.moyue.comic.R.string.settings_contrast_off)
                PixelMath.ContrastLevel.LIGHT -> getString(com.moyue.comic.R.string.settings_contrast_light)
                PixelMath.ContrastLevel.MEDIUM -> getString(com.moyue.comic.R.string.settings_contrast_medium)
                PixelMath.ContrastLevel.STRONG -> getString(com.moyue.comic.R.string.settings_contrast_strong)
            }
            val c = mkText(label, 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                if (lvl == curContrast) return@setOnClickListener
                Prefs.setContrastLevel(this, lvl)
                Analytics.log(this, "setting_toggle", "mode" to "contrast", "reason" to lvl.code)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            cchips.addView(c, lp)
        }
        content.addView(cchips)

        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_fit), 13f, true, INK))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_fit_desc),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val fchips = LinearLayout(this)
        fchips.orientation = LinearLayout.HORIZONTAL
        val curFit = Prefs.fitMode(this)
        for (mode in listOf(Prefs.FIT_PAGE, Prefs.FIT_WIDTH)) {
            val on = mode == curFit
            val label = if (mode == Prefs.FIT_WIDTH)
                getString(com.moyue.comic.R.string.settings_fit_width)
            else
                getString(com.moyue.comic.R.string.settings_fit_page)
            val c = mkText(label, 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                if (mode == curFit) return@setOnClickListener
                Prefs.setFitMode(this, mode)
                Analytics.log(this, "setting_toggle", "mode" to "fit", "reason" to mode)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            fchips.addView(c, lp)
        }
        content.addView(fchips)

        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_autocrop), 13f, true, INK))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_autocrop_desc),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val kchips = LinearLayout(this)
        kchips.orientation = LinearLayout.HORIZONTAL
        val curCrop = Prefs.cropLevel(this)
        for (lvl in PixelMath.CropLevel.values()) {
            val on = lvl == curCrop
            val label = when (lvl) {
                PixelMath.CropLevel.OFF -> getString(com.moyue.comic.R.string.settings_crop_off)
                PixelMath.CropLevel.CONSERVATIVE -> getString(com.moyue.comic.R.string.settings_crop_conservative)
                PixelMath.CropLevel.STANDARD -> getString(com.moyue.comic.R.string.settings_crop_standard)
            }
            val c = mkText(label, 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                if (lvl == curCrop) return@setOnClickListener
                Prefs.setCropLevel(this, lvl)
                Analytics.log(this, "setting_toggle", "mode" to "autocrop", "reason" to lvl.code)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            kchips.addView(c, lp)
        }
        content.addView(kchips)
        content.addView(mkSpace(6))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_crop_book_hint),
            11f, false, INK2
        ))

        content.addView(mkSpace(14))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_sharpen), 13f, true, INK))
        content.addView(mkSpace(4))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_sharpen_desc),
            11f, false, INK2
        ))
        content.addView(mkSpace(8))
        val schips2 = LinearLayout(this)
        schips2.orientation = LinearLayout.HORIZONTAL
        val curSharpen = Prefs.sharpenLevel(this)
        for (lvl in PixelMath.SharpenLevel.values()) {
            val on = lvl == curSharpen
            val label = when (lvl) {
                PixelMath.SharpenLevel.OFF -> getString(com.moyue.comic.R.string.settings_sharpen_off)
                PixelMath.SharpenLevel.LIGHT -> getString(com.moyue.comic.R.string.settings_sharpen_light)
                PixelMath.SharpenLevel.STRONG -> getString(com.moyue.comic.R.string.settings_sharpen_strong)
            }
            val c = mkText(label, 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(10), 0, dp(10))
            c.minHeight = dp(40)
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                if (lvl == curSharpen) return@setOnClickListener
                Prefs.setSharpenLevel(this, lvl)
                Analytics.log(this, "setting_toggle", "mode" to "sharpen", "reason" to lvl.code)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            schips2.addView(c, lp)
        }
        content.addView(schips2)
        content.addView(mkSpace(6))
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_hq_scale),
            getString(com.moyue.comic.R.string.settings_hq_scale_desc),
            Prefs.hqScale(this)
        ) {
            Prefs.setHqScale(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "hq_scale", "ok" to it)
        })
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_rtl),
            getString(com.moyue.comic.R.string.settings_rtl_desc),
            Prefs.rtlRead(this)
        ) {
            Prefs.setRtlRead(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "rtl", "ok" to it)
        })
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_split_spread),
            getString(com.moyue.comic.R.string.settings_split_spread_desc),
            Prefs.splitSpread(this)
        ) {
            Prefs.setSplitSpread(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "split_spread", "ok" to it)
        })
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_volume_turn),
            "",
            Prefs.volumeTurn(this)
        ) {
            Prefs.setVolumeTurn(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "vol_turn", "ok" to it)
        })
        content.addView(mkLine())

        // 缓存
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_storage), 14f, true, INK))
        content.addView(mkSpace(6))
        content.addView(mkText(
            getString(
                com.moyue.comic.R.string.settings_storage_stats,
                fmtBytes(SafScanner.cacheBytes(this) + SubArchiveCache.cacheBytes(this)),
                fmtBytes(CoverLoader.cacheBytes(this)),
                fmtBytes(RarVolumes.cacheBytes())
            ),
            12f, false, INK2
        ))
        content.addView(mkSpace(8))
        val cacheRow = LinearLayout(this)
        cacheRow.orientation = LinearLayout.HORIZONTAL
        val bClearImport = mkButton(getString(com.moyue.comic.R.string.settings_clear_import), false) {
            SafScanner.clearCache(this)
            SubArchiveCache.clear(this)
            RarVolumes.clearCache()
            Toast.makeText(this, getString(com.moyue.comic.R.string.settings_clear_import_done), Toast.LENGTH_SHORT).show()
            render()
        }
        cacheRow.addView(bClearImport, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bClearCover = mkButton(getString(com.moyue.comic.R.string.settings_clear_cover), false) {
            CoverLoader.clear(this)
            Toast.makeText(this, getString(com.moyue.comic.R.string.settings_clear_cover_done), Toast.LENGTH_SHORT).show()
            render()
        }
        cacheRow.addView(bClearCover, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(cacheRow)

        // 本地统计
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_analytics),
            getString(com.moyue.comic.R.string.settings_analytics_desc),
            Prefs.analytics(this)
        ) {
            Prefs.setAnalytics(this, it)
            render()
        })
        content.addView(mkSpace(6))
        val diagCount = Analytics.lineCount(this)
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_analytics_count, diagCount), 11f, false, INK2))
        content.addView(mkSpace(8))
        val diagRow = LinearLayout(this)
        diagRow.orientation = LinearLayout.HORIZONTAL
        val bExport = mkButton(getString(com.moyue.comic.R.string.settings_export_diag), false) { exportDiag() }
        diagRow.addView(bExport, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bClearDiag = mkButton(getString(com.moyue.comic.R.string.clear), false) {
            Analytics.clear(this)
            Toast.makeText(this, getString(com.moyue.comic.R.string.cleared), Toast.LENGTH_SHORT).show()
            render()
        }
        diagRow.addView(bClearDiag, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(diagRow)

        // 设备诊断：面板与窗口分辨率不一致 = 系统在做上采样，正是「看着发虚」的成因
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_diag), 14f, true, INK))

        val dm = resources.displayMetrics
        val panel = UiScale.realSize(this)
        val win = UiScale.windowSize(this)
        val panelW = panel[0]
        val panelH = panel[1]
        val winW = win[0]
        val winH = win[1]
        val diagPct = Prefs.uiScalePct(this)
        val scaleNote = if (diagPct == 0)
            getString(com.moyue.comic.R.string.settings_ui_scale_auto)
        else
            "$diagPct%"
        val diagLines = listOf(
            getString(com.moyue.comic.R.string.diag_screen_label) to "$panelW×$panelH / $winW×$winH",
            getString(com.moyue.comic.R.string.diag_dpi_label) to
                "densityDpi=${dm.densityDpi}, xdpi=${"%.0f".format(dm.xdpi)}, " +
                "ydpi=${"%.0f".format(dm.ydpi)}, density=${"%.2f".format(dm.density)}",
            getString(com.moyue.comic.R.string.diag_scale_label) to
                "×${"%.2f".format(UiScale.factor(this))} · $scaleNote",
            getString(com.moyue.comic.R.string.diag_vendor_label) to
                "${Build.MANUFACTURER} ${Build.MODEL} · ${EinkRefresh.vendorName(this)}",
            getString(com.moyue.comic.R.string.diag_refresh_label) to
                if (EinkRefresh.hasVendorApi()) "OK" else "fallback",
            getString(com.moyue.comic.R.string.diag_decode_label) to ReaderStats.describe(),
            getString(com.moyue.comic.R.string.diag_crop_label) to ReaderStats.lastCropNote
        )
        for ((label, value) in diagLines) {
            content.addView(mkSpace(4))
            content.addView(mkText("$label：$value", 11f, false, INK2))
        }

        // 窗口比面板小 → 系统在兼容模式下上采样，画面发虚
        if (winW < panelW - 8 || winH < panelH - 8) {
            content.addView(mkSpace(8))
            val warn = mkText(
                getString(com.moyue.comic.R.string.diag_compat),
                11f, false, INK
            )
            warn.setBackgroundColor(CHIP)
            warn.setPadding(dp(8), dp(6), dp(8), dp(6))
            content.addView(warn)
        }
        content.addView(mkSpace(6))
        content.addView(mkLine())

        // 压缩包密码：只存在内存，退出即失效
        content.addView(mkSpace(16))
        content.addView(mkText(
            getString(
                com.moyue.comic.R.string.settings_password_status,
                getString(com.moyue.comic.R.string.settings_password),
                PasswordStore.count()
            ),
            11f, false, INK2
        ))
        if (PasswordStore.count() > 0) {
            content.addView(mkSpace(6))
            content.addView(mkButton(getString(com.moyue.comic.R.string.settings_password_clear), false) {
                PasswordStore.clear()
                Toast.makeText(this, getString(com.moyue.comic.R.string.cleared), Toast.LENGTH_SHORT).show()
                render()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        }

        content.addView(mkSpace(22))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_privacy), 11f, false, INK2))
        content.addView(mkSpace(6))
        val verName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.3.0"
        }.getOrDefault("1.3.0")
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_version, verName), 11f, false, INK2))
    }

    private fun exportDiag() {
        val f = Analytics.export(this)
        if (f == null) {
            Toast.makeText(this, getString(com.moyue.comic.R.string.settings_export_empty), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(com.moyue.comic.R.string.settings_export_subject))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(com.moyue.comic.R.string.settings_export_diag)))
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(com.moyue.comic.R.string.settings_export_failed, e.message ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun switchRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(14), 0, dp(14))

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(mkText(title, 14f, false, INK))
        col.addView(mkSpace(3))
        col.addView(mkText(desc, 11f, false, INK2))

        val sw = Switch(this)
        sw.isChecked = checked
        sw.minHeight = dp(40)
        sw.setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }

        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row
    }

    private fun pickSafTree() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            // 写权限：书架「删除文件」要能真删授权目录里的文档
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            startActivityForResult(i, 2001)
        } catch (e: Exception) {
            Toast.makeText(this, getString(com.moyue.comic.R.string.perm_saf_unsupported), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2001 && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            try {
                var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                if ((data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                    flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                }
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (e: Exception) { }
            Prefs.setSafTreeUri(this, uri.toString())
            Prefs.setLibraryRoot(this, uri.toString())
            Analytics.log(this, "setting_toggle", "mode" to "saf_root")
            Toast.makeText(this, getString(com.moyue.comic.R.string.settings_saf_switched), Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun showRootDialog() {
        val input = EditText(this)
        input.setText(if (Prefs.isSafLibrary(this)) "" else Prefs.libraryRoot(this))
        input.hint = "/storage/emulated/0/Comics"
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.setPadding(dp(12), dp(12), dp(12), dp(12))
        input.minHeight = dp(44)
        showMoyueDialog(
            title = getString(com.moyue.comic.R.string.settings_library_dir),
            body = mkDialogScrollHost(input),
            actions = listOf(
                getString(com.moyue.comic.R.string.save) to {
                    val v = input.text.toString().trim()
                    if (v.isNotEmpty()) {
                        Prefs.setLibraryRoot(this, v)
                        render()
                    }
                }
            ),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    /** 设置页「已排除的文件夹」单条：名称 + 路径不存在提示 + 恢复 chip */
    private fun mkExcludedRow(root: String, key: String, libRoot: String): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(6), 0, dp(6))
        val label = ScanFilter.label(key, libRoot)
        val miss = ScanFilter.missing(key) == true
        val tv = mkText(
            if (miss) "$label · ${getString(com.moyue.comic.R.string.settings_excluded_missing)}"
            else label,
            12f, false, if (miss) INK2 else INK
        )
        tv.maxLines = 2
        tv.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val chip = mkText(getString(com.moyue.comic.R.string.settings_excluded_restore), 11f, false, INK)
        chip.setPadding(dp(10), dp(10), dp(10), dp(10))
        chip.minHeight = dp(40)
        chip.gravity = Gravity.CENTER
        chip.setBackgroundColor(CHIP)
        chip.setOnClickListener {
            Prefs.removeExcludedDir(this, root, key)
            Toast.makeText(
                this, com.moyue.comic.R.string.settings_excluded_done, Toast.LENGTH_SHORT
            ).show()
            render()
        }
        row.addView(chip)
        return row
    }

    private fun fmtBytes(v: Long): String = when {
        v <= 0 -> "0 B"
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> "${v / 1024} KB"
        v < 1024 * 1024 * 1024 -> String.format("%.1f MB", v / 1024.0 / 1024.0)
        else -> String.format("%.2f GB", v / 1024.0 / 1024.0 / 1024.0)
    }
}

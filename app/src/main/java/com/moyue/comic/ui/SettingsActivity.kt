package com.moyue.comic.ui

import android.content.Intent
import android.net.Uri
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.RarVolumes
import com.moyue.comic.data.SafScanner

class SettingsActivity : AppCompatActivity() {

    private lateinit var content: LinearLayout
    private lateinit var rootLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        render()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(getString(com.moyue.comic.R.string.settings_title))
        val back = mkText("返回", 12f, false, INK)
        back.setPadding(dp(10), dp(6), dp(10), dp(6))
        back.setBackgroundColor(CHIP)
        back.setOnClickListener { finish() }
        header.addView(back)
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

        // U3 开关：点压缩包进包内文件树（默认开）
        content.addView(switchRow(
            getString(com.moyue.comic.R.string.settings_enter_archive),
            getString(com.moyue.comic.R.string.settings_enter_archive_desc),
            Prefs.enterArchiveTree(this)
        ) {
            Prefs.setEnterArchiveTree(this, it)
            Analytics.log(this, "setting_toggle", "mode" to "enter_archive", "ok" to it)
        })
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
        for ((key, label) in listOf("high" to "高", "medium" to "中", "low" to "低")) {
            val c = mkText(label, 13f, key == cur, if (key == cur) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(8), 0, dp(8))
            c.setBackgroundColor(if (key == cur) INK else CHIP)
            c.setOnClickListener {
                Prefs.setThreshold(this, key)
                Analytics.log(this, "setting_toggle", "mode" to "threshold", "reason" to key)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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
        content.addView(mkText("书库目录", 14f, true, INK))
        content.addView(mkSpace(6))
        val isSaf = Prefs.isSafLibrary(this)
        rootLabel = mkText(
            if (isSaf) "单目录授权（SAF）· 已授权" else Prefs.libraryRoot(this),
            12f, false, INK2
        )
        content.addView(rootLabel)
        content.addView(mkSpace(8))

        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        val bSaf = mkButton("授权单目录", false) { pickSafTree() }
        btnRow.addView(bSaf, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bEdit = mkButton("输入路径", false) { showRootDialog() }
        btnRow.addView(bEdit, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(btnRow)

        content.addView(mkSpace(10))
        content.addView(mkText(
            "单目录授权更小权限：首次打开会把包导入应用缓存（保证跳页速度），" +
                "源文件不会被修改，也不会解压覆盖。",
            11f, false, INK2
        ))

        // 墨水屏刷新（厂商接口 + 策略）
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_refresh), 14f, true, INK))
        content.addView(mkSpace(4))
        val vendorText = EinkRefresh.vendorName() +
            if (EinkRefresh.hasVendorApi()) " · 已识别厂商全刷接口" else " · 无公开全刷接口，退化为重绘"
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
            val c = mkText(EinkRefresh.modeLabel(key), 12f, on, if (on) PAPER else INK)
            c.gravity = Gravity.CENTER
            c.setPadding(0, dp(8), 0, dp(8))
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setOnClickListener {
                Prefs.setRefreshMode(this, key)
                Analytics.log(this, "setting_toggle", "mode" to "refresh", "reason" to key)
                render()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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

        // 缓存
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText("存储", 14f, true, INK))
        content.addView(mkSpace(6))
        content.addView(mkText(
            "导入缓存 ${fmtBytes(SafScanner.cacheBytes(this))} · " +
                "封面缓存 ${fmtBytes(CoverLoader.cacheBytes(this))} · " +
                "历史分卷缓存 ${fmtBytes(RarVolumes.cacheBytes())}",
            12f, false, INK2
        ))
        content.addView(mkSpace(8))
        val cacheRow = LinearLayout(this)
        cacheRow.orientation = LinearLayout.HORIZONTAL
        val bClearImport = mkButton("清空导入缓存", false) {
            SafScanner.clearCache(this)
            RarVolumes.clearCache()
            Toast.makeText(this, "导入缓存与历史分卷缓存已清空", Toast.LENGTH_SHORT).show()
            render()
        }
        cacheRow.addView(bClearImport, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bClearCover = mkButton("清空封面", false) {
            CoverLoader.clear(this)
            Toast.makeText(this, "封面缓存已清空，返回书架会重新生成", Toast.LENGTH_SHORT).show()
            render()
        }
        cacheRow.addView(bClearCover, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(cacheRow)

        // 本地统计
        content.addView(mkSpace(20))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(switchRow(
            "记录本地使用统计",
            "只写在本机，不联网、不上传；用于导出诊断日志排查问题",
            Prefs.analytics(this)
        ) {
            Prefs.setAnalytics(this, it)
            render()
        })
        content.addView(mkSpace(6))
        val diagCount = Analytics.lineCount(this)
        content.addView(mkText("已记录 $diagCount 条事件", 11f, false, INK2))
        content.addView(mkSpace(8))
        val diagRow = LinearLayout(this)
        diagRow.orientation = LinearLayout.HORIZONTAL
        val bExport = mkButton("导出诊断日志", false) { exportDiag() }
        diagRow.addView(bExport, LinearLayout.LayoutParams(0, dp(42), 1f))
        val bClearDiag = mkButton("清空", false) {
            Analytics.clear(this)
            Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
            render()
        }
        diagRow.addView(bClearDiag, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(diagRow)

        // 压缩包密码：只存在内存，退出即失效
        content.addView(mkSpace(16))
        content.addView(mkText(
            getString(com.moyue.comic.R.string.settings_password) +
                "：已记住 ${PasswordStore.count()} 个（仅本次运行，退出即清空）",
            11f, false, INK2
        ))
        if (PasswordStore.count() > 0) {
            content.addView(mkSpace(6))
            content.addView(mkButton("清除已记住的密码", false) {
                PasswordStore.clear()
                Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show()
                render()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        }

        content.addView(mkSpace(22))
        content.addView(mkLine())
        content.addView(mkSpace(12))
        content.addView(mkText(getString(com.moyue.comic.R.string.settings_privacy), 11f, false, INK2))
        content.addView(mkSpace(6))
        content.addView(mkText("版本 1.2-L3 · 墨阅漫画", 11f, false, INK2))
    }

    private fun exportDiag() {
        val f = Analytics.export(this)
        if (f == null) {
            Toast.makeText(this, "暂无日志可导出", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "墨阅漫画诊断日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "导出诊断日志"))
        } catch (e: Exception) {
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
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
        sw.setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }

        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row
    }

    private fun pickSafTree() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            startActivityForResult(i, 2001)
        } catch (e: Exception) {
            Toast.makeText(this, "当前设备不支持目录选择", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2001 && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) { }
            Prefs.setSafTreeUri(this, uri.toString())
            Prefs.setLibraryRoot(this, uri.toString())
            Analytics.log(this, "setting_toggle", "mode" to "saf_root")
            Toast.makeText(this, "已切换为单目录授权模式", Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun showRootDialog() {
        val input = EditText(this)
        input.setText(if (Prefs.isSafLibrary(this)) "" else Prefs.libraryRoot(this))
        input.hint = "/storage/emulated/0/Comics"
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.setPadding(dp(12), dp(10), dp(12), dp(10))
        AlertDialog.Builder(this)
            .setTitle("书库目录")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    Prefs.setLibraryRoot(this, v)
                    rootLabel.text = v
                }
            }
            .setNegativeButton(getString(com.moyue.comic.R.string.cancel), null)
            .show()
    }

    private fun fmtBytes(v: Long): String = when {
        v <= 0 -> "0 B"
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> "${v / 1024} KB"
        v < 1024 * 1024 * 1024 -> String.format("%.1f MB", v / 1024.0 / 1024.0)
        else -> String.format("%.2f GB", v / 1024.0 / 1024.0 / 1024.0)
    }
}

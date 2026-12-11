package com.moyue.comic.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.Prefs

class PermissionGuideActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        // 界面缩放档位变了就按新档位重建（dp()/sp() 是构建 View 时求值的）
        if (ScaleGate.rebuildIfChanged(this)) return
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)
        root.setPadding(dp(22), dp(40), dp(22), dp(24))

        root.addView(mkText(getString(com.moyue.comic.R.string.perm_title), 19f, true, INK))
        root.addView(mkSpace(12))
        root.addView(mkText(getString(com.moyue.comic.R.string.perm_desc), 13f, false, INK2))
        root.addView(mkSpace(26))

        val bAll = mkButton(getString(com.moyue.comic.R.string.perm_all_files)) { requestAllFiles() }
        root.addView(bAll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
        ))
        root.addView(mkSpace(12))

        val bSaf = mkButton(getString(com.moyue.comic.R.string.perm_saf), false) { requestSafTree() }
        root.addView(bSaf, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ))

        root.addView(mkSpace(20))
        val bGo = mkButton(getString(com.moyue.comic.R.string.perm_continue), false) {
            if (hasAccess()) {
                startActivity(Intent(this, LibraryActivity::class.java))
            } else {
                Toast.makeText(this, getString(com.moyue.comic.R.string.perm_not_granted), Toast.LENGTH_SHORT).show()
            }
            finish()
        }
        root.addView(bGo, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))

        root.addView(mkSpace(20))
        root.addView(mkText(
            getString(com.moyue.comic.R.string.perm_note),
            11f, false, INK2
        ))

        // 整页可滚：150% + 日文下正文与三个按钮加起来会超出 1024px，
        // 底部的「说明」与「继续」就会被裁掉（真机 EPD106A 实测）。
        val host = android.widget.ScrollView(this)
        host.isFillViewport = true
        host.addView(root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return host
    }

    private fun hasAccess(): Boolean {
        if (Prefs.safTreeUri(this).isNotEmpty()) return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                i.data = Uri.parse("package:$packageName")
                startActivity(i)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                1001
            )
        }
    }

    private fun requestSafTree() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            // 带上写权限：书架「删除文件」需要真删授权目录里的文档
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            startActivityForResult(i, 1002)
        } catch (e: Exception) {
            Toast.makeText(this, getString(com.moyue.comic.R.string.perm_saf_unsupported), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1002 && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                try {
                    // 只取系统实际授予的位：老 ROM / 只读 provider 可能不给写，不能硬写 READ|WRITE
                    var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                    if ((data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                        flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    }
                    contentResolver.takePersistableUriPermission(uri, flags)
                } catch (e: Exception) { }
                // 真正落地：记住 tree uri 并切到单目录模式，书架与浏览页按此分流
                Prefs.setSafTreeUri(this, uri.toString())
                Prefs.setLibraryRoot(this, uri.toString())
                Analytics.log(this, "setting_toggle", "mode" to "saf_root", "src" to "guide")
                Toast.makeText(this, getString(com.moyue.comic.R.string.perm_saf_granted), Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, LibraryActivity::class.java))
                finish()
            }
        }
    }
}

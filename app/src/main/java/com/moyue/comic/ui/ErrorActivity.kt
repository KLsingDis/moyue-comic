package com.moyue.comic.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.model.ErrKind
import com.moyue.comic.model.VirtualSeries

/**
 * 错误页。
 *
 * 关键改动：错误页不再只是「告知」，而是**能就地解决再回到原处**——
 * 分卷包知道该从哪卷开，加密包能直接输密码，重试会重新打开原来那本书/那个包。
 */
class ErrorActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kind = try {
            ErrKind.valueOf(intent.getStringExtra("kind") ?: "DAMAGED")
        } catch (e: Exception) {
            ErrKind.DAMAGED
        }
        setContentView(buildUi(kind))
    }

    private fun buildUi(kind: ErrKind): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)
        root.setPadding(dp(22), dp(40), dp(22), dp(24))

        val (title, detail, code) = when (kind) {
            ErrKind.DAMAGED -> Triple(
                getString(com.moyue.comic.R.string.error_damaged),
                "可能是下载不完整，或压缩包结构损坏。",
                "ERR_DAMAGED"
            )
            ErrKind.ENCRYPTED -> Triple(
                getString(com.moyue.comic.R.string.error_encrypted),
                "RAR / CBR 可以直接输入密码；ZIP 加密包请先在电脑上移除密码再打包。",
                "ERR_ENCRYPTED"
            )
            ErrKind.SOLID -> Triple(
                getString(com.moyue.comic.R.string.error_solid),
                "固实压缩包跳页需从头顺序解压，体验很差。",
                "ERR_SOLID_RAR"
            )
            ErrKind.UNSUPPORTED -> Triple(
                "暂不支持该格式",
                "当前版本支持 CBZ / ZIP / CBR / RAR / PDF。若为加密包，请移除密码后重试。",
                "ERR_UNSUPPORTED"
            )
            ErrKind.MULTIVOLUME -> Triple(
                getString(com.moyue.comic.R.string.error_multivolume),
                "请从第 1 卷（主卷 .rar）打开。RAR5 的 .partN 分卷需要先合并，" +
                    "或转成 CBZ 后再放入书库；旧式 .r00/.r01 分卷由墨阅自动合并，无需处理。",
                "ERR_MULTIVOLUME"
            )
        }

        root.addView(mkText(getString(com.moyue.comic.R.string.error_title), 19f, true, INK))
        root.addView(mkSpace(14))
        root.addView(mkText(title, 14f, true, INK))
        root.addView(mkSpace(8))
        root.addView(mkText(detail, 12f, false, INK2))
        root.addView(mkSpace(8))
        root.addView(mkText("原因码：$code", 11f, false, INK2))

        root.addView(mkSpace(28))

        // 加密包：给一个能直接解决问题的入口
        if (kind == ErrKind.ENCRYPTED && isRarLike()) {
            val pwd = mkButton(getString(com.moyue.comic.R.string.error_input_password)) { showPasswordDialog() }
            root.addView(pwd, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ))
            root.addView(mkSpace(10))
        }

        val retry = mkButton(getString(com.moyue.comic.R.string.error_retry), kind != ErrKind.ENCRYPTED) {
            retryOpen()
        }
        root.addView(retry, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ))
        root.addView(mkSpace(10))
        val back = mkButton(getString(com.moyue.comic.R.string.error_back), false) { finish() }
        root.addView(back, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        root.addView(mkSpace(10))
        val skip = mkButton(getString(com.moyue.comic.R.string.error_skip), false) {
            startActivity(Intent(this, LibraryActivity::class.java))
            finish()
        }
        root.addView(skip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        return root
    }

    /** packagePath 可能是 SAF uri，取扩展名时要避开后面的编码参数 */
    private fun packageFormat(): String {
        val p = intent.getStringExtra("packagePath") ?: return ""
        if (p.isEmpty()) return ""
        return p.substringAfterLast('.', "")
            .takeWhile { it.isLetterOrDigit() }
            .lowercase()
    }

    private fun isRarLike(): Boolean {
        val f = packageFormat()
        return f == "rar" || f == "cbr"
    }

    private fun showPasswordDialog() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        input.hint = getString(com.moyue.comic.R.string.password_hint)
        input.setPadding(dp(12), dp(10), dp(12), dp(10))

        AlertDialog.Builder(this)
            .setTitle(com.moyue.comic.R.string.error_input_password)
            .setView(input)
            .setPositiveButton(com.moyue.comic.R.string.ok) { _, _ ->
                val pw = input.text.toString()
                if (pw.isNotEmpty()) {
                    val pid = intent.getStringExtra("packageId") ?: ""
                    if (pid.isNotEmpty()) PasswordStore.put(pid, pw)
                    Analytics.log(this, "password_input",
                        "fmt" to packageFormat(), "ok" to pid.isNotEmpty())
                    retryOpen()
                }
            }
            .setNegativeButton(com.moyue.comic.R.string.cancel, null)
            .show()
    }

    /** 回到「出错的那个地方」：优先回到原来那本书，其次回到那个包的文件树 */
    private fun retryOpen() {
        val sid = intent.getStringExtra("seriesId")
        if (!sid.isNullOrEmpty()) {
            startActivity(
                Intent(this, ReaderActivity::class.java)
                    .putExtra("seriesId", sid)
                    .putExtra("startIndex", intent.getIntExtra("startIndex", 0))
            )
            finish()
            return
        }
        val pkg = intent.getStringExtra("packagePath")
        if (!pkg.isNullOrEmpty()) {
            startActivity(
                Intent(this, ArchiveTreeActivity::class.java)
                    .putExtra("packagePath", pkg)
                    .putExtra("sourceType", intent.getStringExtra("sourceType") ?: VirtualSeries.SOURCE_FILE)
            )
            finish()
            return
        }
        finish()
    }
}

package com.moyue.comic.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 全站对话框的唯一实现（1.5.0 UI 适配）。
 *
 * 为什么不再用 `AlertDialog.Builder.setPositiveButton`：
 *  - 系统按钮在 150% + 日文下把「取消 / 确定 / 清除」挤成一行小字，字号被压到
 *    11sp 以下，墨水屏上直接糊成一团；
 *  - 系统按钮颜色由主题决定（蓝字），和全站白纸黑字的观感断裂；
 *  - 列表项与正文没有滚动通道，屏幕矮的机器上最后一行永远够不到。
 *
 * 这里统一成「标题固定 + 正文/列表可滚 + 底部黑色 chip（整宽、可换行、≥44dp）」，
 * 高度封顶在屏幕的 62%，150% 档也不会顶到系统栏。
 *
 * 注意：本函数**不**调用 [mkDialogScrollHost]。那个宿主只给四处需要
 * `AlertDialog.setView` 的正文使用（本书裁边 / 跳页 / 密码框 / 根目录），
 * 方便门禁按「恰好 4 处」静态核对。
 */
fun Context.showMoyueDialog(
    title: CharSequence? = null,
    body: View? = null,
    items: List<Pair<CharSequence, () -> Unit>> = emptyList(),
    actions: List<Pair<CharSequence, () -> Unit>> = emptyList(),
    cancel: CharSequence? = null
): AlertDialog {
    val root = LinearLayout(this)
    root.orientation = LinearLayout.VERTICAL
    root.setBackgroundColor(PAPER)
    root.setPadding(dp(18), dp(16), dp(18), dp(14))
    var dlg: AlertDialog? = null

    if (!title.isNullOrEmpty()) {
        root.addView(mkText(title, 17f, true, INK))
        root.addView(mkSpace(12))
    }

    if (body != null) {
        root.addView(body, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    } else if (items.isNotEmpty()) {
        // 列表项单独成滚动区，条目再多也不会把底部按钮顶出屏幕
        val listCol = LinearLayout(this)
        listCol.orientation = LinearLayout.VERTICAL
        for ((label, onClick) in items) {
            val row = mkText(label, 15f, false, INK)
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(6), dp(14), dp(6), dp(14))
            row.minHeight = dp(44)
            row.setOnClickListener {
                dlg?.dismiss()
                onClick()
            }
            listCol.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            listCol.addView(mkLine())
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
            .coerceAtLeast(dp(160))
        val sv = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cap)
            }
        }
        sv.isFillViewport = false
        sv.addView(listCol, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    val footer = LinearLayout(this)
    footer.orientation = LinearLayout.VERTICAL
    fun addAction(label: CharSequence, onClick: () -> Unit) {
        if (footer.childCount > 0) footer.addView(mkSpace(8))
        footer.addView(mkDialogActionChip(label, onClick), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    if (body != null || items.isNotEmpty()) root.addView(mkSpace(12))
    for ((label, onClick) in actions) {
        addAction(label) {
            dlg?.dismiss()
            onClick()
        }
    }
    if (cancel != null) {
        if (actions.isEmpty()) root.addView(mkSpace(4))
        addAction(cancel) { dlg?.dismiss() }
    }
    if (footer.childCount > 0) root.addView(footer)

    dlg = AlertDialog.Builder(this)
        .setView(root)
        .create()
    val created = dlg!!
    created.show()
    created.window?.setLayout(
        (resources.displayMetrics.widthPixels * 0.92f).toInt(),
        ViewGroup.LayoutParams.WRAP_CONTENT
    )
    return created
}

/** 对话框里的一行整宽动作（CHIP 底；主操作用 INK 底白字）。 */
fun Context.mkDialogActionRow(
    label: CharSequence,
    primary: Boolean,
    onClick: () -> Unit
): TextView {
    val t = mkText(label, 14f, true, if (primary) PAPER else INK)
    t.gravity = Gravity.CENTER
    t.setPadding(dp(12), dp(12), dp(12), dp(12))
    t.minHeight = dp(44)
    t.setBackgroundColor(if (primary) INK else CHIP)
    t.setOnClickListener { onClick() }
    return t
}

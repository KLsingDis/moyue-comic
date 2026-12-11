package com.moyue.comic.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.moyue.comic.data.UiScale
import kotlin.math.min

val PAPER: Int = Color.WHITE
val INK: Int = Color.parseColor("#101010")
val INK2: Int = Color.parseColor("#555555")

/**
 * 分隔线与 chip 底色。墨水屏只有 16 级灰，旧值 #DDDDDD / #EEEEEE 隔着两档
 * 灰，实际显示时和纸白几乎分不开（尤其 A7 的全刷后残影）；1.3.8 各压深一档，
 * 让「栏」和「页」、「按钮」和「背景」的边界在墨水屏上真的能看见。
 */
val LINE: Int = Color.parseColor("#CFCFCF")
val CHIP: Int = Color.parseColor("#E6E6E6")

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density * UiScale.factor(this)).toInt()

/**
 * 字号归一：把「设计稿里的 sp」换算成这台设备该用的像素。
 *
 * `TextView.textSize` 本身已经按 `scaledDensity` 转换过一次，但墨水屏
 * 虚报 densityDpi=160 时那一步等于没放大。这里再乘一个 [UiScale] 倍率
 * 补齐，保证 13sp 在 212PPI 上真的是「13dp 的字」而不是 13 个像素。
 *
 * 结果取整到整数像素：13sp × 1.325 = 17.25px 这种半像素字号，字形边缘会
 * 落在像素中间，墨水屏没有抗锯齿可依赖，看上去就是「发虚」。取整后每个
 * 笔画都能对齐像素栅格。
 */
fun Context.sp(v: Float): Float = Math.round(v * UiScale.factor(this)).toFloat()

/** 将内部兜底分组名映射为当前语言展示文本 */
fun Context.displaySeriesTitle(title: String): String =
    if (title == "其他") getString(com.moyue.comic.R.string.other_group) else title

fun Context.mkText(
    s: CharSequence,
    size: Float = 14f,
    bold: Boolean = false,
    color: Int = INK
): TextView {
    val t = TextView(this)
    t.text = s
    // 字号下限 11sp：再小的字在 212PPI 墨水屏上笔画会糊成一团，宁可多占一行。
    t.textSize = sp(maxOf(size, 11f))
    t.setTextColor(color)
    if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    t.includeFontPadding = false
    return t
}

fun Context.mkButton(label: String, filled: Boolean = true, onClick: () -> Unit): Button {
    val b = Button(this)
    b.text = label
    b.textSize = sp(15f)
    b.isAllCaps = false
    b.stateListAnimator = null
    if (filled) {
        b.setTextColor(Color.WHITE)
        b.setBackgroundColor(INK)
    } else {
        b.setTextColor(INK)
        b.setBackgroundColor(CHIP)
    }
    b.setOnClickListener { onClick() }
    return b
}

fun Context.mkLine(): View {
    val v = View(this)
    v.setBackgroundColor(LINE)
    v.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    return v
}

fun Context.mkSpace(h: Int): View {
    val v = View(this)
    v.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
    return v
}

/** 封面视图：真实缩略图（无图时回落到黑白占位） + 底部叠加进度条（U2） + 同包角标（U1） */
class CoverView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {

    var title: String = ""
        set(v) { field = v; invalidate() }

    var badge: String = ""
        set(v) { field = v; invalidate() }

    /** <0 表示无进度（不画进度条） */
    var ratio: Float = -1f
        set(v) { field = v; invalidate() }

    /** 包内首页缩略图；为 null 时绘制占位封面 */
    var cover: android.graphics.Bitmap? = null
        set(v) { field = v; invalidate() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.FILL
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val tinyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        typeface = Typeface.DEFAULT
    }
    private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DDDDDD")
        style = Paint.Style.FILL
    }
    private val barFgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.FILL
    }

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val srcRect = android.graphics.Rect()
    private val dstRect = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val bmp = cover
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            // center-crop 填满封面框，保持比例不拉伸（墨水屏上比留白更易辨识）
            val scale = maxOf(w / bmp.width, h / bmp.height)
            val sw = (w / scale).toInt().coerceIn(1, bmp.width)
            val sh = (h / scale).toInt().coerceIn(1, bmp.height)
            val sx = (bmp.width - sw) / 2
            val sy = (bmp.height - sh) / 2
            srcRect.set(sx, sy, sx + sw, sy + sh)
            dstRect.set(0f, 0f, w, h)
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        } else {
            drawPlaceholder(canvas, w, h)
        }

        canvas.drawRect(1f, 1f, w - 1f, h - 1f, framePaint)

        // 同包角标（有实拍封面时加深底色，保证可读）
        if (badge.isNotEmpty()) {
            val padX = w * 0.06f
            val tw = tinyPaint.measureText(badge) + padX * 2
            val th = tinyPaint.textSize + padX * 1.2f
            canvas.drawRect(w - tw - 3f, 3f, w - 3f, th + 3f, fillPaint)
            canvas.drawText(badge, w - tw - 3f + padX, th * 0.78f + 3f, tinyPaint)
        }

        // 底部叠加进度条（贴在封面底部，非下方独立条）
        if (ratio >= 0f) {
            val bh = (h * 0.045f).coerceAtLeast(3f)
            val top = h - bh
            canvas.drawRect(0f, top, w, h, barBgPaint)
            canvas.drawRect(0f, top, w * ratio.coerceIn(0f, 1f), h, barFgPaint)
        }
    }

    /** 无实拍封面时的黑白占位：装订线 + 标题排版 */
    private fun drawPlaceholder(canvas: Canvas, w: Float, h: Float) {
        val spineX = w * 0.16f
        canvas.drawRect(spineX - 1f, 2f, spineX + 1f, h - 2f, fillPaint)

        val pad = w * 0.08f
        textPaint.textSize = min(w * 0.16f, h * 0.18f)
        drawWrapped(canvas, title, pad + spineX * 0.4f, pad, w - pad * 2f - spineX * 0.4f)
    }

    private fun drawWrapped(canvas: Canvas, text: String, x: Float, y: Float, maxW: Float) {
        if (text.isBlank()) return
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, maxW.toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(3)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
}

/**
 * 标准「返回」控件：所有二级页面左上角统一用它。
 *
 * 样式（12sp / CHIP 底 / 10×10 padding）和位置只在这里定义一次。纵向 padding
 * 1.3.8 从 6dp 提到 10dp：旧尺寸在 212PPI 上只有 5.7mm 高，墨水屏上点起来
 * 偏小；10×10dp 约 6.7mm，且高度与顶栏标题行更贴合，不会显得「贴着上沿」。
 * 1.3.4 之前每个页面自己 `header.addView(back)`，而 `mkHeader` 的标题 `weight=1`
 * 会把后加的控件一路挤到**右上角**，于是返回键时左时右。返回键只在 [mkHeader]
 * 的左侧槽位出现，页面不要再自己拼一份。
 */
fun Context.mkBackChip(
    label: String? = null,
    onClick: () -> Unit
): TextView {
    val b = mkText(label ?: getString(com.moyue.comic.R.string.back_arrow), 12f, false, INK)
    b.setPadding(dp(10), dp(10), dp(10), dp(10))
    b.minHeight = dp(40)
    b.gravity = Gravity.CENTER
    b.setBackgroundColor(CHIP)
    b.setOnClickListener { onClick() }
    return b
}

/**
 * 便捷：一行「返回（可选，永远在最左）+ 标题（占满剩余宽度）」，
 * 调用方拿到后再往右追加页面自己的控件（视图切换、页码等）。
 *
 * @param backLabel 返回键文案；文件名浏览这类语义是「上一级」的页面可以换文案，
 *                  但**位置和样式不变**，用户的操作习惯才是一致的。
 */
fun Context.mkHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    backLabel: String? = null
): LinearLayout {
    val ll = LinearLayout(this)
    ll.orientation = LinearLayout.HORIZONTAL
    ll.gravity = Gravity.CENTER_VERTICAL
    ll.setPadding(dp(12), dp(8), dp(12), dp(8))
    if (onBack != null) {
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.marginEnd = dp(10)
        ll.addView(mkBackChip(backLabel, onBack), lp)
    }
    ll.addView(mkText(title, 19f, true, INK), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    return ll
}

/**
 * 对话框正文的可滚动宿主（全站唯一入口）。
 *
 * 为什么不是直接 `AlertDialog.setView(content)`：它把正文区当作固定高度，
 * 内容比窗口高时下半截**没有滚动通道**，150% + 日文下「手动框本页 / 恢复本页自动」
 * 两行会直接落到屏幕外，用户以为功能不存在。这里统一包一层 ScrollView，
 * 并把高度封顶在屏幕的 62%（留出标题与底部按钮），内容再高也能滚到最后一行。
 *
 * 四处使用点：本书裁边、跳页、错误页密码框、设置页根目录。
 */
fun Context.mkDialogScrollHost(content: View): View {
    val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt().coerceAtLeast(dp(160))
    val sv = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cap)
        }
    }
    sv.isFillViewport = false
    sv.addView(content, FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ))
    return sv
}

/**
 * 对话框底部动作按钮的统一外观：黑底白字、最小 44dp、横向留白、文字可换行。
 * 全站对话框不再用 AlertDialog 的系统按钮（蓝字 / 小字号 / 三按钮挤一行）。
 */
fun Context.mkDialogActionChip(label: CharSequence, onClick: () -> Unit): TextView {
    val t = mkText(label, 14f, true, PAPER)
    t.gravity = Gravity.CENTER
    t.setPadding(dp(10), dp(10), dp(10), dp(10))
    t.minHeight = dp(44)
    t.setBackgroundColor(INK)
    t.setOnClickListener { onClick() }
    return t
}

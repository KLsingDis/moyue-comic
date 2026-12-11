package com.moyue.comic.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.moyue.comic.R
import com.moyue.comic.data.CropConfig
import com.moyue.comic.data.CropStore
import com.moyue.comic.data.PixelMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min

/**
 * 手动裁剪编辑器（1.4.0 M2，方案 §6）。
 *
 * 全屏 Dialog + 整页预览 + 框线 overlay：预览图**不裁边**，框外内容也看得见，
 * 用户清楚知道自己在裁什么。步进只重画 overlay 与读数，不解码、不全刷；
 * 「应用」才写 CropStore 并回到阅读页重渲染一次。
 *
 * 坐标一律是**整页比例**（见 [CropConfig]）：拖拽 / 步进只改 4 个 float，
 * 与解码尺寸、采样倍率、适配方式全部解耦。
 *
 * @param pageNo 1-based 页码（标题与「仅本页」作用域都用它）
 * @param pageCount 总页数（标题用）
 * @param existing 当前生效的手动框；null = 尚无手动框，载入预览后自动检测一次
 * @param initialScope 该框来自哪个作用域：重开编辑器时预选，避免「只改奇数页却写成仅本页」
 * @param decode 在后台线程解码整页（参数是预览框宽高，且**不得**带裁边）
 * @param onApply (作用域, 框比例)。框为整页时调用方按「删除该框」处理
 */
class CropEditorDialog(
    private val act: AppCompatActivity,
    private val pageNo: Int,
    private val pageCount: Int,
    private val existing: FloatArray?,
    initialScope: String = CropStore.SCOPE_PAGE,
    private val decode: (Int, Int) -> Bitmap?,
    private val onApply: (scope: String, rect: FloatArray) -> Unit
) : Dialog(act, android.R.style.Theme_Light_NoTitleBar_Fullscreen) {

    private lateinit var overlay: CropOverlayView
    private lateinit var readout: TextView
    private lateinit var loading: TextView
    private lateinit var stage: FrameLayout
    private lateinit var edgeChips: List<TextView>
    private lateinit var scopeChips: List<TextView>

    private var preview: Bitmap? = null
    private var loadJob: Job? = null
    private var closed = false

    /** 当前框（整页比例），四边内缩量换算见 [insetOf] */
    private var rect = floatArrayOf(0f, 0f, 1f, 1f)
    private var selEdge = 0
    private var scope = initialScope

    /** 预览框尺寸只认第一次有效测量；键盘/系统栏变化不重复解码 */
    private var loadedW = 0
    private var loadedH = 0

    private companion object {
        /** 与 PixelMath 同轴留 ≥2% 内容 */
        const val MIN_AXIS = 0.02f
        /** 同轴两边内缩之和上限 98% */
        const val MAX_INSET_SUM = 0.98f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val column = LinearLayout(act)
        column.orientation = LinearLayout.VERTICAL
        column.setBackgroundColor(PAPER)
        val baseBottom = act.dp(10)
        column.setPadding(0, 0, 0, baseBottom)

        column.addView(act.mkHeader(
            act.getString(R.string.crop_manual_title, pageNo, pageCount),
            onBack = { dismiss() }
        ))
        column.addView(act.mkLine())

        // 预览区：命中区域用 overlay 自己画，加载提示叠在中央
        stage = FrameLayout(act)
        stage.setBackgroundColor(PAPER)
        overlay = CropOverlayView(act)
        stage.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        loading = act.mkText(act.getString(R.string.crop_manual_loading), 13f, false, INK2)
        loading.gravity = Gravity.CENTER
        val lpLoading = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpLoading.gravity = Gravity.CENTER
        stage.addView(loading, lpLoading)
        stage.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            if (w <= 0 || h <= 0) return@addOnLayoutChangeListener
            if (w == loadedW && h == loadedH) return@addOnLayoutChangeListener
            loadedW = w
            loadedH = h
            loadPreview(w, h)
        }
        column.addView(stage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        // 预览最小高度：150% + 日文下控件区会把 stage 挤成 0，预览一糊就没法拖框
        stage.minimumHeight = act.dp(180)

        // 控件区可整体滚动：保证「自动 / 整页 / 取消 / 应用」在矮屏与 150% 档
        // 都够得到，而不是被推到屏幕外（旧版最后一行 y≈1008/1024）。
        val controls = LinearLayout(act)
        controls.orientation = LinearLayout.VERTICAL

        readout = act.mkText("", 13f, false, INK)
        readout.gravity = Gravity.CENTER
        readout.setPadding(act.dp(12), act.dp(8), act.dp(12), act.dp(8))
        controls.addView(readout, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // 选边 chips：拖动或点选都归一到这里，步进只作用于选中边
        val edgeLabels = listOf(
            act.getString(R.string.crop_manual_edge_top),
            act.getString(R.string.crop_manual_edge_bottom),
            act.getString(R.string.crop_manual_edge_left),
            act.getString(R.string.crop_manual_edge_right)
        )
        val edges = ArrayList<TextView>()
        val edgeRow = LinearLayout(act)
        edgeRow.orientation = LinearLayout.HORIZONTAL
        edgeRow.setPadding(act.dp(12), 0, act.dp(12), 0)
        for (i in edgeLabels.indices) {
            val c = chip(edgeLabels[i], i == selEdge)
            c.setOnClickListener {
                if (selEdge == i) return@setOnClickListener
                selEdge = i
                styleChips(edges, selEdge)
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(act.dp(3), 0, act.dp(3), 0)
            edgeRow.addView(c, lp)
            edges.add(c)
        }
        edgeChips = edges
        controls.addView(edgeRow)

        controls.addView(act.mkSpace(4))

        // 步进：−5% / −1% / +1% / +5%（“+”= 多裁一点，读数同步变大）
        val stepRow = LinearLayout(act)
        stepRow.orientation = LinearLayout.HORIZONTAL
        stepRow.setPadding(act.dp(12), 0, act.dp(12), 0)
        val steps = listOf(-5, -1, 1, 5)
        for (s in steps) {
            val t = act.mkText(if (s > 0) "+$s%" else "$s%", 13f, false, INK)
            t.gravity = Gravity.CENTER
            t.setPadding(act.dp(6), act.dp(12), act.dp(6), act.dp(12))
            t.minHeight = act.dp(40)
            t.setBackgroundColor(CHIP)
            t.setOnClickListener { step(s / 100f) }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(act.dp(3), 0, act.dp(3), 0)
            stepRow.addView(t, lp)
        }
        controls.addView(stepRow)

        controls.addView(act.mkSpace(4))

        // 作用域：仅本页 / 全书 / 奇数页 / 偶数页（页码 1-based）
        val scopeOptions = listOf(
            CropStore.SCOPE_PAGE,
            CropStore.SCOPE_ALL,
            CropStore.SCOPE_ODD,
            CropStore.SCOPE_EVEN
        )
        val scopeLabels = listOf(
            act.getString(R.string.crop_manual_scope_page),
            act.getString(R.string.crop_manual_scope_all),
            act.getString(R.string.crop_manual_scope_odd),
            act.getString(R.string.crop_manual_scope_even)
        )
        val scopes = ArrayList<TextView>()
        val scopeRow = LinearLayout(act)
        scopeRow.orientation = LinearLayout.HORIZONTAL
        scopeRow.setPadding(act.dp(12), 0, act.dp(12), 0)
        val scopeIndex = scopeOptions.indexOf(scope).coerceAtLeast(0)
        for (i in scopeOptions.indices) {
            val c = chip(scopeLabels[i], i == scopeIndex)
            c.setOnClickListener {
                if (scope == scopeOptions[i]) return@setOnClickListener
                scope = scopeOptions[i]
                styleChips(scopes, scopeOptions.indexOf(scope))
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(act.dp(3), 0, act.dp(3), 0)
            scopeRow.addView(c, lp)
            scopes.add(c)
        }
        scopeChips = scopes
        controls.addView(scopeRow)

        controls.addView(act.mkSpace(8))

        // 底部动作：自动检测 / 整页 / 取消 / 应用
        val actionRow = LinearLayout(act)
        actionRow.orientation = LinearLayout.HORIZONTAL
        actionRow.setPadding(act.dp(12), 0, act.dp(12), 0)
        val actions = listOf(
            Triple(act.getString(R.string.crop_manual_auto), false) { autoDetect() },
            Triple(act.getString(R.string.crop_manual_full), false) { setFullPage() },
            Triple(act.getString(R.string.cancel), false) { dismiss() },
            Triple(act.getString(R.string.ok), true) { apply() }
        )
        for ((label, filled, action) in actions) {
            val t = act.mkText(label, 14f, true, if (filled) PAPER else INK)
            t.gravity = Gravity.CENTER
            t.setPadding(act.dp(6), act.dp(12), act.dp(6), act.dp(12))
            t.minHeight = act.dp(44)
            t.setBackgroundColor(if (filled) INK else CHIP)
            t.setOnClickListener { action() }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(act.dp(3), 0, act.dp(3), 0)
            actionRow.addView(t, lp)
        }
        controls.addView(actionRow)

        val controlsMaxH = (act.resources.displayMetrics.heightPixels * 0.46f).toInt()
            .coerceAtLeast(act.dp(160))
        val controlsScroll = object : android.widget.ScrollView(act) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = View.MeasureSpec.makeMeasureSpec(
                    controlsMaxH, View.MeasureSpec.AT_MOST
                )
                super.onMeasure(widthMeasureSpec, cap)
            }
        }
        controlsScroll.isFillViewport = false
        controlsScroll.addView(controls, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        column.addView(controlsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        setContentView(column)
        // 铺到状态栏/导航栏底下，纸色连成整屏；再用 insets 把可点内容让回安全区。
        window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
        ViewCompat.setOnApplyWindowInsetsListener(column) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, baseBottom + bars.bottom)
            insets
        }
        overlay.onEdgePicked = { edge ->
            selEdge = edge
            styleChips(edgeChips, edge)
        }
        overlay.onDragEnd = {
            // 拖动只改 overlay 的框；抬手才把结果收回对话框并落定读数
            overlay.copyRect(rect)
            CropConfig.clampFractions(rect)?.let { System.arraycopy(it, 0, rect, 0, 4) }
            overlay.setRect(rect)
            refreshReadout()
        }
        refreshReadout()
    }

    override fun onStart() {
        super.onStart()
        window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setBackgroundDrawable(ColorDrawable(PAPER))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            // 全屏主题自带 FLAG_FULLSCREEN，会把状态栏整条藏成黑带。恢复状态栏，
            // 再自己画纸色背景 + 深色图标。Dialog 默认不参与系统栏着色，
            // 必须补 FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS，否则 statusBarColor 不生效。
            clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = PAPER
            navigationBarColor = PAPER
            WindowInsetsControllerCompat(this, decorView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
    }

    override fun dismiss() {
        if (closed) return
        closed = true
        loadJob?.cancel()
        if (::overlay.isInitialized) overlay.setBitmap(null)
        preview?.recycle()
        preview = null
        super.dismiss()
    }

    // ------------------------------------------------------------ 预览与框

    private fun loadPreview(w: Int, h: Int) {
        loading.text = act.getString(R.string.crop_manual_loading)
        loading.visibility = View.VISIBLE
        loadJob?.cancel()
        loadJob = act.lifecycleScope.launch {
            val made = withContext(Dispatchers.IO) {
                try {
                    val raw = decode(w, h) ?: return@withContext null
                    val fit = PixelMath.fitSize(raw.width, raw.height, w, h)
                    if (fit[0] <= 0 || fit[1] <= 0) {
                        raw.recycle()
                        return@withContext null
                    }
                    // 预览只求「整页看得见、框对得准」，不追求 1:1 阅读锐度；
                    // decode 已按目标采样，这里最多再缩 2 倍，一次双线性足够。
                    if (fit[0] == raw.width && fit[1] == raw.height) raw
                    else {
                        val scaled = try {
                            Bitmap.createScaledBitmap(raw, fit[0], fit[1], true)
                        } catch (t: Throwable) {
                            null
                        }
                        if (scaled != null && scaled !== raw) raw.recycle()
                        else if (scaled == null) raw.recycle()
                        scaled
                    }
                } catch (t: Throwable) {
                    null
                }
            }
            if (closed || !isShowing) {
                made?.recycle()
                return@launch
            }
            if (made == null) {
                loading.text = act.getString(R.string.crop_manual_failed)
                return@launch
            }
            preview?.let { if (it !== made) it.recycle() }
            preview = made
            loading.visibility = View.GONE
            overlay.setBitmap(made)

            // 已有手动框就从它开始；否则先跑一次自动检测，给一个合理起点
            val seed = CropConfig.clampFractions(existing)
            if (seed != null) {
                setRect(seed)
            } else {
                val auto = detect()
                if (auto != null) setRect(auto) else setRect(rect)
            }
        }
    }

    /** 光标当前框；比例 → 像素比例，右/下开区间 */
    private fun detect(): FloatArray? {
        val b = preview ?: return null
        val w = b.width
        val h = b.height
        if (w <= 0 || h <= 0) return null
        val argb = try {
            IntArray(w * h)
        } catch (t: Throwable) {
            return null
        }
        try {
            b.getPixels(argb, 0, w, 0, 0, w, h)
        } catch (t: Throwable) {
            return null
        }
        val r = PixelMath.contentRect(
            w, h, argb, margin = 1, level = PixelMath.CropLevel.CONSERVATIVE
        ) ?: return null
        return CropConfig.clampFractions(
            floatArrayOf(
                r[0].toFloat() / w,
                r[1].toFloat() / h,
                r[2].toFloat() / w,
                r[3].toFloat() / h
            )
        )
    }

    private fun autoDetect() {
        if (preview == null) return
        val g = act
        // 获取像素 + 判白在后台跑；A7 上一张 ~600×800 预览约几十毫秒
        act.lifecycleScope.launch {
            val auto = withContext(Dispatchers.IO) { detect() }
            if (closed) return@launch
            if (auto == null) {
                android.widget.Toast.makeText(
                    g, g.getString(R.string.crop_manual_no_content),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            setRect(auto)
        }
    }

    private fun setFullPage() {
        setRect(floatArrayOf(0f, 0f, 1f, 1f))
    }

    private fun setRect(r: FloatArray) {
        val c = CropConfig.clampFractions(r) ?: return
        System.arraycopy(c, 0, rect, 0, 4)
        overlay.setRect(rect)
        refreshReadout()
    }

    private fun apply() {
        val out = CropConfig.clampFractions(rect) ?: return
        val chosen = scope
        dismiss()
        onApply(chosen, out)
    }

    // ------------------------------------------------------------ 步进与读数

    /** 第 [edge] 边的内缩比例（0=上、1=下、2=左、3=右） */
    private fun insetOf(edge: Int): Float = when (edge) {
        0 -> rect[1]
        1 -> 1f - rect[3]
        2 -> rect[0]
        else -> 1f - rect[2]
    }

    /**
     * 把第 [edge] 边设到内缩 [inset]。
     * 同轴两边之和 ≤98%、每轴 ≥2% 在写入前就夹住，避免 clampFractions 事后
     * 反向缩放另一条边（拖动时另一条边跟着动会显得「框不跟手」）。
     */
    private fun setInset(edge: Int, inset: Float) {
        val otherInset = when (edge) {
            0 -> 1f - rect[3]
            1 -> rect[1]
            2 -> 1f - rect[2]
            else -> rect[0]
        }
        val maxByAxis = 1f - MIN_AXIS - otherInset
        val maxBySum = MAX_INSET_SUM - otherInset
        val maxInset = min(maxByAxis, maxBySum).coerceIn(0f, MAX_INSET_SUM)
        val v = inset.coerceIn(0f, maxInset)
        when (edge) {
            0 -> rect[1] = v
            1 -> rect[3] = 1f - v
            2 -> rect[0] = v
            else -> rect[2] = 1f - v
        }
        CropConfig.clampFractions(rect)?.let { System.arraycopy(it, 0, rect, 0, 4) }
    }

    /** 步进：delta 为正 = 这一边多裁；只改 overlay 与读数 */
    private fun step(delta: Float) {
        setInset(selEdge, insetOf(selEdge) + delta)
        overlay.setRect(rect)
        refreshReadout()
    }

    private fun refreshReadout() {
        readout.text = act.getString(
            R.string.crop_manual_readout,
            Math.round(insetOf(0) * 100).coerceIn(0, 100),
            Math.round(insetOf(1) * 100).coerceIn(0, 100),
            Math.round(insetOf(2) * 100).coerceIn(0, 100),
            Math.round(insetOf(3) * 100).coerceIn(0, 100)
        )
    }

    // ------------------------------------------------------------ 控件样式

    private fun chip(label: String, on: Boolean): TextView {
        val t = act.mkText(label, 13f, on, if (on) PAPER else INK)
        t.gravity = Gravity.CENTER
        t.setPadding(act.dp(4), act.dp(10), act.dp(4), act.dp(10))
        t.minHeight = act.dp(40)
        t.setBackgroundColor(if (on) INK else CHIP)
        return t
    }

    private fun styleChips(chips: List<TextView>, index: Int) {
        for (i in chips.indices) {
            val on = i == index
            val c = chips[i]
            c.setBackgroundColor(if (on) INK else CHIP)
            c.setTextColor(if (on) PAPER else INK)
            c.setTypeface(
                android.graphics.Typeface.DEFAULT,
                if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
            )
        }
    }
}

/**
 * 整页预览 + 裁剪框。框外**不画遮罩**：墨水屏只有 16 级灰，半透明遮罩就是
 * 一块灰，会把框外内容盖成「已经被裁掉」的错觉。
 *
 * 手势：按下时选最近的一条边（≤32dp），拖动实时跟手；抬手只更新读数，
 * 不触发解码 / 全刷。
 */
class CropOverlayView(ctx: Context) : View(ctx) {

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeJoin = Paint.Join.MITER
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeCap = Paint.Cap.SQUARE
    }

    /** 四边中点短把手：比框线粗一档，一眼看出可以拖 */
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.STROKE
        strokeWidth = context.dp(3).toFloat()
        strokeCap = Paint.Cap.SQUARE
    }
    private val dst = RectF()
    private val frame = RectF()

    private var bitmap: Bitmap? = null
    private val rect = floatArrayOf(0f, 0f, 1f, 1f)
    private var dragEdge = -1

    /** 按下 / 选边回调：0=上 1=下 2=左 3=右 */
    var onEdgePicked: ((Int) -> Unit)? = null

    /** 抬手回调：此时才更新百分比读数 */
    var onDragEnd: (() -> Unit)? = null

    fun setBitmap(b: Bitmap?) {
        bitmap = b
        computeDst()
        invalidate()
    }

    fun setRect(r: FloatArray) {
        if (r.size < 4) return
        System.arraycopy(r, 0, rect, 0, 4)
        sanitize()
        invalidate()
    }

    fun copyRect(out: FloatArray) {
        for (i in 0 until 4) out[i] = rect[i]
    }

    private fun computeDst() {
        val b = bitmap ?: return
        if (width <= 0 || height <= 0 || b.width <= 0 || b.height <= 0) return
        val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s
        val h = b.height * s
        dst.set(
            (width - w) / 2f,
            (height - h) / 2f,
            (width + w) / 2f,
            (height + h) / 2f
        )
    }

    private fun computeFrame() {
        frame.set(
            dst.left + rect[0] * dst.width(),
            dst.top + rect[1] * dst.height(),
            dst.left + rect[2] * dst.width(),
            dst.top + rect[3] * dst.height()
        )
    }

    private fun sanitize() {
        for (i in 0 until 4) if (rect[i].isNaN()) rect[i] = if (i < 2) 0f else 1f
        rect[0] = rect[0].coerceIn(0f, 1f)
        rect[1] = rect[1].coerceIn(0f, 1f)
        rect[2] = rect[2].coerceIn(0f, 1f)
        rect[3] = rect[3].coerceIn(0f, 1f)
        if (rect[0] > rect[2]) { val t = rect[0]; rect[0] = rect[2]; rect[2] = t }
        if (rect[1] > rect[3]) { val t = rect[1]; rect[1] = rect[3]; rect[3] = t }
        val minAxis = 0.02f
        if (rect[2] - rect[0] < minAxis) {
            val c = (rect[0] + rect[2]) / 2f
            rect[0] = (c - minAxis / 2f).coerceIn(0f, 1f - minAxis)
            rect[2] = rect[0] + minAxis
        }
        if (rect[3] - rect[1] < minAxis) {
            val c = (rect[1] + rect[3]) / 2f
            rect[1] = (c - minAxis / 2f).coerceIn(0f, 1f - minAxis)
            rect[3] = rect[1] + minAxis
        }
        // 同轴两边内缩和 ≤98%（与 CropConfig.MAX_INSET_SUM 同口径）
        shrinkInsets(0, 2)
        shrinkInsets(1, 3)
    }

    private fun shrinkInsets(lo: Int, hi: Int) {
        val a = rect[lo]
        val b = 1f - rect[hi]
        val sum = a + b
        if (sum > 0.98f && sum > 0f) {
            val k = 0.98f / sum
            rect[lo] = a * k
            rect[hi] = 1f - b * k
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeDst()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bitmap ?: return
        if (b.isRecycled || dst.isEmpty) return

        canvas.drawBitmap(b, null, dst, bmpPaint)

        computeFrame()
        val gap = context.dp(10).toFloat()

        // 框线 + 四角标记（8~10dp，方向向外，像裁切标记）
        canvas.drawRect(frame, framePaint)
        canvas.drawLine(frame.left, frame.top, frame.left + gap, frame.top, handlePaint)
        canvas.drawLine(frame.left, frame.top, frame.left, frame.top + gap, handlePaint)
        canvas.drawLine(frame.right, frame.top, frame.right - gap, frame.top, handlePaint)
        canvas.drawLine(frame.right, frame.top, frame.right, frame.top + gap, handlePaint)
        canvas.drawLine(frame.left, frame.bottom, frame.left + gap, frame.bottom, handlePaint)
        canvas.drawLine(frame.left, frame.bottom, frame.left, frame.bottom - gap, handlePaint)
        canvas.drawLine(frame.right, frame.bottom, frame.right - gap, frame.bottom, handlePaint)
        canvas.drawLine(frame.right, frame.bottom, frame.right, frame.bottom - gap, handlePaint)

        // 四边中点短把手：告诉用户「这里可以拖」
        val cx = frame.centerX()
        val cy = frame.centerY()
        val half = context.dp(10).toFloat()
        canvas.drawLine(cx - half, frame.top, cx + half, frame.top, midPaint)
        canvas.drawLine(cx - half, frame.bottom, cx + half, frame.bottom, midPaint)
        canvas.drawLine(frame.left, cy - half, frame.left, cy + half, midPaint)
        canvas.drawLine(frame.right, cy - half, frame.right, cy + half, midPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || dst.isEmpty) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                computeFrame()
                val tol = context.dp(32).toFloat()
                if (event.x < dst.left - tol || event.x > dst.right + tol ||
                    event.y < dst.top - tol || event.y > dst.bottom + tol
                ) return false
                val d = floatArrayOf(
                    abs(event.y - frame.top),
                    abs(event.y - frame.bottom),
                    abs(event.x - frame.left),
                    abs(event.x - frame.right)
                )
                var best = 0
                for (i in 1..3) if (d[i] < d[best]) best = i
                if (d[best] > tol) return false
                dragEdge = best
                onEdgePicked?.invoke(best)
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragEdge < 0) return false
                val fx = ((event.x - dst.left) / dst.width()).coerceIn(0f, 1f)
                val fy = ((event.y - dst.top) / dst.height()).coerceIn(0f, 1f)
                when (dragEdge) {
                    0 -> rect[1] = fy
                    1 -> rect[3] = fy
                    2 -> rect[0] = fx
                    else -> rect[2] = fx
                }
                sanitize()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragEdge >= 0) {
                    dragEdge = -1
                    onDragEnd?.invoke()
                }
                return true
            }
        }
        return false
    }
}

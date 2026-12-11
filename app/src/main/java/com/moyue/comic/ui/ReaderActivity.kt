package com.moyue.comic.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.BookmarkStore
import com.moyue.comic.data.CropConfig
import com.moyue.comic.data.CropStore
import com.moyue.comic.data.PageImage
import com.moyue.comic.data.PageSource
import com.moyue.comic.data.PageSources
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.data.PixelMath
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

class ReaderActivity : AppCompatActivity() {

    private lateinit var series: VirtualSeries
    private var index: Int = 0
    private var total: Int = 0

    private lateinit var rootView: FrameLayout
    private lateinit var pageArea: FrameLayout
    private lateinit var image: ImageView
    private lateinit var loading: TextView
    private lateinit var indicator: TextView
    private lateinit var hint: TextView
    private lateinit var topOverlay: LinearLayout
    private lateinit var bottomOverlay: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var topDivider: View
    private lateinit var fitChip: TextView
    private lateinit var cropChip: TextView
    private lateinit var rtlChip: TextView
    private lateinit var spreadChip: TextView
    private lateinit var thumbChip: TextView
    private lateinit var refreshChip: TextView
    private lateinit var seekBar: android.widget.SeekBar
    private lateinit var seekLabel: TextView
    private lateinit var zones: LinearLayout
    private lateinit var segArrow: TextView
    private lateinit var segNext: TextView
    private lateinit var scaleDetector: android.view.ScaleGestureDetector

    private var source: PageSource? = null
    private var lastSave = 0L
    private var current: Bitmap? = null

    /** 正在进行的渲染任务：新翻页会先取消它，避免串行排队（RAR 解码是 @Synchronized） */
    private var renderJob: Job? = null

    /** 预取好的下一页（index → 位图）；只留一页，翻页用它省一次解码 */
    /** 预取好的一页：位图 + 诊断信息 + 生成时的设置签名（签名不符就不能用） */
    private class Prefetch(
        val index: Int,
        val bitmap: Bitmap,
        val cropped: Boolean,
        val sig: String,
        val sharpenMs: Long = 0L,
        val cuts: IntArray = intArrayOf(0),
        val cropNote: String = "off",
        val spreadPart: Int = 0,
        val isSpread: Boolean = false
    )

    private var prefetched: Prefetch? = null
    private var prefetchJob: Job? = null

    private var spreadPart = 0
    private var currentIsSpread = false
    private var zoomScale = 1f
    private var panOffsetX = 0f
    private var panStartX = 0f
    private var lastTapAt = 0L

    /** 适应宽度模式下，页面比屏幕高时允许上下拖动 */
    private var panOffsetY = 0
    private var panMaxY = 0
    /** 当前段允许拖动的纵向范围（段首行 .. 段尾 − 视口高）；段装得下时二者相等 */
    private var panMinY = 0
    private var panTouchY = 0f
    private var panTouchX = 0f
    private var panStartOffset = 0
    private var panned = false

    /**
     * 分页切点（1.3.9）：每段起始行，末段隐含到页底；单段恒 [0]。
     * 由 [PageImage.prepare] 在后台线程算好，切点只落在全宽纸白沟或面板横框线上。
     */
    private var segStarts = intArrayOf(0)
    private var segIndex = 0

    /**
     * 上次退出时停在哪一段（0 基）。只在「恢复到上次进度」这条路径上设置，
     * 首次渲染该页时消费掉；翻页 / 跳页一律回到第 1 段。
     */
    private var restoreSeg = -1

    private var sessionStart = 0L
    private var flips = 0

    /** 上次渲染时的画质相关设置；回到前台发现变了就重渲染一页 */
    private var renderSig: String = ""

    /** 首帧等测量的重试次数（防止永久空转） */
    private var layoutWaits = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 沉浸式全屏：布局延伸到状态栏/导航栏下面，再主动把两条系统栏藏起来。
        // 只作用于阅读页，书架/浏览/设置的行为不变。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val id = intent.getStringExtra("seriesId") ?: ""
        val s = SeriesRepo.get(id)
        if (s == null) {
            fail("DAMAGED")
            return
        }
        series = s

        total = if (series.format == "pdf") series.entries.firstOrNull()?.pageCount ?: 0
        else series.entries.size
        if (total <= 0) {
            fail("DAMAGED")
            return
        }

        index = intent.getIntExtra("startIndex", 0).coerceIn(0, total - 1)

        // 回落到上次进度（统一进度键）
        // 入口（书架 / 网格 / 详情页）都会显式传 startIndex，只有「传的页 == 存的那页」
        // 才把段号一起恢复；书签 / 长按跳页到别的页仍从页首开始。
        val startExtra = intent.getIntExtra("startIndex", -1)
        ProgressStore.getWork(this, series.packageId, series.seriesId)?.let { p ->
            if (!p.hasProgress) return@let
            if (startExtra < 0) {
                index = (p.pageIndex - 1).coerceIn(0, total - 1)
                restoreSeg = p.segIndex
            } else if (p.pageIndex - 1 == index) {
                restoreSeg = p.segIndex
            }
        }

        setContentView(buildUi())
        installImmersiveInsets()
        applyImmersive()
        sessionStart = System.currentTimeMillis()
        openSource()
    }

    /**
     * 藏起状态栏与导航栏，只允许从屏幕边缘临时划出（划出后自动收回）。
     * 对话框关闭 / 从设置页回来都会重新调用，避免系统栏永久回到屏幕上。
     */
    private fun applyImmersive() {
        if (!::rootView.isInitialized) return
        // 必须把 decorView 交给 compat 控制器：API < 30 时它退化成
        // View.setSystemUiVisibility，只对窗口根生效；传内容视图（rootView 的父级
        // 是 android.R.id.content）在 Android 8.1 上标志位传不到 WindowManager，
        // 系统栏根本不会隐藏（真机 EPD106A / API 27 实测红过一轮）。
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** 浮层工具栏补系统栏 inset；pageArea 仍是整屏，不受影响。 */
    private fun installImmersiveInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topOverlay.updatePadding(top = bars.top)
            // 快捷栏底部安全间距：150% 档最后一行会贴着屏幕下沿，留 6dp 呼吸位
        bottomOverlay.updatePadding(bottom = bars.bottom + dp(6))
            insets
        }
    }

    /**
     * 跳错误页时把「怎么回来」一起带上，否则用户输完密码无处可去。
     */
    private fun fail(kind: String) {
        val i = Intent(this, ErrorActivity::class.java).putExtra("kind", kind)
        if (::series.isInitialized) {
            i.putExtra("seriesId", series.seriesId)
            i.putExtra("packageId", series.packageId)
            i.putExtra("packagePath", series.packagePath)
            i.putExtra("sourceType", series.sourceType)
            i.putExtra("startIndex", index)
        }
        startActivity(i)
        finish()
    }

    /** 解析包来源（普通路径或 SAF 导入缓存）→ 统一 PageSource */
    private fun openSource() {
        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val opened = withContext(Dispatchers.IO) {
                try {
                    val file = SourceResolver.resolve(this@ReaderActivity, series.packagePath, series.sourceType)
                        ?: return@withContext null
                    val pw = PasswordStore.get(series.packageId)
                    val src = PageSources.open(file, series.format, series.entries.map { it.path }, pw)
                    if (src.pageCount <= 0) {
                        try { src.close() } catch (e: Exception) { }
                        null
                    } else src
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    null
                } catch (e: Exception) {
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (opened == null) {
                fail(errKind)
                return@launch
            }
            // 加密包：能列出条目但解不出图，直接引导输入密码（不要显示成「文件损坏」）
            if (opened.encrypted && PasswordStore.get(series.packageId).isNullOrEmpty()) {
                try { opened.close() } catch (e: Exception) { }
                Analytics.log(this@ReaderActivity, "password_needed",
                    "fmt" to series.format, "n" to total)
                fail("ENCRYPTED")
                return@launch
            }
            source = opened
            // RAR 固实包：跳页需顺序解压，给一次性明确提示（PRD 6.4-C）
            if (opened.solid) {
                hint.visibility = View.VISIBLE
                hint.text = getString(com.moyue.comic.R.string.reader_solid_hint)
            }
            render()
        }
    }

    /**
     * 布局结构（这是「画面被裁剪」的根因修复）：
     *
     * ```
     * FrameLayout root
     *  └ LinearLayout (vertical)
     *     ├ topBar        ← 固定占高，隐藏时用 INVISIBLE，不改变其它尺寸
     *     └ pageArea      ← weight=1，图片只在这里画
     *        ├ ImageView
     *        ├ zones       ← 三段点击区，只覆盖图片区
     *        └ hint
     * ```
     *
     * 旧实现把 image / zones / topBar 三个 View 都 MATCH_PARENT 叠在同一个
     * FrameLayout 里，于是顶栏**压在图片上**，页面顶部永远少一条 —— 用户看到的
     * 「裁剪」。而且顶栏显隐会改变可见图片面积，墨水屏上等于每次都要重排。
     */
    private fun buildUi(): View {
        rootView = FrameLayout(this)
        rootView.setBackgroundColor(PAPER)

        // 全屏沉浸布局：pageArea 占满整个屏幕高度（释放原 149px 顶栏高度），
        // 顶栏与底部快捷栏作为浮层叠在上层，显隐完全不改变 pageArea 尺寸，零重排闪动。
        pageArea = FrameLayout(this)
        pageArea.setBackgroundColor(PAPER)
        pageArea.tag = "reader_page_area"

        image = ImageView(this)
        image.scaleType = ImageView.ScaleType.MATRIX
        pageArea.addView(image, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        zones = LinearLayout(this)
        zones.orientation = LinearLayout.HORIZONTAL
        val left = View(this); val mid = View(this); val right = View(this)
        installZone(left) {
            zoneTap(ReaderTapZones.actionFor(ReaderTapZones.Zone.LEFT, Prefs.rtlRead(this)))
        }
        installZone(right) {
            zoneTap(ReaderTapZones.actionFor(ReaderTapZones.Zone.RIGHT, Prefs.rtlRead(this)))
        }
        installZone(mid) { zoneTap(ReaderTapZones.Action.MENU) }
        zones.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        zones.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        zones.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        pageArea.addView(zones, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 分段页的常驻按钮：只走段、不翻页。位置固定右下角，仅段数 >1 时显示；
        // 显隐用 INVISIBLE/GONE 不影响 pageArea 尺寸（它是浮层）。
        segNext = mkText("", 13f, false, INK)
        segNext.gravity = Gravity.CENTER
        segNext.setPadding(dp(12), dp(8), dp(12), dp(8))
        segNext.minHeight = dp(40)
        segNext.setBackgroundColor(CHIP)
        segNext.visibility = View.GONE
        segNext.tag = "reader_seg_next"
        segNext.setOnClickListener {
            val dir = ReaderTapZones.segmentButtonDirection(segIndex, segStarts.size)
            ReaderTapZones.segmentTarget(segIndex, segStarts.size, dir)?.let { jumpToSegment(it) }
        }
        val lpSeg = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpSeg.gravity = Gravity.BOTTOM or Gravity.END
        lpSeg.setMargins(0, 0, dp(12), dp(16))
        pageArea.addView(segNext, lpSeg)

        loading = mkText(getString(com.moyue.comic.R.string.loading), 13f, false, INK2)
        loading.gravity = Gravity.CENTER
        val lpL = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpL.gravity = Gravity.CENTER
        loading.visibility = View.INVISIBLE
        pageArea.addView(loading, lpL)

        hint = mkText("", 11f, false, INK2)
        hint.setPadding(dp(14), dp(6), dp(14), dp(6))
        hint.setBackgroundColor(CHIP)
        hint.visibility = View.GONE
        val lpHint = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpHint.gravity = Gravity.BOTTOM or Gravity.START
        lpHint.setMargins(dp(12), 0, 0, dp(16))
        pageArea.addView(hint, lpHint)

        rootView.addView(pageArea, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 顶部浮层工具栏（默认隐藏，点击中央区域呼出）
        topOverlay = LinearLayout(this)
        topOverlay.orientation = LinearLayout.VERTICAL
        topOverlay.setBackgroundColor(PAPER)
        topOverlay.visibility = View.GONE

        topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setBackgroundColor(PAPER)
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8))

        val back = mkBackChip {
            saveProgress(true)
            finish()
        }
        topBar.addView(back)

        val title = mkText(displaySeriesTitle(series.title), 14f, false, INK)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        val titleLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        titleLp.marginStart = dp(8)
        topBar.addView(title, titleLp)

        indicator = mkText("", 13f, false, INK)
        indicator.tag = "reader_page_indicator"
        topBar.addView(indicator)

        segArrow = mkText("▼", 12f, false, INK2)
        segArrow.setPadding(dp(6), dp(2), dp(6), dp(2))
        segArrow.setBackgroundColor(CHIP)
        segArrow.visibility = View.INVISIBLE
        val lpArrow = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpArrow.marginStart = dp(6)
        topBar.addView(segArrow, lpArrow)

        topOverlay.addView(topBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        topDivider = mkLine()
        topOverlay.addView(topDivider)

        rootView.addView(topOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
        ))

        // 底部浮层快捷栏（进度条 + 两行快捷控制）
        bottomOverlay = LinearLayout(this)
        bottomOverlay.orientation = LinearLayout.VERTICAL
        bottomOverlay.setBackgroundColor(PAPER)
        bottomOverlay.visibility = View.GONE
        bottomOverlay.addView(mkLine())

        val seekRow = LinearLayout(this)
        seekRow.orientation = LinearLayout.HORIZONTAL
        seekRow.gravity = Gravity.CENTER_VERTICAL
        seekRow.setPadding(dp(12), dp(8), dp(12), dp(4))
        seekBar = android.widget.SeekBar(this)
        seekBar.max = (total - 1).coerceAtLeast(0)
        seekBar.progress = index.coerceIn(0, seekBar.max)
        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) seekLabel.text = "${progress + 1} / $total"
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                val targetIdx = (sb?.progress ?: index).coerceIn(0, (total - 1).coerceAtLeast(0))
                if (targetIdx != index) {
                    index = targetIdx
                    spreadPart = 0
                    panOffsetY = 0
                    panOffsetX = 0f
                    zoomScale = 1f
                    render()
                }
            }
        })
        seekLabel = mkText("${index + 1} / $total", 12f, false, INK)
        seekLabel.setPadding(dp(8), 0, 0, 0)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        seekRow.addView(seekLabel)
        bottomOverlay.addView(seekRow)

        fun mkQuickRow(): LinearLayout {
            val r = LinearLayout(this)
            r.orientation = LinearLayout.HORIZONTAL
            r.gravity = Gravity.CENTER_VERTICAL
            r.setPadding(dp(8), dp(4), dp(8), dp(6))
            return r
        }

        val barRow1 = mkQuickRow()
        val barRow2 = mkQuickRow()

        fun quickChip(row: LinearLayout, onClick: () -> Unit): TextView {
            val t = mkText("", 12f, false, INK)
            t.gravity = Gravity.CENTER
            // 横向留白放在 chip 内部：150% + 日文下长标签会自动换行，
            // 旧版 4dp 内边距会让文字贴到背景边缘，看起来像被裁掉。
            t.setPadding(dp(8), dp(10), dp(8), dp(10))
            t.minHeight = dp(40)
            t.setBackgroundColor(CHIP)
            t.setOnClickListener { onClick() }
            // 同行 chip 恒等高（MATCH_PARENT + 父行 wrap_content，LinearLayout
            // 会按最高那个统一高度），修掉「高低不齐」。
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(3), 0, dp(3), 0)
            row.addView(t, lp)
            return t
        }

        fitChip = quickChip(barRow1) {
            val next = if (Prefs.fitMode(this) == Prefs.FIT_WIDTH) Prefs.FIT_PAGE else Prefs.FIT_WIDTH
            Prefs.setFitMode(this, next)
            updateQuickBar()
            restoreSeg = -1
            segIndex = 0
            panOffsetY = 0
            panOffsetX = 0f
            zoomScale = 1f
            render()
        }
        cropChip = quickChip(barRow1) { showCropBookDialog() }
        rtlChip = quickChip(barRow1) {
            Prefs.setRtlRead(this, !Prefs.rtlRead(this))
            updateQuickBar()
            toast(getString(
                if (Prefs.rtlRead(this)) com.moyue.comic.R.string.reader_dir_rtl
                else com.moyue.comic.R.string.reader_dir_ltr
            ))
            if (Prefs.splitSpread(this) && currentIsSpread) {
                panOffsetY = 0
                render()
            }
        }
        spreadChip = quickChip(barRow1) {
            Prefs.setSplitSpread(this, !Prefs.splitSpread(this))
            spreadPart = 0
            panOffsetY = 0
            panOffsetX = 0f
            zoomScale = 1f
            updateQuickBar()
            render()
        }

        thumbChip = quickChip(barRow2) {
            if (source == null) return@quickChip
            toggleBar()
            openPageGrid()
        }
        thumbChip.text = getString(com.moyue.comic.R.string.reader_thumb)

        refreshChip = quickChip(barRow2) {
            val ok = EinkRefresh.fullRefresh(image)
            if (!ok && Prefs.flashFallback(this)) EinkRefresh.flash(rootView)
        }
        refreshChip.text = getString(com.moyue.comic.R.string.reader_full_refresh)

        val settingsChip = quickChip(barRow2) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        settingsChip.text = getString(com.moyue.comic.R.string.reader_menu_quality)

        bottomOverlay.addView(barRow1)
        bottomOverlay.addView(barRow2)
        rootView.addView(bottomOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))

        scaleDetector = android.view.ScaleGestureDetector(
            this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val next = (zoomScale * detector.scaleFactor).coerceIn(1f, 2.5f)
                    if (kotlin.math.abs(next - zoomScale) > 0.005f) {
                        zoomScale = next
                        current?.let { applyMatrix(it, pageBox()) }
                    }
                    return true
                }
            }
        )

        updateQuickBar()
        return rootView
    }

    private fun updateQuickBar() {
        val fitW = Prefs.fitMode(this) == Prefs.FIT_WIDTH
        fitChip.text = getString(
            if (fitW) com.moyue.comic.R.string.settings_fit_width
            else com.moyue.comic.R.string.settings_fit_page
        )
        val cfg = cropConfigFor(index)
        cropChip.text = when {
            cfg.manual != null -> getString(com.moyue.comic.R.string.reader_crop_manual_short)
            cfg.level == PixelMath.CropLevel.OFF -> getString(com.moyue.comic.R.string.settings_crop_off)
            cfg.level == PixelMath.CropLevel.STANDARD -> getString(com.moyue.comic.R.string.settings_crop_standard)
            else -> getString(com.moyue.comic.R.string.settings_crop_conservative)
        }
        rtlChip.text = getString(
            if (Prefs.rtlRead(this)) com.moyue.comic.R.string.reader_dir_rtl
            else com.moyue.comic.R.string.reader_dir_ltr
        )
        spreadChip.text = getString(
            if (Prefs.splitSpread(this)) com.moyue.comic.R.string.reader_spread_on
            else com.moyue.comic.R.string.reader_spread_off
        )
        val maxIdx = (total - 1).coerceAtLeast(0)
        seekBar.max = maxIdx
        seekBar.progress = index.coerceIn(0, maxIdx)
        seekLabel.text = "${index + 1} / $total"
    }

    private fun toggleBar() {
        val on = topOverlay.visibility != View.VISIBLE
        val vis = if (on) View.VISIBLE else View.GONE
        topOverlay.visibility = vis
        bottomOverlay.visibility = vis
        if (on) updateQuickBar()
    }

    /** 缩略图九宫格：快捷栏与真机适配测试共用的唯一入口。 */
    private fun openPageGrid(): PageGridDialog? {
        val src = source ?: return null
        val grid = PageGridDialog(this, total, index, src) { pos ->
            if (pos != index) {
                index = pos
                spreadPart = 0
                panOffsetY = 0
                panOffsetX = 0f
                zoomScale = 1f
                render()
            }
        }
        // 对话框 onStart 会恢复系统栏；关掉后把阅读页的沉浸式重新装回去
        grid.setOnDismissListener { applyImmersive() }
        grid.show()
        return grid
    }

    /**
     * 真机 UI 适配测试入口（`UiFitTest` 专用）。
     *
     * 六个浮层都只能从阅读页内部的私有方法打开，仪器测试拿不到引用；
     * 这里做一层薄映射，测试只负责「打开 → 截图 → 遍历 decorView」。
     * 生产代码不调用它，行为与用户点菜单完全一致。
     */
    internal fun fitOpenOverlay(name: String): android.app.Dialog? = when (name) {
        "crop" -> showCropBookDialog()
        "jump" -> showJumpDialog()
        "menu" -> showPageMenu()
        "grid" -> openPageGrid()
        "manual" -> showManualCropEditor()
        "toolbar" -> {
            if (topOverlay.visibility != View.VISIBLE) toggleBar() else updateQuickBar()
            null
        }
        else -> null
    }

    private fun flip(delta: Int) {
        val target = index + delta
        if (target < 0 || target >= total) return
        index = target
        spreadPart = 0
        panOffsetY = 0   // 翻页回到页首，不要接着上一页的滚动位置
        panOffsetX = 0f
        zoomScale = 1f
        flips++
        Analytics.log(this, "page_flip", "index" to index, "total" to total,
            "from" to (index - delta), "fmt" to series.format, "solid" to (source?.solid ?: false))
        render()
    }

    /**
     * 三段点击区的点击语义（全页恒定）。
     *
     * 左 / 右 = 上一页 / 下一页（右开只交换左右），中央永远是工具栏。
     * 「适应宽度」的分段不参与点击：段内浏览只靠上下拖动和右下角按钮，
     * 同一个位置在任何页、任何模式下含义都一样。
     */
    private fun zoneTap(action: ReaderTapZones.Action) {
        when (action) {
            ReaderTapZones.Action.MENU -> toggleBar()
            ReaderTapZones.Action.PREV, ReaderTapZones.Action.NEXT -> {
                val dir = if (action == ReaderTapZones.Action.NEXT) 1 else -1
                when (ReaderTapZones.spreadStep(
                    action, spreadPart, currentIsSpread, Prefs.splitSpread(this)
                )) {
                    ReaderTapZones.SpreadStep.HALF_FORWARD -> {
                        spreadPart = 1
                        panOffsetY = 0
                        panOffsetX = 0f
                        zoomScale = 1f
                        render()
                    }
                    ReaderTapZones.SpreadStep.HALF_BACK -> {
                        spreadPart = 0
                        panOffsetY = 0
                        panOffsetX = 0f
                        zoomScale = 1f
                        render()
                    }
                    ReaderTapZones.SpreadStep.PAGE -> flip(dir)
                    ReaderTapZones.SpreadStep.NONE -> Unit
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (Prefs.volumeTurn(this)) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    zoneTap(ReaderTapZones.Action.NEXT)
                    return true
                }
                android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                    zoneTap(ReaderTapZones.Action.PREV)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 段切换 = 同一位图改 matrix 平移，零解码；只允许在段内移动，绝不翻页。 */
    private fun jumpToSegment(target: Int) {
        if (target !in 0 until segStarts.size || target == segIndex) return
        segIndex = target
        panOffsetY = segStarts[target]
        current?.let { applyMatrix(it, pageBox()) }
        updateSegUi()
        saveProgress(false)
        Analytics.log(this, "seg_flip", "index" to index, "seg" to segIndex + 1,
            "segs" to segStarts.size, "fmt" to series.format)
    }

    /** 拖动落点属于哪段：取起始行 <= 当前偏移的最后一段 */
    private fun segmentAt(offset: Int): Int {
        var i = segStarts.size - 1
        while (i > 0 && segStarts[i] > offset) i--
        return i
    }

    /**
     * 页码 + 段号 + 段箭头 + 右下角分段按钮。
     * 段号仅段数 >1 时显示：整页模式下指示器与 1.3.7 逐字一致。
     * 热区朝向恒为横三段，这里不再改动 zones。
     */
    private fun updateSegUi() {
        val n = segStarts.size
        indicator.text = if (n > 1) getString(
            com.moyue.comic.R.string.reader_page_seg, index + 1, total, segIndex + 1, n
        ) else getString(com.moyue.comic.R.string.reader_page, index + 1, total)
        segArrow.visibility = if (n > 1) View.VISIBLE else View.INVISIBLE
        segArrow.text = if (segIndex < n - 1) "▼" else "▲"
        val dir = ReaderTapZones.segmentButtonDirection(segIndex, n)
        if (dir == 0) {
            segNext.visibility = View.GONE
        } else {
            segNext.visibility = View.VISIBLE
            segNext.text = getString(
                if (dir > 0) com.moyue.comic.R.string.reader_seg_next
                else com.moyue.comic.R.string.reader_seg_prev
            )
        }
    }

    /**
     * 图片可用区域的像素尺寸。
     *
     * 优先用 [pageArea] 的实际尺寸（布局完成后才准）；只有在等待上限耗尽
     * 的兜底路径上才退回「窗口尺寸 − 顶栏高度」，避免用整屏尺寸把图缩错。
     */
    private fun pageBox(): IntArray {
        val w = pageArea.width
        val h = pageArea.height
        if (w > 0 && h > 0) return intArrayOf(w, h)
        val dm = resources.displayMetrics
        return intArrayOf(dm.widthPixels, dm.heightPixels.coerceAtLeast(1))
    }

    private fun render() {
        // 首帧 pageArea 还没测量到时先等一次布局再解码。
        // 用「估算尺寸」解码会让位图随后被二次缩放，细线和网点会被重采样 —— 又一次「糊」。
        // 重试上限只是兜底，正常第一帧后就会走通。
        if (pageArea.width <= 0 || pageArea.height <= 0) {
            if (layoutWaits < 5) {
                layoutWaits++
                pageArea.post {
                    if (!isFinishing && !isDestroyed) render()
                }
                return
            }
            layoutWaits = 0
        } else {
            layoutWaits = 0
        }

        val box = pageBox()
        val cfg = cropConfigFor(index)
        val crop = cfg.level
        val fitWidth = Prefs.fitMode(this) == Prefs.FIT_WIDTH
        val sharpen = Prefs.sharpenLevel(this)
        val hqScale = Prefs.hqScale(this)
        val contrast = Prefs.contrastLevel(this)
        val splitSpread = Prefs.splitSpread(this)
        val rtl = Prefs.rtlRead(this)
        val part = spreadPart
        val target = index   // 快速连点翻页时，只认最后一次请求
        renderSig = renderSignature(box, cfg, fitWidth, sharpen, hqScale, contrast, splitSpread, part, rtl)

        // 页码**先不更新**：等位图真正贴上去再改。
        // 旧实现这里就改页码，而解码还要几十到几百毫秒，于是出现「页码说第 12 页、
        // 画面还是第 11 页」—— KOReader 的翻页不准也是这个成因。
        // 只有从空白开始读（尚无任何画面）时才显示加载提示，避免每页刷一次白。
        if (current == null) loading.visibility = View.VISIBLE

        // 取消上一次尚未完成的渲染：RAR 解码是 @Synchronized，不取消就会排队，
        // 连点三下等于串行解码三页，越点越卡。
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            // 预取的图只有在「页号 + 半页 + 画质签名」都对得上时才能用；
            // 用户在设置里改过适配方式/裁边后又翻页，旧图就是错的那一张。
            val cached = prefetched
            prefetched = null
            val usable = cached?.takeIf { it.index == target && it.spreadPart == part && it.sig == renderSig }
            if (cached != null && usable == null) PageImage.recycleQuietly(cached.bitmap)

            val result = if (usable != null) {
                // 命中预取：诊断面板要显示这一页的真实信息，而不是上一页的
                val hit = usable.bitmap
                ReaderStats.lastCropped = usable.cropped
                ReaderStats.lastSharpenMs = usable.sharpenMs
                ReaderStats.lastPageW = hit.width
                ReaderStats.lastPageH = hit.height
                ReaderStats.lastCropNote = usable.cropNote
                PageImage.Result(
                    hit, usable.cropped, usable.sharpenMs, usable.cuts, usable.cropNote, usable.isSpread
                )
            } else withContext(Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                var made: Bitmap? = null
                try {
                    val raw = source?.decode(target, box[0], box[1], fitWidth)
                    val prepared = PageImage.prepare(
                        raw, box[0], box[1], crop, fitWidth, sharpen, cfg.manual, cfg.marginPct,
                        hqScale = hqScale, contrast = contrast,
                        splitSpread = splitSpread, spreadSecond = (part == 1), rtl = rtl
                    )
                    made = prepared.bitmap
                    ReaderStats.lastDecodeMs = System.currentTimeMillis() - t0
                    ReaderStats.lastCropped = prepared.cropped
                    ReaderStats.lastSharpenMs = prepared.sharpenMs
                    ReaderStats.lastCropNote = prepared.cropNote
                    ReaderStats.lastPageW = made?.width ?: 0
                    ReaderStats.lastPageH = made?.height ?: 0
                    // 已经取消（用户连点了下一页）：别把这一整页位图白扔掉，
                    // 1GB 机器上每次取消漏一张就是几百 KB 的峰值。
                    ensureActive()
                    prepared
                } catch (e: kotlinx.coroutines.CancellationException) {
                    PageImage.recycleQuietly(made)
                    throw e
                } catch (e: Exception) {
                    null
                }
            }

            if (isFinishing || isDestroyed) return@launch
            if (target != index) {
                // 迟到的旧页：位图没人要了，立刻还回去，1GB 机器经不起堆
                PageImage.recycleQuietly(result?.bitmap)
                return@launch
            }
            // 只在真正有画面之后隐藏提示；INVISIBLE 不改变布局尺寸
            loading.visibility = View.INVISIBLE
            val bmp = result?.bitmap
            if (bmp == null) {
                // 加密包在密码错误时才走到这里，回到密码入口而不是「文件损坏」
                val encrypted = source?.encrypted == true
                if (encrypted) PasswordStore.remove(series.packageId)
                fail(if (encrypted) "ENCRYPTED" else "DAMAGED")
                return@launch
            }
            // 不显式 recycle 上一张：交给 GC，避免绘制中的位图被回收导致崩溃
            current = bmp
            currentIsSpread = result.isSpread
            if (!currentIsSpread) spreadPart = 0
            zoomScale = 1f
            panOffsetX = 0f
            // 关键：setImageBitmap 会把位图包成 BitmapDrawable，按其内部
            // 「targetDensity(=displayMetrics.densityDpi) / bitmap.density」缩放后再
            // 交给 MATRIX 矩阵。本机 densityDpi=300 而解码位图默认密度是
            // ro.sf.lcd_density=212 → 画面被放大 1.415 倍，右列与底部被裁掉，
            // 且任意倍率双线性放大把细线重采样糊。把位图密度改写成显示密度，
            // 比值恒为 1，绘制退回 1:1 贴图。
            bmp.setDensity(resources.displayMetrics.densityDpi)
            image.setImageBitmap(bmp)
            // 分页切点已经在后台算好（PageImage.prepare）：不在主线程扫像素，
            // 也不会出现「先按整页画一帧、再跳一下」的闪动。
            segStarts = if (result.cuts.isNotEmpty()) result.cuts else intArrayOf(0)
            // 恢复上次退出时停的那一段（只消费一次）；翻页 / 跳页 / 改设置
            // 一律回到第 1 段 —— 否则翻到下一页还停在中段，用户会以为丢页首。
            segIndex = if (restoreSeg >= 0) restoreSeg.coerceIn(0, segStarts.size - 1) else 0
            restoreSeg = -1
            panOffsetY = segStarts[segIndex]
            applyMatrix(bmp, box)
            applyContrast()
            // 画面就位之后再更新页码，保证「看到哪页 = 显示哪页」
            updateSegUi()
            saveProgress(false)
            maybeFullRefresh()
            startPrefetch()
        }
    }

    /**
     * 某一页的生效裁边配置（0-based 页号 → 1-based 页码）。
     * 本书档位 / 手动框优先于全局；只查 CropStore 内存缓存，翻页零 IO。
     */
    private fun cropConfigFor(pageIndex0: Int): CropConfig.Resolved = CropStore.resolve(
        this, series.packageId, series.seriesId, pageIndex0 + 1, Prefs.cropLevel(this)
    )

    /** 画质相关设置的签名：任何一项变了都要重渲染当前页 */
    private fun renderSignature(
        box: IntArray,
        cfg: CropConfig.Resolved,
        fitWidth: Boolean,
        sharpen: PixelMath.SharpenLevel,
        hqScale: Boolean,
        contrast: PixelMath.ContrastLevel,
        splitSpread: Boolean,
        part: Int,
        rtl: Boolean
    ): String = "${box[0]}x${box[1]}|${cfg.sig()}|$fitWidth|${sharpen.code}|$hqScale|${contrast.code}|$splitSpread|$part|$rtl"

    /**
     * 预取下一页（或同一双页跨页的第二半）。
     *
     * 只预取一页：A7 + 1GB 上留两张整页位图（约 1.4MB）是上限，
     * 再多就开始和系统抢内存。命中时翻页是「零解码」的。
     */
    private fun startPrefetch() {
        val splitSpread = Prefs.splitSpread(this)
        val sameSpreadSecond = currentIsSpread && splitSpread && spreadPart == 0
        val next = if (sameSpreadSecond) index else index + 1
        val nextPart = if (sameSpreadSecond) 1 else 0
        if (next >= total) return
        // 签名必须按**下一页**的配置算：按书裁边 / 手动框可能逐页不同
        // （奇偶页、单页框），拿当前页的 renderSig 判早退会误判，
        // 预取图也会按错参数做。
        val cfg = cropConfigFor(next)
        val box = pageBox()
        if (box[0] <= 0 || box[1] <= 0) return
        val fitWidth = Prefs.fitMode(this) == Prefs.FIT_WIDTH
        val sharpen = Prefs.sharpenLevel(this)
        val hqScale = Prefs.hqScale(this)
        val contrast = Prefs.contrastLevel(this)
        val rtl = Prefs.rtlRead(this)
        val sig = renderSignature(box, cfg, fitWidth, sharpen, hqScale, contrast, splitSpread, nextPart, rtl)
        if (prefetched?.index == next && prefetched?.spreadPart == nextPart && prefetched?.sig == sig) return

        prefetchJob?.cancel()

        prefetchJob = lifecycleScope.launch {
            var made: Bitmap? = null
            var madeCropped = false
            var madeSharpenMs = 0L
            var madeCuts = intArrayOf(0)
            var madeCropNote = "off"
            var madeIsSpread = false
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val raw = source?.decode(next, box[0], box[1], fitWidth)
                    val prepared = PageImage.prepare(
                        raw, box[0], box[1], cfg.level, fitWidth, sharpen, cfg.manual, cfg.marginPct,
                        hqScale = hqScale, contrast = contrast,
                        splitSpread = splitSpread, spreadSecond = (nextPart == 1), rtl = rtl
                    )
                    made = prepared.bitmap
                    madeCropped = prepared.cropped
                    madeSharpenMs = prepared.sharpenMs
                    madeCuts = prepared.cuts
                    madeCropNote = prepared.cropNote
                    madeIsSpread = prepared.isSpread
                    // 取消发生在解码途中：先把这张还回去再抛，避免白占几百 KB
                    ensureActive()
                    prepared.bitmap
                } catch (e: kotlinx.coroutines.CancellationException) {
                    PageImage.recycleQuietly(made)
                    throw e
                } catch (e: Exception) {
                    null
                }
            } ?: return@launch
            if (isFinishing || isDestroyed || (next != index && next != index + 1)) {
                PageImage.recycleQuietly(bmp)
                return@launch
            }
            // 换掉旧的预取（可能已经过期）
            PageImage.recycleQuietly(prefetched?.bitmap)
            prefetched = Prefetch(
                next, bmp, madeCropped, sig, madeSharpenMs, madeCuts, madeCropNote, nextPart, madeIsSpread
            )
        }
    }

    /**
     * 把位图按「原尺寸 + 水平居中」落到图片区。
     *
     * 位图是后台按目标像素精确生成的，所以缩放恒为 1：只有纵向留白或（适应宽度
     * 模式下）纵向溢出。当前段装得下就**从段首行开始显示、余白留在页尾**
     * （**绝不硬切**）；装不下（超长页被 [PixelMath.SEG_MIN_SCALE] 卡住）才允许
     * 在段内上下拖动。
     *
     * 1.3.9 验收时踩到的坑：段装得下就「垂直居中」，位图整体上移，屏幕上方的
     * 留白会把**上一段**的内容露出来 —— 看起来正好像面板被屏幕边缘切了一半，
     * 与「分页只为保证画面完整」的方向正好相反。所以多段页一律顶对齐：段首行
     * 贴图片区顶边，余白全部在页尾；只有整页装得下的单段页才居中。
     */
    private fun applyMatrix(bmp: Bitmap, box: IntArray) {
        if (zoomScale > 1.001f) {
            val scaledW = bmp.width * zoomScale
            val scaledH = bmp.height * zoomScale
            val maxPanX = ((scaledW - box[0]) / 2f).coerceAtLeast(0f)
            panOffsetX = panOffsetX.coerceIn(-maxPanX, maxPanX)
            val tx = (box[0] - scaledW) / 2f + panOffsetX
            panMinY = 0
            panMaxY = (scaledH - box[1]).toInt().coerceAtLeast(0)
            panOffsetY = panOffsetY.coerceIn(panMinY, panMaxY)
            val ty = if (scaledH <= box[1]) (box[1] - scaledH) / 2f else -panOffsetY.toFloat()
            val m = android.graphics.Matrix()
            m.setScale(zoomScale, zoomScale)
            m.postTranslate(tx, ty)
            image.imageMatrix = m
            image.clipBounds = null
            return
        }
        val top = segStarts.getOrElse(segIndex) { 0 }
        val bottom = if (segIndex + 1 < segStarts.size) segStarts[segIndex + 1] else bmp.height
        val chunkH = (bottom - top).coerceAtLeast(1)
        val slack = (chunkH - box[1]).coerceAtLeast(0)
        panMinY = top
        panMaxY = top + slack
        panOffsetY = panOffsetY.coerceIn(panMinY, panMaxY)
        val dy = if (slack > 0) -panOffsetY.toFloat()
        else if (segStarts.size > 1) -top.toFloat()
        else (box[1] - chunkH) / 2f
        val m = android.graphics.Matrix()
        m.setTranslate((box[0] - bmp.width) / 2f, dy)
        image.imageMatrix = m
        // 段比视口矮时，视口下半部分会继续画出**下一段**的画面：p10 切成 445/630
        // 就是「第 1 段看起来没切、第 2 段又把同一批面板再显示一次」。裁剪到段高，
        // 段外露出 pageArea 的纸色底 —— 这才是「每段独立一张图」。
        image.clipBounds = if (segStarts.size > 1 && slack == 0) {
            android.graphics.Rect(0, 0, box[0], chunkH)
        } else null
    }

    /**
     * 三段点击区的手势处理。
     *
     * 适应宽度模式下页面比屏幕高，需要上下拖动；支持双指捏合缩放（1x–2.5x）
     * 与放大后的二维平移、双击还原 1:1；只要手指移动超过阈值就判定为拖动/长按，
     * **不再触发点击**，否则想往上拖一点就会翻页。
     */
    private fun installZone(v: View, onClick: () -> Unit) {
        var hold: Runnable? = null
        val cancelHold = {
            hold?.let { v.removeCallbacks(it) }
            hold = null
        }
        // 必须消费 ACTION_DOWN（返回 true），否则后续 MOVE/UP 根本不会送到这个 View，
        // 拖动就永远接不到；点击改为在 UP 里自己判定。
        v.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.pointerCount > 1 || scaleDetector.isInProgress) {
                cancelHold()
                panned = true
                return@setOnTouchListener true
            }
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    panTouchY = ev.y
                    panTouchX = ev.x
                    panStartOffset = panOffsetY
                    panStartX = panOffsetX
                    panned = false
                    val r = Runnable {
                        hold = null
                        panned = true      // 长按已生效，抬起时别再多翻一页
                        showPageMenu()
                    }
                    hold = r
                    v.postDelayed(r, 550)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val moved = kotlin.math.abs(ev.y - panTouchY) > dp(8) ||
                        kotlin.math.abs(ev.x - panTouchX) > dp(8)
                    if (moved) cancelHold()
                    val zoomed = zoomScale > 1.001f
                    if (!zoomed && panMaxY <= panMinY) return@setOnTouchListener true
                    val dy = (panTouchY - ev.y).toInt()
                    val dx = ev.x - panTouchX
                    if (!panned && kotlin.math.abs(dy) < dp(6) && (!zoomed || kotlin.math.abs(dx) < dp(6))) {
                        return@setOnTouchListener true
                    }
                    panned = true
                    var changed = false
                    if (panMaxY > panMinY) {
                        val nextY = (panStartOffset + dy).coerceIn(panMinY, panMaxY)
                        if (nextY != panOffsetY) {
                            panOffsetY = nextY
                            changed = true
                        }
                    }
                    if (zoomed) {
                        val nextX = panStartX + dx
                        if (kotlin.math.abs(nextX - panOffsetX) > 0.5f) {
                            panOffsetX = nextX
                            changed = true
                        }
                    }
                    if (changed) current?.let { applyMatrix(it, pageBox()) }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    cancelHold()
                    if (!panned) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (zoomScale > 1.001f) {
                            if (now - lastTapAt < 300L) {
                                zoomScale = 1f
                                panOffsetX = 0f
                                panOffsetY = segStarts.getOrElse(segIndex) { 0 }
                                current?.let { applyMatrix(it, pageBox()) }
                                lastTapAt = 0L
                            } else {
                                lastTapAt = now
                            }
                        } else {
                            lastTapAt = now
                            onClick()
                        }
                    } else if (zoomScale <= 1.001f && panMaxY > panMinY) {
                        // 拖动是微调：落定后把段号同步到当前偏移所在段。
                        // 只在 UP 改指示器，拖动过程中不刷文字（墨水屏残影）
                        val at = segmentAt(panOffsetY)
                        if (at != segIndex) {
                            segIndex = at
                            updateSegUi()
                        }
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    cancelHold()
                    true
                }
                else -> true
            }
        }
    }

    /**
     * 长按菜单。所有项都是「当前这一页」能立刻做的事，不放需要另开页面的深层设置：
     * 墨水屏上一次菜单刷新要一两秒，层级越深越难用。
     */
    private fun showPageMenu(): android.app.Dialog {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        labels.add(getString(com.moyue.comic.R.string.reader_menu_jump))
        actions.add { showJumpDialog() }

        val marks = BookmarkStore.list(this, series.packageId, series.seriesId)
        val page = index + 1
        val bookmarked = marks.contains(page)
        labels.add(getString(
            if (bookmarked) com.moyue.comic.R.string.reader_menu_unbookmark
            else com.moyue.comic.R.string.reader_menu_bookmark
        ))
        actions.add {
            val on = BookmarkStore.toggle(this, series.packageId, series.seriesId, page)
            toast(getString(
                if (on) com.moyue.comic.R.string.reader_bookmark_added
                else com.moyue.comic.R.string.reader_bookmark_removed
            ))
        }
        if (marks.isNotEmpty()) {
            labels.add(getString(com.moyue.comic.R.string.reader_menu_bookmarks, marks.size))
            actions.add { showBookmarks(marks) }
        }

        labels.add(getString(com.moyue.comic.R.string.reader_menu_mark_read))
        actions.add {
            index = total - 1
            panOffsetY = 0
            saveProgress(true)
            render()
            toast(getString(com.moyue.comic.R.string.reader_marked_read))
        }

        labels.add(getString(com.moyue.comic.R.string.reader_menu_crop))
        actions.add { showCropBookDialog() }

        labels.add(getString(com.moyue.comic.R.string.reader_menu_quality))
        actions.add { startActivity(Intent(this, SettingsActivity::class.java)) }

        labels.add(getString(com.moyue.comic.R.string.reader_menu_toggle_bar))
        actions.add { toggleBar() }

        labels.add(getString(com.moyue.comic.R.string.reader_menu_exit))
        actions.add {
            saveProgress(true)
            finish()
        }

        val dlg = showMoyueDialog(
            title = getString(com.moyue.comic.R.string.reader_page, index + 1, total),
            items = labels.zip(actions),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
        Analytics.log(this, "reader_menu", "index" to index + 1, "fmt" to series.format)
        return dlg
    }

    /** 跳页：直接输页码，比拖动滑块准且快（墨水屏上滑块尤其难对准） */
    private fun showJumpDialog(): android.app.Dialog {
        val input = android.widget.EditText(this)
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        input.hint = getString(com.moyue.comic.R.string.reader_jump_hint, total)
        input.setText((index + 1).toString())
        input.setSelection(input.text.length)
        input.setPadding(dp(12), dp(12), dp(12), dp(12))
        input.minHeight = dp(44)

        return showMoyueDialog(
            title = getString(com.moyue.comic.R.string.reader_menu_jump),
            body = mkDialogScrollHost(input),
            actions = listOf(
                getString(com.moyue.comic.R.string.ok) to {
                    val n = input.text.toString().trim().toIntOrNull()
                    if (n != null) {
                        val target = (n - 1).coerceIn(0, total - 1)
                        if (target != index) {
                            index = target
                            panOffsetY = 0
                            flips++
                            render()
                        }
                    }
                }
            ),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    /**
     * 本书裁边对话框（1.4.0 A1/A2）：档位 chips + 留白 chips。
     *
     * 改档位/留白**立即存盘并重渲染当前页**（一次刷新）；chip 换选只原地
     * 换底色/字色/typeface，不重建对话框 —— 墨水屏上重建就是又一次全刷。
     * 「跟随全局」与「关」是两个不同的 chip：前者跟着全局设置走，
     * 后者把本书钉死在关。清除按钮删整条记录，全部回退全局。
     */
    private fun showCropBookDialog(): android.app.Dialog {
        var selLvl = CropStore.bookLevelCode(this, series.packageId, series.seriesId)
        var selMar = CropStore.bookMarginPct(this, series.packageId, series.seriesId)
        var dlg: android.app.Dialog? = null

        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(2), dp(2), dp(2), dp(2))

        // 档位：null = 跟随全局，其余用落盘 code（不得改名）
        val lvlOptions = listOf<String?>(null) + PixelMath.CropLevel.values().map { it.code }
        val lvlLabels = listOf(getString(com.moyue.comic.R.string.crop_follow_global)) +
            PixelMath.CropLevel.values().map {
                getString(when (it) {
                    PixelMath.CropLevel.OFF -> com.moyue.comic.R.string.settings_crop_off
                    PixelMath.CropLevel.CONSERVATIVE -> com.moyue.comic.R.string.settings_crop_conservative
                    PixelMath.CropLevel.STANDARD -> com.moyue.comic.R.string.settings_crop_standard
                })
            }
        val marOptions = listOf(0, 5, 10, 20)

        /** 立即生效：存盘 + 埋点 + 回第 1 段重渲染（配置变了旧段号不再成立） */
        fun apply() {
            CropStore.setBook(this, series.packageId, series.seriesId, selLvl, selMar)
            Analytics.log(this, "crop_book_set",
                "mode" to (selLvl ?: "global"), "n" to selMar, "index" to index + 1)
            restoreSeg = -1
            segIndex = 0
            updateQuickBar()
            render()
        }

        /** 一行 chips；换选只原地换样式（含 typeface），不重建视图 */
        fun chipRow(labels: List<String>, isOn: (Int) -> Boolean, pick: (Int) -> Unit): LinearLayout {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val chips = ArrayList<TextView>()
            fun refresh() {
                for (i in chips.indices) {
                    val on = isOn(i)
                    val c = chips[i]
                    c.setBackgroundColor(if (on) INK else CHIP)
                    c.setTextColor(if (on) PAPER else INK)
                    c.setTypeface(Typeface.DEFAULT, if (on) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            for (i in labels.indices) {
                val c = mkText(labels[i], 12f, false, INK)
                c.gravity = Gravity.CENTER
                c.setPadding(dp(6), dp(10), dp(6), dp(10))
                c.minHeight = dp(40)
                c.setOnClickListener {
                    if (isOn(i)) return@setOnClickListener
                    pick(i)
                    refresh()
                    apply()
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                lp.setMargins(dp(3), 0, dp(3), 0)
                row.addView(c, lp)
                chips.add(c)
            }
            refresh()
            return row
        }

        content.addView(chipRow(lvlLabels, { lvlOptions[it] == selLvl }, { selLvl = lvlOptions[it] }))
        content.addView(mkSpace(10))
        content.addView(mkText(getString(com.moyue.comic.R.string.crop_margin_label), 12f, false, INK2))
        content.addView(mkSpace(4))
        content.addView(chipRow(marOptions.map { "$it%" }, { marOptions[it] == selMar }, { selMar = marOptions[it] }))

        // 第三层入口：手动框本页。放在对话框正文里而不是底部第三个按钮 ——
        // 三按钮在墨水屏上会挤成一行小字，点错成本高。
        content.addView(mkSpace(14))
        content.addView(cropActionRow(
            getString(com.moyue.comic.R.string.crop_manual_entry), true
        ) {
            dlg?.dismiss()
            showManualCropEditor()
        })

        // 有单页框时才给「恢复本页自动」：没有框时这个入口没有意义
        if (CropStore.hasPageRect(this, series.packageId, series.seriesId, index + 1)) {
            content.addView(mkSpace(4))
            content.addView(cropActionRow(
                getString(com.moyue.comic.R.string.crop_manual_restore_page), false
            ) {
                CropStore.clearPage(this, series.packageId, series.seriesId, index + 1)
                Analytics.log(this, "crop_manual_reset", "reason" to "page", "index" to index + 1)
                toast(getString(com.moyue.comic.R.string.crop_manual_page_restored))
                restoreSeg = -1
                segIndex = 0
                dlg?.dismiss()
                render()
            })
        }

        val d: android.app.Dialog = showMoyueDialog(
            title = getString(com.moyue.comic.R.string.crop_book_title),
            body = mkDialogScrollHost(content),
            actions = listOf(
                getString(com.moyue.comic.R.string.ok) to {},
                getString(com.moyue.comic.R.string.crop_book_clear) to {
                    CropStore.clear(this, series.packageId, series.seriesId)
                    Analytics.log(
                        this, "crop_manual_reset", "reason" to "book", "index" to index + 1
                    )
                    toast(getString(com.moyue.comic.R.string.crop_book_cleared))
                    restoreSeg = -1
                    segIndex = 0
                    render()
                }
            )
        )
        dlg = d
        return d
    }

    /** 对话框里的一行整宽动作（CHIP 底；主操作用 INK 底白字） */
    private fun cropActionRow(label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val t = mkText(label, 14f, true, if (primary) PAPER else INK)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(12), dp(12), dp(12), dp(12))
        t.minHeight = dp(44)
        t.setBackgroundColor(if (primary) INK else CHIP)
        t.setOnClickListener { onClick() }
        return t
    }

    /**
     * 打开手动裁剪编辑器（M2）。预览解码不带裁边，框只存整页比例；
     * 「应用」写 CropStore 后回到第 1 段重渲染（段号是裁后位图的坐标，
     * 配置一改旧段号不再成立）。
     */
    private fun showManualCropEditor(): android.app.Dialog {
        val pageIndex = index
        val page = pageIndex + 1
        val cfg = cropConfigFor(pageIndex)
        val editor = CropEditorDialog(
            act = this,
            pageNo = page,
            pageCount = total,
            existing = cfg.manual,
            initialScope = cfg.manualScope ?: CropStore.SCOPE_PAGE,
            decode = { w, h -> source?.decode(pageIndex, w, h, false) },
            onApply = { scope, rect ->
                CropStore.setRect(
                    this, series.packageId, series.seriesId, scope, page, rect
                )
                Analytics.log(this, "crop_manual_set",
                    "scope" to scope, "index" to page,
                    "l" to rect[0], "t" to rect[1], "r" to rect[2], "b" to rect[3])
                toast(getString(
                    com.moyue.comic.R.string.crop_manual_applied, cropScopeLabel(scope)
                ))
                restoreSeg = -1
                segIndex = 0
                render()
            }
        )
        // 裁剪编辑器 onStart 会恢复系统栏；关掉后重新隐藏
        editor.setOnDismissListener { applyImmersive() }
        editor.show()
        return editor
    }

    private fun cropScopeLabel(scope: String): String = getString(
        when (scope) {
            CropStore.SCOPE_ALL -> com.moyue.comic.R.string.crop_manual_scope_all
            CropStore.SCOPE_ODD -> com.moyue.comic.R.string.crop_manual_scope_odd
            CropStore.SCOPE_EVEN -> com.moyue.comic.R.string.crop_manual_scope_even
            else -> com.moyue.comic.R.string.crop_manual_scope_page
        }
    )

    /** 书签列表：点一条跳过去 */
    private fun showBookmarks(marks: List<Int>): android.app.Dialog {
        val items = marks.map {
            getString(com.moyue.comic.R.string.reader_page, it, total) to {
                index = (it - 1).coerceIn(0, total - 1)
                panOffsetY = 0
                render()
            }
        }
        return showMoyueDialog(
            title = getString(com.moyue.comic.R.string.reader_menu_bookmarks_title),
            items = items,
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    /**
     * 对比度增强：用 ColorMatrix 而不是逐像素 LUT。
     *
     * A7 四核 + 1GB 上，一张 479×718 走一遍逐像素循环要几十毫秒，翻页能感觉到；
     * ColorMatrix 由渲染管线做，几乎零成本，而且开关时不用重新解码。
     */
    private fun applyContrast() {
        // S 曲线色阶 LUT 已在 PageImage.prepare() 内合入像素处理，
        // 仅当关闭高精度缩放或未走 prepare 时兜底，避免双重压暗。
        image.colorFilter = null
    }

    /**
     * 墨水屏全刷：按设置策略（关闭/每 10 页/每 6 页/每页）触发。
     * 先试厂商 EPD 接口；调不到且用户开了「黑白闪屏」才用兜底，避免默认就给强闪。
     */
    private fun maybeFullRefresh() {
        val mode = Prefs.refreshMode(this)
        val pageNo = index + 1
        if (!EinkRefresh.shouldRefresh(mode, pageNo)) return
        val ok = EinkRefresh.fullRefresh(image)
        if (!ok && Prefs.flashFallback(this)) EinkRefresh.flash(rootView)
        Analytics.log(this, "full_refresh", "mode" to mode, "index" to pageNo, "ok" to ok)
    }

    /**
     * 落盘进度。
     *
     * `force=true` 走 `commit()` 同步写：快速返回、覆盖安装、进程被杀时
     * `apply()` 的异步刷盘可能根本来不及，用户看到的就是「进度没了」。
     */
    private fun saveProgress(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < 1000) return
        lastSave = now
        // 段号一起落盘：适应宽度下停在第 2/2 段退出，回来还在第 2/2 段，
        // 否则用户会以为「刚才看的那半页丢了」。
        ProgressStore.setWork(
            this, series.packageId, series.seriesId, index + 1, total,
            segIndex = segIndex, sync = force
        )
        source?.pageName(index)?.takeIf { it.isNotEmpty() }?.let {
            ProgressStore.markEntryRead(this, series.packageId, it, force)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        // 界面缩放档位变了要整体重建（顶栏字号/高度都是构建时算的）；
        // 只改画质开关的话重建没必要，下面按签名重渲染一页就够
        if (ScaleGate.rebuildIfChanged(this)) return
        // 从设置页回来：画质开关/缩放档位可能变了，重渲染一页即可看到效果
        if (::pageArea.isInitialized && ::series.isInitialized && source != null) {
            val box = pageBox()
            val sig = renderSignature(
                box,
                cropConfigFor(index),
                Prefs.fitMode(this) == Prefs.FIT_WIDTH,
                Prefs.sharpenLevel(this),
                Prefs.hqScale(this),
                Prefs.contrastLevel(this),
                Prefs.splitSpread(this),
                spreadPart,
                Prefs.rtlRead(this)
            )
            updateQuickBar()
            if (sig != renderSig) {
                // 画质/适配方式变了，预取的那张是按旧参数做的，留着会串味
                PageImage.recycleQuietly(prefetched?.bitmap)
                prefetched = null
                render()
            } else {
                applyContrast()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 系统栏被临时划出、或从对话框/设置页回来，都重新藏起来
        if (hasFocus) applyImmersive()
    }

    /**
     * 进度落盘有三道保险：翻页节流（1s）、[onStop]、[onPause]。
     *
     * 只挂 onPause 是不够的：小米阅读器上「快速退出」会直接杀进程，onPause 之后
     * 的异步写还没刷完盘就没了；onStop 在 onPause 之后仍有机会补一次同步写。
     */
    override fun onStop() {
        super.onStop()
        if (::series.isInitialized) saveProgress(true)
    }

    override fun onPause() {
        super.onPause()
        if (::series.isInitialized) saveProgress(true)
        Analytics.log(this, "session_end",
            "n" to flips,
            "ms" to (System.currentTimeMillis() - sessionStart).coerceAtMost(86_400_000),
            "index" to index, "total" to total, "fmt" to series.format,
            "reason" to (if (isFinishing) "back" else "pause"))
        flips = 0
        sessionStart = System.currentTimeMillis()
    }

    override fun onDestroy() {
        // 必须赶在 source.close() 之前：晚一步 pageName(index) 就取不到条目名了
        if (::series.isInitialized) saveProgress(true)
        super.onDestroy()
        renderJob?.cancel()
        prefetchJob?.cancel()
        PageImage.recycleQuietly(prefetched?.bitmap)
        prefetched = null
        try { source?.close() } catch (e: Exception) { }
        current = null
    }
}

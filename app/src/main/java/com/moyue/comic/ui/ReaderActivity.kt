package com.moyue.comic.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveException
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private lateinit var topBar: LinearLayout
    private lateinit var topDivider: View

    private var source: PageSource? = null
    private var lastSave = 0L
    private var current: Bitmap? = null

    private var sessionStart = 0L
    private var flips = 0

    /** 上次渲染时的画质相关设置；回到前台发现变了就重渲染一页 */
    private var renderSig: String = ""

    /** 首帧等测量的重试次数（防止永久空转） */
    private var layoutWaits = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        ProgressStore.getWork(this, series.packageId, series.seriesId)?.let { p ->
            if (intent.getIntExtra("startIndex", -1) < 0 && p.hasProgress) {
                index = (p.pageIndex - 1).coerceIn(0, total - 1)
            }
        }

        setContentView(buildUi())
        sessionStart = System.currentTimeMillis()
        openSource()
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

        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL

        topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setBackgroundColor(PAPER)
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8))

        val back = mkText(getString(com.moyue.comic.R.string.back_arrow), 14f, false, INK)
        back.setPadding(dp(6), dp(4), dp(10), dp(4))
        back.setOnClickListener {
            saveProgress(true)
            finish()
        }
        topBar.addView(back)

        val title = mkText(displaySeriesTitle(series.title), 13f, false, INK2)
        title.maxLines = 1
        topBar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        indicator = mkText("", 12f, false, INK)
        topBar.addView(indicator)

        column.addView(topBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // 顶栏与图片之间的 1px 分隔线：墨水屏上能让「栏」和「页」界线清楚，
        // 且它只画一次，不参与任何重排
        topDivider = mkLine()
        column.addView(topDivider)

        pageArea = FrameLayout(this)
        pageArea.setBackgroundColor(PAPER)

        image = ImageView(this)
        // 位图已经在后台精确缩放到目标像素，FIT_CENTER 这里只做 1:1 贴图
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        pageArea.addView(image, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 三段点击区：左翻页 / 中央切换栏 / 右翻页
        val zones = LinearLayout(this)
        zones.orientation = LinearLayout.HORIZONTAL
        val left = View(this); val mid = View(this); val right = View(this)
        left.setOnClickListener { flip(-1) }
        right.setOnClickListener { flip(1) }
        mid.setOnClickListener { toggleBar() }
        zones.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        zones.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        zones.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        pageArea.addView(zones, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        loading = mkText(getString(com.moyue.comic.R.string.loading), 13f, false, INK2)
        loading.gravity = Gravity.CENTER
        val lpL = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpL.gravity = Gravity.CENTER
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

        column.addView(pageArea, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        rootView.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        return rootView
    }

    /**
     * 工具栏显隐：用 INVISIBLE 而不是 GONE。
     * GONE 会把高度让给图片，导致整页重排一次 —— 墨水屏上那是一次可见的闪动，
     * 而且字号会跟着重算。INVISIBLE 保住占位，只切换可见性。
     */
    private fun toggleBar() {
        val on = topBar.visibility != View.VISIBLE
        topBar.visibility = if (on) View.VISIBLE else View.INVISIBLE
        topDivider.visibility = if (on) View.VISIBLE else View.INVISIBLE
    }

    private fun flip(delta: Int) {
        val target = index + delta
        if (target < 0 || target >= total) return
        index = target
        flips++
        Analytics.log(this, "page_flip", "index" to index, "total" to total,
            "from" to (index - delta), "fmt" to series.format, "solid" to (source?.solid ?: false))
        render()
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
        val barH = topBar.height.takeIf { it > 0 } ?: dp(36)
        val lineH = dp(1)
        return intArrayOf(
            dm.widthPixels,
            (dm.heightPixels - barH - lineH).coerceAtLeast(1)
        )
    }

    private fun render() {
        // 首帧 pageArea 还没测量到时先等一次布局再解码。
        // 用「估算尺寸」解码会让位图在 ImageView 里被 FIT_CENTER 再缩一次，
        // 那不是 1:1 贴图，细线和网点会被二次重采样 —— 又一次「糊」。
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

        indicator.text = getString(com.moyue.comic.R.string.reader_page, index + 1, total)
        loading.visibility = View.VISIBLE

        val box = pageBox()
        val crop = Prefs.autoCrop(this)
        val target = index   // 快速连点翻页时，只认最后一次请求，防止旧页迟到覆盖
        val sig = "${box[0]}x${box[1]}|$crop"
        renderSig = sig

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                try {
                    val raw = source?.decode(target, box[0], box[1])
                    PageImage.prepare(raw, box[0], box[1], crop).also { prepared ->
                        val bmp = prepared.bitmap
                        ReaderStats.lastDecodeMs = System.currentTimeMillis() - t0
                        ReaderStats.lastCropped = prepared.cropped
                        ReaderStats.lastPageW = bmp?.width ?: 0
                        ReaderStats.lastPageH = bmp?.height ?: 0
                    }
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
            loading.visibility = View.GONE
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
            image.setImageBitmap(bmp)
            applyContrast()
            saveProgress(false)
            maybeFullRefresh()
        }
    }

    /**
     * 对比度增强：用 ColorMatrix 而不是逐像素 LUT。
     *
     * A7 四核 + 1GB 上，一张 479×718 走一遍逐像素循环要几十毫秒，翻页能感觉到；
     * ColorMatrix 由渲染管线做，几乎零成本，而且开关时不用重新解码。
     */
    private fun applyContrast() {
        if (Prefs.contrast(this)) {
            val cm = ColorMatrix(PixelMath.contrastMatrix())
            image.colorFilter = ColorMatrixColorFilter(cm)
        } else {
            image.colorFilter = null
        }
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

    private fun saveProgress(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < 3000) return
        lastSave = now
        ProgressStore.setWork(this, series.packageId, series.seriesId, index + 1, total)
        source?.pageName(index)?.takeIf { it.isNotEmpty() }?.let {
            ProgressStore.markEntryRead(this, series.packageId, it)
        }
    }

    override fun onResume() {
        super.onResume()
        // 界面缩放档位变了要整体重建（顶栏字号/高度都是构建时算的）；
        // 只改画质开关的话重建没必要，下面按签名重渲染一页就够
        if (ScaleGate.rebuildIfChanged(this)) return
        // 从设置页回来：画质开关/缩放档位可能变了，重渲染一页即可看到效果
        if (::pageArea.isInitialized && ::series.isInitialized && source != null) {
            val box = pageBox()
            val sig = "${box[0]}x${box[1]}|${Prefs.autoCrop(this)}"
            if (sig != renderSig) render() else applyContrast()
        }
    }

    override fun onPause() {
        super.onPause()
        saveProgress(true)
        Analytics.log(this, "session_end",
            "n" to flips,
            "ms" to (System.currentTimeMillis() - sessionStart).coerceAtMost(86_400_000),
            "index" to index, "total" to total, "fmt" to series.format,
            "reason" to (if (isFinishing) "back" else "pause"))
        flips = 0
        sessionStart = System.currentTimeMillis()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { source?.close() } catch (e: Exception) { }
        current = null
    }
}

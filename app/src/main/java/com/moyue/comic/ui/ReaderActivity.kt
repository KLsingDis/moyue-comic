package com.moyue.comic.ui

import android.content.Intent
import android.graphics.Bitmap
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
import com.moyue.comic.data.PageSource
import com.moyue.comic.data.PageSources
import com.moyue.comic.data.PasswordStore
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
    private lateinit var image: ImageView
    private lateinit var loading: TextView
    private lateinit var indicator: TextView
    private lateinit var hint: TextView
    private lateinit var topBar: LinearLayout

    private var source: PageSource? = null
    private var lastSave = 0L
    private var current: Bitmap? = null

    private var sessionStart = 0L
    private var flips = 0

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

    private fun buildUi(): View {
        rootView = FrameLayout(this)
        rootView.setBackgroundColor(PAPER)

        image = ImageView(this)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        rootView.addView(image, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        loading = mkText(getString(com.moyue.comic.R.string.loading), 13f, false, INK2)
        loading.gravity = Gravity.CENTER
        val lpL = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpL.gravity = Gravity.CENTER
        rootView.addView(loading, lpL)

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
        rootView.addView(zones, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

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

        val lpTop = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpTop.gravity = Gravity.TOP
        rootView.addView(topBar, lpTop)

        hint = mkText("", 11f, false, INK2)
        hint.setPadding(dp(14), dp(6), dp(14), dp(6))
        hint.setBackgroundColor(CHIP)
        hint.visibility = View.GONE
        val lpHint = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lpHint.gravity = Gravity.BOTTOM or Gravity.START
        lpHint.setMargins(dp(12), 0, 0, dp(16))
        rootView.addView(hint, lpHint)
        return rootView
    }

    private fun toggleBar() {
        topBar.visibility = if (topBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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

    private fun render() {
        indicator.text = getString(com.moyue.comic.R.string.reader_page, index + 1, total)
        loading.visibility = View.VISIBLE

        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val target = index   // 快速连点翻页时，只认最后一次请求，防止旧页迟到覆盖

        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try { source?.decode(target, w, h) } catch (e: Exception) { null }
            }
            if (isFinishing || isDestroyed) return@launch
            if (target != index) return@launch
            loading.visibility = View.GONE
            if (bmp == null) {
                // 加密包在密码错误时才走到这里，回到密码入口而不是「文件损坏」
                val encrypted = source?.encrypted == true
                if (encrypted) PasswordStore.remove(series.packageId)
                fail(if (encrypted) "ENCRYPTED" else "DAMAGED")
                return@launch
            }
            // 不显式 recycle：交给 GC，避免绘制中的位图被回收导致崩溃
            current = bmp
            image.setImageBitmap(bmp)
            saveProgress(false)
            maybeFullRefresh()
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

package com.moyue.comic.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SeriesActivity : AppCompatActivity() {

    private lateinit var series: VirtualSeries
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("seriesId") ?: ""
        val s = SeriesRepo.get(id)
        if (s == null) {
            startActivity(Intent(this, ErrorActivity::class.java).putExtra("kind", "DAMAGED"))
            finish()
            return
        }
        series = s
        setContentView(buildUi())
        render()
        refreshPackageWorks()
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

        val header = mkHeader(displaySeriesTitle(series.title))
        val back = mkText(getString(com.moyue.comic.R.string.back), 12f, false, INK)
        back.setPadding(dp(10), dp(6), dp(10), dp(6))
        back.setBackgroundColor(CHIP)
        back.setOnClickListener { finish() }
        header.addView(back)
        root.addView(header)
        root.addView(mkLine())

        val sv = ScrollView(this)
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(16), dp(16), dp(24))
        sv.addView(content)
        root.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun render() {
        content.removeAllViews()

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL

        val shownTitle = displaySeriesTitle(series.title)
        val cover = CoverView(this)
        val p = ProgressStore.getWork(this, series.packageId, series.seriesId)
        cover.title = shownTitle
        cover.badge = if (series.workCount > 1) getString(com.moyue.comic.R.string.badge_same_package) else ""
        cover.ratio = if (p != null && p.hasProgress) p.ratio else -1f
        top.addView(cover, LinearLayout.LayoutParams(dp(110), dp(150)))

        // 实拍封面（异步，回调时校验仍是同一本）
        cover.tag = series.seriesId
        CoverLoader.load(this, series, dp(220)) { bmp ->
            if (cover.tag == series.seriesId) cover.cover = bmp
        }

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(14), 0, 0, 0)
        col.addView(mkText(shownTitle, 17f, true, INK))
        col.addView(mkSpace(6))
        val info = StringBuilder()
        info.append(getString(com.moyue.comic.R.string.series_info_pages, series.pageCount))
        info.append(" · ").append(if (series.format == "pdf") "PDF" else series.format.uppercase())
        if (series.workCount > 1) info.append(getString(com.moyue.comic.R.string.series_info_multi, series.workCount))
        col.addView(mkText(info.toString(), 12f, false, INK2))
        col.addView(mkSpace(4))
        col.addView(mkText(
            if (p != null && p.hasProgress)
                getString(com.moyue.comic.R.string.series_progress_detail, p.pageIndex, p.totalPages)
            else getString(com.moyue.comic.R.string.series_not_started),
            12f, false, INK2
        ))
        col.addView(mkSpace(8))
        val pkgName = if (series.isSaf) getString(com.moyue.comic.R.string.series_saf_archive)
        else File(series.packagePath).name
        col.addView(mkText(getString(com.moyue.comic.R.string.series_source_package, pkgName), 11f, false, INK2))

        // RAR 固实包一次性告知跳页代价（不弹窗，不阻断）
        if (series.isSolidFormat) {
            col.addView(mkSpace(6))
            col.addView(mkText(
                getString(com.moyue.comic.R.string.series_solid_tip),
                11f, false, INK2
            ))
        }
        top.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(top)

        content.addView(mkSpace(18))

        val startIdx = if (p != null && p.hasProgress) (p.pageIndex - 1).coerceAtLeast(0) else 0
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        val bContinue = mkButton(
            getString(if (p != null && p.hasProgress) com.moyue.comic.R.string.series_continue_reading else com.moyue.comic.R.string.series_start_reading)
        ) {
            openReader(startIdx)
        }
        btnRow.addView(bContinue, LinearLayout.LayoutParams(0, dp(48), 1f))
        content.addView(btnRow)

        // 同包多作品时给一条「换个作品」的入口：详情页只负责展示与跳转，
        // 真正挑作品的界面是封面网格（文件树已在 1.3.4 删除）
        if (series.workCount > 1) {
            content.addView(mkSpace(10))
            val bGrid = mkButton(getString(com.moyue.comic.R.string.series_open_grid), false) {
                startActivity(
                    Intent(this, WorksGridActivity::class.java)
                        .putExtra("packagePath", series.packagePath)
                        .putExtra("sourceType", series.sourceType)
                )
            }
            content.addView(bGrid, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ))
        }

        content.addView(mkSpace(22))
        content.addView(mkText(getString(com.moyue.comic.R.string.series_other_works), 14f, true, INK))
        content.addView(mkSpace(8))
        content.addView(mkLine())

        val others = SeriesRepo.all()
            .filter { it.packageId == series.packageId && it.seriesId != series.seriesId }
            .sortedWith(Comparator<VirtualSeries> { a, b -> ArchiveEngine.compareNatural(a.title, b.title) })
        if (others.isEmpty()) {
            content.addView(mkText(getString(com.moyue.comic.R.string.series_no_other_works), 12f, false, INK2))
        } else {
            for (o in others) {
                content.addView(buildOtherRow(o))
                content.addView(mkLine())
            }
        }
    }

    private fun buildOtherRow(o: VirtualSeries): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(10), 0, dp(10))

        val shownTitle = displaySeriesTitle(o.title)
        val cover = CoverView(this)
        val p = ProgressStore.getWork(this, o.packageId, o.seriesId)
        cover.title = shownTitle
        cover.ratio = if (p != null && p.hasProgress) p.ratio else -1f
        row.addView(cover, LinearLayout.LayoutParams(dp(40), dp(54)))
        cover.tag = o.seriesId
        CoverLoader.load(this, o, dp(90)) { bmp ->
            if (cover.tag == o.seriesId) cover.cover = bmp
        }

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(12), 0, 0, 0)
        col.addView(mkText(shownTitle, 14f, false, INK))
        col.addView(mkSpace(3))
        col.addView(mkText(
            if (p != null && p.hasProgress)
                getString(com.moyue.comic.R.string.library_progress_pages, p.pageIndex, p.totalPages)
            else getString(com.moyue.comic.R.string.library_page_count, o.pageCount),
            11f, false, INK2
        ))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(mkText(getString(com.moyue.comic.R.string.open), 12f, false, INK))
        row.setOnClickListener {
            // 同包的另一本：直接进阅读器（接着它自己的进度），不再绕一层详情页
            startActivity(ArchiveRouter.readIntent(this, o, ArchiveRouter.startIndexOf(this, o)))
            finish()
        }
        return row
    }

    private fun openReader(startIndex: Int) {
        startActivity(ArchiveRouter.readIntent(this, series, startIndex))
        finish()
    }


    /** 补齐同包其他作品（从包内文件树进入时仓库里可能只有一条） */
    private fun refreshPackageWorks() {
        if (series.format == "pdf") return
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) {
                try {
                    val file = SourceResolver.resolve(this@SeriesActivity, series.packagePath, series.sourceType)
                        ?: return@withContext emptyList<VirtualSeries>()
                    ArchiveEngine.openSeries(
                        file, Prefs.virtualSeries(this@SeriesActivity),
                        Prefs.threshold(this@SeriesActivity),
                        series.sourceType, series.packagePath
                    )
                } catch (e: Exception) { emptyList<VirtualSeries>() }
            }
            if (all.size > 1) {
                SeriesRepo.putAll(all)
                render()
            }
        }
    }
}

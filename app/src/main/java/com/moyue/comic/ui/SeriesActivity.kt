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

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(series.title)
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

        val cover = CoverView(this)
        val p = ProgressStore.getWork(this, series.packageId, series.seriesId)
        cover.title = series.title
        cover.badge = if (series.workCount > 1) "同包" else ""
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
        col.addView(mkText(series.title, 17f, true, INK))
        col.addView(mkSpace(6))
        val info = StringBuilder()
        info.append("${series.pageCount} 页")
        info.append(" · ").append(if (series.format == "pdf") "PDF" else series.format.uppercase())
        if (series.workCount > 1) info.append(" · 同包 ${series.workCount} 部")
        col.addView(mkText(info.toString(), 12f, false, INK2))
        col.addView(mkSpace(4))
        col.addView(mkText(
            if (p != null && p.hasProgress) "进度：读到 ${p.pageIndex}/${p.totalPages} 页" else "尚未开始",
            12f, false, INK2
        ))
        col.addView(mkSpace(8))
        val pkgName = if (series.isSaf) "已授权目录内的压缩包"
        else File(series.packagePath).name
        col.addView(mkText("来源包：" + pkgName, 11f, false, INK2))

        // RAR 固实包一次性告知跳页代价（不弹窗，不阻断）
        if (series.isSolidFormat) {
            col.addView(mkSpace(6))
            col.addView(mkText(
                "RAR 包：跳页可能需要顺序解压，首次跳转较慢",
                11f, false, INK2
            ))
        }
        top.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(top)

        content.addView(mkSpace(18))

        val startIdx = if (p != null && p.hasProgress) (p.pageIndex - 1).coerceAtLeast(0) else 0
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        val bContinue = mkButton(if (p != null && p.hasProgress) "继续阅读" else "开始阅读") {
            openReader(startIdx)
        }
        btnRow.addView(bContinue, LinearLayout.LayoutParams(0, dp(48), 1f))
        content.addView(btnRow)

        if (series.workCount > 1 || series.innerRoot.isNotEmpty() || series.format != "pdf") {
            content.addView(mkSpace(10))
            val bTree = mkButton("进入包内文件树", false) { openTree() }
            content.addView(bTree, LinearLayout.LayoutParams(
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
            content.addView(mkText("该包内暂无其他作品", 12f, false, INK2))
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

        val cover = CoverView(this)
        val p = ProgressStore.getWork(this, o.packageId, o.seriesId)
        cover.title = o.title
        cover.ratio = if (p != null && p.hasProgress) p.ratio else -1f
        row.addView(cover, LinearLayout.LayoutParams(dp(40), dp(54)))
        cover.tag = o.seriesId
        CoverLoader.load(this, o, dp(90)) { bmp ->
            if (cover.tag == o.seriesId) cover.cover = bmp
        }

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(12), 0, 0, 0)
        col.addView(mkText(o.title, 14f, false, INK))
        col.addView(mkSpace(3))
        col.addView(mkText(
            if (p != null && p.hasProgress) "读到 ${p.pageIndex}/${p.totalPages}" else "${o.pageCount} 页",
            11f, false, INK2
        ))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(mkText("打开", 12f, false, INK))
        row.setOnClickListener {
            startActivity(Intent(this, SeriesActivity::class.java)
                .putExtra("seriesId", o.seriesId))
            finish()
        }
        return row
    }

    private fun openReader(startIndex: Int) {
        startActivity(Intent(this, ReaderActivity::class.java)
            .putExtra("seriesId", series.seriesId)
            .putExtra("startIndex", startIndex))
    }

    private fun openTree() {
        startActivity(Intent(this, ArchiveTreeActivity::class.java)
            .putExtra("packagePath", series.packagePath)
            .putExtra("sourceType", series.sourceType))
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

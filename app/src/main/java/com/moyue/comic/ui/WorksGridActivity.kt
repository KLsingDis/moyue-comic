package com.moyue.comic.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.InnerArchiveInfo
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.data.SubArchiveCache
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 一个压缩包里有多本时，用封面网格让用户挑。
 *
 * 这是 1.3.4 删掉「包内文件树」后的替代品：
 *  - 文件树按**路径**组织，用户要自己判断哪个目录是书；
 *  - 网格按**作品**组织，直接显示封面 + 标题 + 页数/进度，一眼就知道点哪个。
 *
 * 包中包（zip 里套 zip）在这里显示为一张「合集」卡片，点开时才按需解出到缓存
 * （[SubArchiveCache]），再按同一套规则路由：单本进阅读器，多本继续进网格。
 */
class WorksGridActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var adapter: WorksAdapter
    private lateinit var statusView: TextView
    private lateinit var titleView: TextView

    private var sourceKey: String = ""
    private var sourceType: String = VirtualSeries.SOURCE_FILE
    private lateinit var local: File
    private var packageId: String = ""
    private var format: String = "zip"
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceKey = intent.getStringExtra("packagePath") ?: ""
        sourceType = intent.getStringExtra("sourceType") ?: VirtualSeries.SOURCE_FILE
        if (sourceKey.isEmpty()) {
            fail("DAMAGED")
            return
        }
        setContentView(buildUi())
        load()
    }

    override fun onResume() {
        super.onResume()
        if (ScaleGate.rebuildIfChanged(this)) return
        // 从阅读器返回：进度条要跟着变
        if (::adapter.isInitialized && adapter.items.isNotEmpty()) adapter.notifyDataSetChanged()
    }

    private fun fail(kind: String) {
        startActivity(ArchiveRouter.errorIntent(this, kind, sourceKey, sourceType))
        finish()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(getString(com.moyue.comic.R.string.works_title))
        val back = mkText(getString(com.moyue.comic.R.string.back), 12f, false, INK)
        back.setPadding(dp(10), dp(6), dp(10), dp(6))
        back.setBackgroundColor(CHIP)
        back.setOnClickListener { finish() }
        header.addView(back)
        root.addView(header)
        root.addView(mkLine())

        titleView = mkText("", 13f, true, INK)
        titleView.setPadding(dp(16), dp(10), dp(16), dp(2))
        titleView.maxLines = 1
        root.addView(titleView)

        statusView = mkText("", 11f, false, INK2)
        statusView.setPadding(dp(16), 0, dp(16), dp(8))
        root.addView(statusView)
        root.addView(mkLine())

        recycler = RecyclerView(this)
        recycler.layoutManager = GridLayoutManager(this, 3)
        adapter = WorksAdapter(this) { card -> openCard(card) }
        recycler.adapter = adapter
        root.addView(recycler, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun load() {
        statusView.text = getString(com.moyue.comic.R.string.works_scanning)
        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val data = withContext(Dispatchers.IO) {
                val file = try {
                    SourceResolver.resolve(this@WorksGridActivity, sourceKey, sourceType)
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    null
                } catch (e: Exception) {
                    null
                } ?: return@withContext null

                val pw = PasswordStore.get(ArchiveEngine.packageId(file, sourceType, sourceKey))
                val fmt = ArchiveEngine.ext(file)
                val list = try {
                    ArchiveEngine.openSeries(
                        file, Prefs.virtualSeries(this@WorksGridActivity),
                        Prefs.threshold(this@WorksGridActivity), sourceType, sourceKey
                    )
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    emptyList<VirtualSeries>()
                } catch (e: Exception) {
                    emptyList<VirtualSeries>()
                }
                // 包中包：只有顶层确实没图（开不出系列）时才用内层包补卡片。
                // 顶层有图又有内层包时，顶层那本才是主作品，硬塞内层包会把书架搞乱。
                val inner = if (list.isEmpty()) {
                    try { ArchiveEngine.innerArchives(file, fmt, pw) } catch (e: Exception) {
                        emptyList<InnerArchiveInfo>()
                    }
                } else emptyList()
                Triple(file, list, inner)
            }

            if (isFinishing || isDestroyed) return@launch
            if (data == null) {
                fail(errKind)
                return@launch
            }
            local = data.first
            format = ArchiveEngine.ext(local)
            packageId = ArchiveEngine.packageId(local, sourceType, sourceKey)
            titleView.text = local.name

            val cards = ArrayList<Card>()
            for (s in data.second) cards.add(Card.SeriesCard(s))
            for (i in data.third) cards.add(Card.InnerCard(i))

            if (cards.isEmpty()) {
                fail(errKind)
                return@launch
            }
            SeriesRepo.putAll(data.second)
            adapter.submit(cards)
            statusView.text = getString(com.moyue.comic.R.string.works_count, cards.size)
            Analytics.log(this@WorksGridActivity, "works_grid_open",
                "n" to data.second.size, "inner" to data.third.size, "fmt" to format)
        }
    }

    private fun openCard(card: Card) {
        if (busy) return
        when (card) {
            is Card.SeriesCard -> {
                // 网格里点卡片 = 我就要这一本，直接进阅读器（接着进度）
                val s = card.series
                if (!s.indexed) {
                    startActivity(
                        Intent(this, LibraryActivity::class.java)
                            .putExtra("pendingPackage", s.packagePath)
                    )
                    return
                }
                startActivity(ArchiveRouter.readIntent(this, s, ArchiveRouter.startIndexOf(this, s)))
            }
            is Card.InnerCard -> extractAndOpen(card.info)
        }
    }

    /**
     * 解出内层包再路由。
     *
     * 超过 200MB 不自动解：A7 + 1GB 的机器上解一个 1GB 的内层包等于自杀，
     * 明确告诉用户「请单独解压」比转圈十分钟最后 OOM 好。
     */
    private fun extractAndOpen(info: InnerArchiveInfo) {
        if (SubArchiveCache.tooLarge(info)) {
            AlertDialog.Builder(this)
                .setTitle(com.moyue.comic.R.string.works_inner_too_large_title)
                .setMessage(getString(com.moyue.comic.R.string.works_inner_too_large, info.name))
                .setPositiveButton(com.moyue.comic.R.string.ok, null)
                .show()
            return
        }
        busy = true
        statusView.text = getString(com.moyue.comic.R.string.works_extracting, info.name)
        lifecycleScope.launch {
            val pw = PasswordStore.get(packageId)
            val made = withContext(Dispatchers.IO) {
                try {
                    SubArchiveCache.materialize(this@WorksGridActivity, local, packageId, info, pw)
                } catch (e: ArchiveException) {
                    null
                } catch (e: Exception) {
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            busy = false
            if (made == null) {
                statusView.text = getString(com.moyue.comic.R.string.works_extract_failed, info.name)
                Analytics.log(this@WorksGridActivity, "inner_extract",
                    "fmt" to format, "ok" to false)
                return@launch
            }
            val subs = withContext(Dispatchers.IO) {
                try {
                    SubArchiveCache.toSeries(
                        made, packageId, info,
                        Prefs.virtualSeries(this@WorksGridActivity),
                        Prefs.threshold(this@WorksGridActivity)
                    )
                } catch (e: ArchiveException) {
                    emptyList<VirtualSeries>()
                } catch (e: Exception) {
                    emptyList<VirtualSeries>()
                }
            }
            if (subs.isEmpty()) {
                statusView.text = getString(com.moyue.comic.R.string.works_extract_failed, info.name)
                return@launch
            }
            SeriesRepo.putAll(subs)
            Analytics.log(this@WorksGridActivity, "inner_extract",
                "n" to subs.size, "fmt" to format, "ok" to true)
            val single = ArchiveEngine.directReadTarget(subs)
            if (single != null) {
                startActivity(ArchiveRouter.readIntent(
                    this@WorksGridActivity, single,
                    ArchiveRouter.startIndexOf(this@WorksGridActivity, single)
                ))
            } else {
                // 内层包自己也是合集：把内层包当作新的「包」再进一层网格
                statusView.text = getString(com.moyue.comic.R.string.works_count, subs.size)
                val cards = subs.map { Card.SeriesCard(it) }
                adapter.submit(cards)
                titleView.text = info.name
                local = made
                packageId = subs.first().packageId
                format = ArchiveEngine.ext(made)
            }
        }
    }

    /** 网格卡片：要么是包里拆出来的一本，要么是包包里的一个内层包 */
    private sealed class Card {
        class SeriesCard(val series: VirtualSeries) : Card()
        class InnerCard(val info: InnerArchiveInfo) : Card()
    }

    private class WorksAdapter(
        val ctx: Context,
        val onClick: (Card) -> Unit
    ) : RecyclerView.Adapter<WorksAdapter.VH>() {

        var items: List<Card> = emptyList()

        fun submit(list: List<Card>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(10))

            val cover = CoverView(ctx)
            root.addView(cover, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(196)
            ))

            val sub = ctx.mkText("", 11f, false, INK2)
            sub.setPadding(ctx.dp(2), ctx.dp(5), ctx.dp(2), 0)
            sub.maxLines = 1
            root.addView(sub)
            return VH(root, cover, sub)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val targetPx = (ctx.resources.displayMetrics.widthPixels / 3).coerceAtLeast(160)
            val cover = holder.cover
            cover.cover = null

            when (val card = items[position]) {
                is Card.SeriesCard -> {
                    val s = card.series
                    val title = ctx.displaySeriesTitle(s.title)
                    holder.cover.tag = s.seriesId
                    cover.title = title
                    cover.badge = ""
                    val p = ProgressStore.getWork(ctx, s.packageId, s.seriesId)
                    cover.ratio = if (p != null && p.hasProgress) p.ratio else -1f
                    holder.sub.text = when {
                        p != null && p.hasProgress ->
                            ctx.getString(com.moyue.comic.R.string.library_progress_pages,
                                p.pageIndex, p.totalPages)
                        else -> ctx.getString(com.moyue.comic.R.string.library_page_count, s.pageCount)
                    }
                    CoverLoader.load(ctx, s, targetPx) { bmp ->
                        if (cover.tag == s.seriesId) cover.cover = bmp
                    }
                }
                is Card.InnerCard -> {
                    val tag = "inner:${card.info.path}"
                    holder.cover.tag = tag
                    cover.title = card.info.name.substringBeforeLast('.')
                    cover.badge = ctx.getString(com.moyue.comic.R.string.works_badge_inner)
                    cover.ratio = -1f
                    holder.sub.text = if (card.info.size > 0)
                        ctx.getString(com.moyue.comic.R.string.works_inner_size,
                            card.info.size / (1024 * 1024))
                    else ctx.getString(com.moyue.comic.R.string.works_badge_inner)
                }
            }
            holder.root.setOnClickListener { onClick(items[position]) }
        }

        class VH(val root: View, val cover: CoverView, val sub: TextView) :
            RecyclerView.ViewHolder(root)
    }
}

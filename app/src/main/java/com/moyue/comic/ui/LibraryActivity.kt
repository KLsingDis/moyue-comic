package com.moyue.comic.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.SafIndexer
import com.moyue.comic.data.SafScanner
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LibraryActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var adapter: ShelfAdapter
    private lateinit var emptyView: TextView
    private lateinit var statusView: TextView
    private lateinit var toggleBtn: TextView

    private var grid: Boolean = true
    private var importing: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        grid = Prefs.gridMode(this)

        if (!hasStorageAccess() && !Prefs.isSafLibrary(this)) {
            startActivity(Intent(this, PermissionGuideActivity::class.java))
        }

        setContentView(buildUi())
        load()
    }

    override fun onResume() {
        super.onResume()
        // 界面缩放档位变了就按新档位重建（dp()/sp() 是构建 View 时求值的）
        if (ScaleGate.rebuildIfChanged(this)) return
        // 从阅读器/设置返回后刷新进度与开关状态
        adapter.grid = grid
        load()
    }

    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(getString(com.moyue.comic.R.string.library_title))
        toggleBtn = mkText(
            getString(if (grid) com.moyue.comic.R.string.library_view_list else com.moyue.comic.R.string.library_view_grid),
            13f, false, INK
        )
        toggleBtn.setPadding(dp(10), dp(6), dp(10), dp(6))
        toggleBtn.setBackgroundColor(CHIP)
        toggleBtn.setOnClickListener {
            grid = !grid
            Prefs.setGridMode(this, grid)
            toggleBtn.text = getString(
                if (grid) com.moyue.comic.R.string.library_view_list else com.moyue.comic.R.string.library_view_grid
            )
            applyLayoutManager()
            adapter.grid = grid
            adapter.notifyDataSetChanged()
        }
        header.addView(toggleBtn)
        root.addView(header)
        root.addView(mkLine())

        statusView = mkText("", 11f, false, INK2)
        statusView.setPadding(dp(16), dp(4), dp(16), dp(6))
        root.addView(statusView)

        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )

        recycler = RecyclerView(this)
        recycler.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        content.addView(recycler, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        emptyView = mkText(getString(com.moyue.comic.R.string.library_empty), 14f, false, INK2)
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dp(32), dp(60), dp(32), dp(60))
        emptyView.visibility = View.GONE
        content.addView(emptyView)

        root.addView(content)

        root.addView(mkLine())
        root.addView(buildBottomBar())

        adapter = ShelfAdapter(this, grid) { s -> openSeries(s) }
        applyLayoutManager()
        recycler.adapter = adapter
        return root
    }

    private fun applyLayoutManager() {
        recycler.layoutManager = if (grid)
            GridLayoutManager(this, 3)
        else
            LinearLayoutManager(this)
    }

    private fun buildBottomBar(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(PAPER)

        val b1 = mkButton(getString(com.moyue.comic.R.string.tab_library)) { }
        val b2 = mkButton(getString(com.moyue.comic.R.string.tab_browse), false) {
            startActivity(Intent(this, BrowseActivity::class.java))
        }
        val b3 = mkButton(getString(com.moyue.comic.R.string.tab_settings), false) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        bar.addView(b1, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.addView(b2, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.addView(b3, LinearLayout.LayoutParams(0, dp(52), 1f))
        return bar
    }

    private fun load() {
        val rootPath = Prefs.libraryRoot(this)
        val vOn = Prefs.virtualSeries(this)
        val th = Prefs.threshold(this)
        val saf = SafScanner.isSafRoot(rootPath)
        val lazyScan = saf && Prefs.lazyImport(this)

        statusView.text = when {
            !saf -> rootPath
            lazyScan -> getString(com.moyue.comic.R.string.library_lazy_mode)
            else -> getString(com.moyue.comic.R.string.library_saf_mode)
        }

        lifecycleScope.launch {
            val started = System.currentTimeMillis()
            val list = withContext(Dispatchers.IO) {
                if (saf) SafScanner.scan(this@LibraryActivity, rootPath, vOn, th, lazyScan)
                else ArchiveEngine.scan(File(rootPath), vOn, th)
            }
            adapter.submit(list)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            val ms = (System.currentTimeMillis() - started).coerceAtMost(600_000)
            Analytics.log(
                this@LibraryActivity, "scan_finish",
                "n" to list.size, "ms" to ms,
                "mode" to (if (saf) (if (lazyScan) "saf_lazy" else "saf") else "file"),
                "ok" to list.isNotEmpty()
            )
            statusView.text = when {
                saf && lazyScan -> getString(com.moyue.comic.R.string.library_lazy_count, list.size)
                saf -> getString(com.moyue.comic.R.string.library_saf_count, list.size)
                else -> getString(com.moyue.comic.R.string.library_file_count, rootPath, list.size)
            }
        }
    }

    /** 点卡片：已索引直接进系列页；占位卡先按需导入这一包 */
    private fun openSeries(s: VirtualSeries) {
        if (s.indexed) {
            startActivity(Intent(this, SeriesActivity::class.java).putExtra("seriesId", s.seriesId))
            return
        }
        if (importing == s.packageId) return
        importing = s.packageId
        statusView.text = getString(com.moyue.comic.R.string.library_importing, s.title)
        val t0 = System.currentTimeMillis()

        SafIndexer.index(this, s) { list, err ->
            if (isFinishing || isDestroyed) return@index
            importing = ""
            val ms = (System.currentTimeMillis() - t0).coerceAtMost(600_000)
            if (list.isNullOrEmpty()) {
                statusView.text = getString(com.moyue.comic.R.string.library_import_failed, s.title)
                Analytics.log(
                    this, "saf_lazy_fail",
                    "kind" to (err ?: "DAMAGED"), "fmt" to s.format, "ms" to ms, "ok" to false
                )
                startActivity(
                    Intent(this, ErrorActivity::class.java)
                        .putExtra("kind", err ?: "DAMAGED")
                        .putExtra("packagePath", s.packagePath)
                        .putExtra("sourceType", s.sourceType)
                )
                return@index
            }
            adapter.replacePackage(s.packageId, list)
            emptyView.visibility = View.GONE
            statusView.text = getString(com.moyue.comic.R.string.library_lazy_count, adapter.itemCount)
            Analytics.log(
                this, "saf_lazy_import",
                "n" to list.size, "fmt" to list.first().format, "ms" to ms, "ok" to true
            )
            startActivity(
                Intent(this, SeriesActivity::class.java)
                    .putExtra("seriesId", list.first().seriesId)
            )
        }
    }

    private class ShelfAdapter(
        val ctx: Context,
        var grid: Boolean,
        val onClick: (VirtualSeries) -> Unit
    ) : RecyclerView.Adapter<ShelfAdapter.VH>() {

        var items: List<VirtualSeries> = emptyList()

        fun submit(l: List<VirtualSeries>) {
            items = l
            notifyDataSetChanged()
        }

        /** 某包导入完成后，用它替换掉同一包的占位卡 */
        fun replacePackage(packageId: String, list: List<VirtualSeries>) {
            val rest = items.filter { it.packageId != packageId }
            items = rest + list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = if (grid) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            return if (viewType == 0) createGrid() else createList()
        }

        private fun createGrid(): VH {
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
            return VH(root, cover, sub, null)
        }

        private fun createList(): VH {
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            root.setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))

            val cover = CoverView(ctx)
            root.addView(cover, LinearLayout.LayoutParams(ctx.dp(56), ctx.dp(76)))

            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.setPadding(ctx.dp(12), 0, 0, 0)

            val title = ctx.mkText("", 15f, true, INK)
            title.maxLines = 1
            val sub = ctx.mkText("", 12f, false, INK2)
            sub.setPadding(0, ctx.dp(4), 0, 0)

            col.addView(title)
            col.addView(sub)
            root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return VH(root, cover, sub, title)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            val shownTitle = ctx.displaySeriesTitle(s.title)
            holder.cover.tag = s.seriesId
            holder.cover.title = shownTitle
            holder.cover.badge = if (s.workCount > 1) ctx.getString(com.moyue.comic.R.string.badge_same_package) else ""
            holder.titleView?.text = shownTitle

            // 占位卡：还没导入，没有页数也没有封面，别去碰包（碰一下就要拷贝几十兆）
            if (!s.indexed) {
                holder.cover.ratio = -1f
                holder.cover.cover = null
                holder.sub.text = ctx.getString(com.moyue.comic.R.string.library_pending)
                holder.root.setOnClickListener { onClick(s) }
                return
            }

            val p = ProgressStore.getWork(ctx, s.packageId, s.seriesId)
            holder.cover.ratio = if (p != null && p.hasProgress) p.ratio else -1f
            holder.sub.text = when {
                p != null && p.hasProgress -> ctx.getString(com.moyue.comic.R.string.library_progress_pages, p.pageIndex, p.totalPages)
                s.workCount > 1 -> ctx.getString(com.moyue.comic.R.string.library_page_count_multi, s.pageCount, s.workCount)
                else -> ctx.getString(com.moyue.comic.R.string.library_page_count, s.pageCount)
            }
            holder.root.setOnClickListener { onClick(s) }

            // 真实封面：异步加载 + tag 校验，防止 RecyclerView 复用导致串图
            val targetPx = if (grid)
                (ctx.resources.displayMetrics.widthPixels / 3).coerceAtLeast(160)
            else ctx.dp(120)
            val cover = holder.cover
            cover.cover = null
            CoverLoader.load(ctx, s, targetPx) { bmp ->
                if (cover.tag == s.seriesId) cover.cover = bmp
            }
        }

        class VH(
            val root: View,
            val cover: CoverView,
            val sub: TextView,
            val titleView: TextView?
        ) : RecyclerView.ViewHolder(root)
    }
}

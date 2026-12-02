package com.moyue.comic.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.RarEngine
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * U3：进入压缩包逐文件浏览（KOReader 式）。全程不解压。
 * 支持 ZIP/CBZ 与 RAR/CBR（RAR 固实包会给跳页代价提示）。
 */
class ArchiveTreeActivity : AppCompatActivity() {

    private lateinit var packageFile: File
    private lateinit var sourceKey: String
    private var sourceType: String = VirtualSeries.SOURCE_FILE
    private lateinit var crumb: TextView
    private lateinit var adapter: TreeAdapter
    private var prefix: String = ""
    private var names: List<String> = emptyList()
    private var pkgId: String = ""
    private var format: String = "zip"
    private var solid: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceKey = intent.getStringExtra("packagePath") ?: ""
        sourceType = intent.getStringExtra("sourceType") ?: VirtualSeries.SOURCE_FILE
        if (sourceKey.isEmpty()) {
            fail("DAMAGED")
            return
        }
        setContentView(buildUi())

        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val resolved = withContext(Dispatchers.IO) {
                try {
                    SourceResolver.resolve(this@ArchiveTreeActivity, sourceKey, sourceType)
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    null
                } catch (e: Exception) {
                    null
                }
            }
            if (resolved == null) {
                fail(errKind)
                return@launch
            }
            // 对普通文件源优先用「原始路径」：分卷会在 RarEngine 内部自己拼合，
            // 若这里换成 cacheDir 的拼合副本，packageId 就会变，已读角标/进度全对不上
            packageFile = if (sourceType == VirtualSeries.SOURCE_SAF) resolved
            else File(sourceKey).takeIf { it.exists() } ?: resolved
            format = ArchiveEngine.ext(packageFile)
            pkgId = ArchiveEngine.packageId(packageFile, sourceType, sourceKey)
            loadNames()
        }
    }

    override fun onResume() {
        super.onResume()
        // 界面缩放档位变了就按新档位重建（dp()/sp() 是构建 View 时求值的）
        if (ScaleGate.rebuildIfChanged(this)) return
    }

    private fun fail(kind: String) {
        startActivity(
            Intent(this, ErrorActivity::class.java)
                .putExtra("kind", kind)
                .putExtra("packagePath", sourceKey)
                .putExtra("sourceType", sourceType)
        )
        finish()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        val header = mkHeader(getString(com.moyue.comic.R.string.tree_title))
        val toSeries = mkText(getString(com.moyue.comic.R.string.tree_switch_to_series), 12f, false, INK)
        toSeries.setPadding(dp(10), dp(6), dp(10), dp(6))
        toSeries.setBackgroundColor(CHIP)
        toSeries.setOnClickListener { switchToSeriesView() }
        header.addView(toSeries)
        root.addView(header)

        val up = mkText(getString(com.moyue.comic.R.string.back_up), 12f, false, INK)
        up.setPadding(dp(16), 0, dp(16), dp(8))
        up.setOnClickListener {
            if (prefix.isNotEmpty()) {
                val trimmed = prefix.trimEnd('/')
                prefix = if (trimmed.contains('/')) trimmed.substringBeforeLast('/') + "/" else ""
                render()
            } else finish()
        }
        root.addView(up)

        crumb = mkText("", 11f, false, INK2)
        crumb.setPadding(dp(16), 0, dp(16), dp(8))
        root.addView(crumb)
        root.addView(mkLine())

        val listView = RecyclerView(this)
        adapter = TreeAdapter(
            onFolder = { name -> prefix = prefix + name + "/"; render() },
            onFile = { path -> openInnerFile(path) }
        )
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter
        root.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun loadNames() {
        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val result = withContext(Dispatchers.IO) {
                try {
                    val list = ArchiveEngine.listImageNames(packageFile, format)
                    val isSolid = if (format == "cbr" || format == "rar") probeSolid(packageFile) else false
                    Pair(list, isSolid)
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    Pair(emptyList<String>(), false)
                } catch (e: Exception) {
                    Pair(emptyList<String>(), false)
                }
            }
            names = result.first
            solid = result.second
            if (names.isEmpty()) {
                fail(errKind)
                return@launch
            }
            render()
        }
    }

    /** 读一次固实标记即关掉句柄，避免文件锁泄漏 */
    private fun probeSolid(file: File): Boolean = try {
        RarEngine.probe(file).first
    } catch (e: Exception) {
        false
    }

    private fun render() {
        val base = packageFile.name
        crumb.text = base + (if (prefix.isEmpty()) " /" else " / " + prefix) +
            if (solid) getString(com.moyue.comic.R.string.tree_solid_suffix) else ""
        val dirs = LinkedHashSet<String>()
        val files = ArrayList<String>()
        for (n in names) {
            if (!n.startsWith(prefix)) continue
            val rest = n.substring(prefix.length)
            val slash = rest.indexOf('/')
            if (slash >= 0) dirs.add(rest.substring(0, slash)) else files.add(n)
        }
        val rows = ArrayList<TreeRow>()
        val folderLabel = getString(com.moyue.comic.R.string.tree_folder)
        val readLabel = getString(com.moyue.comic.R.string.tree_read_badge)
        dirs.sortedWith(Comparator<String> { a, b -> ArchiveEngine.compareNatural(a, b) })
            .forEach { rows.add(TreeRow(it, true, folderLabel, "", null)) }
        files.forEach { n ->
            val read = ProgressStore.isEntryRead(this, pkgId, n)
            rows.add(TreeRow(n.substringAfterLast('/'), false, "", if (read) readLabel else "", n))
        }
        adapter.submit(rows)
    }

    private fun openInnerFile(entryPath: String) {
        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val series = withContext(Dispatchers.IO) {
                try {
                    ArchiveEngine.openSeries(
                        packageFile, Prefs.virtualSeries(this@ArchiveTreeActivity),
                        Prefs.threshold(this@ArchiveTreeActivity), sourceType, sourceKey
                    )
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    emptyList<VirtualSeries>()
                } catch (e: Exception) {
                    emptyList<VirtualSeries>()
                }
            }
            val target = series.firstOrNull { s -> s.entries.any { it.path == entryPath } }
            if (target == null) {
                fail(errKind)
                return@launch
            }
            SeriesRepo.putAll(series)
            val idx = target.entries.indexOfFirst { it.path == entryPath }
            Analytics.log(
                this@ArchiveTreeActivity, "inner_file_open",
                "fmt" to format, "index" to idx, "total" to target.entries.size,
                "solid" to solid, "src" to sourceType
            )
            startActivity(Intent(this@ArchiveTreeActivity, ReaderActivity::class.java)
                .putExtra("seriesId", target.seriesId)
                .putExtra("startIndex", idx.coerceAtLeast(0)))
        }
    }

    private fun switchToSeriesView() {
        lifecycleScope.launch {
            var errKind = "DAMAGED"
            val series = withContext(Dispatchers.IO) {
                try {
                    ArchiveEngine.openSeries(
                        packageFile, Prefs.virtualSeries(this@ArchiveTreeActivity),
                        Prefs.threshold(this@ArchiveTreeActivity), sourceType, sourceKey
                    )
                } catch (e: ArchiveException) {
                    errKind = e.kind.name
                    emptyList<VirtualSeries>()
                } catch (e: Exception) {
                    emptyList<VirtualSeries>()
                }
            }
            if (series.isEmpty()) {
                fail(errKind)
                return@launch
            }
            SeriesRepo.putAll(series)
            val target = series.firstOrNull { it.innerRoot.isNotEmpty() && prefix.startsWith(it.innerRoot) }
                ?: series.first()
            Analytics.log(this@ArchiveTreeActivity, "archive_to_series", "n" to series.size, "fmt" to format)
            startActivity(Intent(this@ArchiveTreeActivity, SeriesActivity::class.java)
                .putExtra("seriesId", target.seriesId))
        }
    }

    private data class TreeRow(
        val name: String,
        val isDir: Boolean,
        val sub: String,
        val badge: String,
        val entryPath: String?
    )

    private class TreeAdapter(
        val onFolder: (String) -> Unit,
        val onFile: (String) -> Unit
    ) : RecyclerView.Adapter<TreeAdapter.VH>() {

        private var rows: List<TreeRow> = emptyList()

        fun submit(list: List<TreeRow>) {
            rows = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            root.setPadding(ctx.dp(16), ctx.dp(13), ctx.dp(16), ctx.dp(13))

            val icon = ctx.mkText("", 15f, false, INK)
            val name = ctx.mkText("", 14f, false, INK)
            name.maxLines = 1
            name.setPadding(ctx.dp(12), 0, ctx.dp(8), 0)
            val badge = ctx.mkText("", 10f, false, INK2)
            badge.setPadding(ctx.dp(6), ctx.dp(3), ctx.dp(6), ctx.dp(3))
            badge.setBackgroundColor(CHIP)

            root.addView(icon)
            root.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(badge)
            return VH(root, icon, name, badge)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rows[position]
            holder.icon.text = if (r.isDir) "▣" else "▤"
            holder.name.text = r.name
            holder.badge.text = r.badge
            holder.badge.visibility = if (r.badge.isEmpty()) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener {
                if (r.isDir) onFolder(r.name) else r.entryPath?.let { p -> onFile(p) }
            }
        }

        class VH(root: View, val icon: TextView, val name: TextView, val badge: TextView) :
            RecyclerView.ViewHolder(root)
    }
}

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
import com.moyue.comic.data.SafNode
import com.moyue.comic.data.SafScanner
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class BrowseActivity : AppCompatActivity() {

    private lateinit var crumb: TextView
    private lateinit var list: RecyclerView
    private lateinit var adapter: RowAdapter
    private lateinit var dir: File

    private var isSaf = false
    private var safRoot = ""
    private var relPath = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Prefs.libraryRoot(this)
        isSaf = SafScanner.isSafRoot(root)
        safRoot = if (isSaf) root else ""
        dir = if (isSaf) File("/") else File(root)
        setContentView(buildUi())
        render()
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

        val header = mkHeader(getString(com.moyue.comic.R.string.tab_browse))
        val up = mkText(getString(com.moyue.comic.R.string.back_up), 13f, false, INK)
        up.setPadding(dp(10), dp(6), dp(10), dp(6))
        up.setBackgroundColor(CHIP)
        up.setOnClickListener { goUp() }
        header.addView(up)
        root.addView(header)

        crumb = mkText("", 11f, false, INK2)
        crumb.setPadding(dp(16), 0, dp(16), dp(8))
        root.addView(crumb)
        root.addView(mkLine())

        list = RecyclerView(this)
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        adapter = RowAdapter { row -> onRow(row) }
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        return root
    }

    private fun goUp() {
        if (isSaf) {
            if (relPath.isNotEmpty()) {
                relPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""
                render()
            } else finish()
        } else {
            val parent = dir.parentFile
            if (parent != null) {
                dir = parent
                render()
            }
        }
    }

    private fun render() {
        val dirLabel = getString(com.moyue.comic.R.string.folder)
        val enterLabel = getString(com.moyue.comic.R.string.browse_enter)
        val openTreeLabel = getString(com.moyue.comic.R.string.browse_open_tree)
        val readLabel = getString(com.moyue.comic.R.string.browse_read)
        val tagArchive = getString(com.moyue.comic.R.string.browse_tag_archive)
        val tagCbr = getString(com.moyue.comic.R.string.browse_tag_cbr)
        val tagPdf = getString(com.moyue.comic.R.string.browse_tag_pdf)
        val tagOther = getString(com.moyue.comic.R.string.browse_tag_other)

        if (isSaf) {
            crumb.text = getString(com.moyue.comic.R.string.browse_saf_root) +
                (if (relPath.isEmpty()) " /" else " / $relPath")
            lifecycleScope.launch {
                val rows = withContext(Dispatchers.IO) {
                    SafScanner.listChildren(this@BrowseActivity, safRoot, relPath).map { n ->
                        if (n.isDir) Row(n.name, true, dirLabel, enterLabel, null, n)
                        else {
                            val tag = when (n.name.substringAfterLast('.', "").lowercase()) {
                                "cbz", "zip" -> tagArchive
                                "cbr", "rar" -> tagCbr
                                "pdf" -> tagPdf
                                else -> tagOther
                            }
                            val sub = "${n.size / 1024} KB · $tag"
                            val canEnter = Prefs.enterArchiveTree(this@BrowseActivity) &&
                                SafScanner.isReadableName(n.name)
                            Row(n.name, false, sub, if (canEnter) openTreeLabel else readLabel, null, n)
                        }
                    }
                }
                adapter.submit(rows)
            }
            return
        }

        if (!dir.exists() || !dir.isDirectory) {
            dir = File(Prefs.libraryRoot(this))
        }
        crumb.text = dir.absolutePath

        val rows = ArrayList<Row>()
        val files = dir.listFiles()?.sortedWith(Comparator<File> { a, b ->
            if (a.isDirectory != b.isDirectory) {
                if (a.isDirectory) -1 else 1
            } else ArchiveEngine.compareNatural(a.name, b.name)
        }) ?: emptyList()

        for (f in files) {
            when {
                f.isDirectory -> rows.add(Row(f.name, true, dirLabel, enterLabel, f, null))
                ArchiveEngine.isReadable(f) -> {
                    val tag = when (ArchiveEngine.ext(f)) {
                        "cbz", "zip" -> tagArchive
                        "cbr", "rar" -> tagCbr
                        else -> tagPdf
                    }
                    val canEnter = Prefs.enterArchiveTree(this) && ArchiveEngine.isArchive(f)
                    rows.add(Row(f.name, false, "${f.length() / 1024} KB · $tag",
                        if (canEnter) openTreeLabel else readLabel, f, null))
                }
            }
        }
        adapter.submit(rows)
    }

    private fun onRow(row: Row) {
        if (row.isDir) {
            if (isSaf) {
                relPath = row.node?.relPath ?: return
            } else {
                dir = File(dir, row.name)
            }
            render()
            return
        }
        val node = row.node
        if (node != null && isSaf) {
            openSafFile(node)
        } else {
            row.file?.let { openArchive(it.absolutePath, VirtualSeries.SOURCE_FILE) }
        }
    }

    private fun openSafFile(node: SafNode) {
        val enterTree = Prefs.enterArchiveTree(this) && SafScanner.isReadableName(node.name)
        if (enterTree) {
            Analytics.log(this, "archive_enter", "src" to "saf", "fmt" to ext(node.name))
            startActivity(Intent(this, ArchiveTreeActivity::class.java)
                .putExtra("packagePath", node.uri.toString())
                .putExtra("sourceType", VirtualSeries.SOURCE_SAF))
            return
        }
        lifecycleScope.launch {
            val local = withContext(Dispatchers.IO) { SafScanner.materialize(this@BrowseActivity, node) }
            if (local == null) {
                startActivity(Intent(this@BrowseActivity, ErrorActivity::class.java)
                    .putExtra("kind", "DAMAGED"))
                return@launch
            }
            readPackage(local, node.uri.toString(), VirtualSeries.SOURCE_SAF)
        }
    }

    private fun openArchive(packagePath: String, sourceType: String) {
        val enterTree = Prefs.enterArchiveTree(this) && ArchiveEngine.isReadable(File(packagePath))
        if (enterTree) {
            Analytics.log(this, "archive_enter", "src" to sourceType, "fmt" to ext(packagePath))
            startActivity(Intent(this, ArchiveTreeActivity::class.java)
                .putExtra("packagePath", packagePath)
                .putExtra("sourceType", sourceType))
            return
        }
        lifecycleScope.launch {
            readPackage(File(packagePath), packagePath, sourceType)
        }
    }

    /** U3 关闭时：跳过文件树，直接按作品/单卷开读 */
    private suspend fun readPackage(local: File, sourceKey: String, sourceType: String) {
        var errKind = "DAMAGED"
        val series = withContext(Dispatchers.IO) {
            try {
                ArchiveEngine.openSeries(
                    local, Prefs.virtualSeries(this@BrowseActivity),
                    Prefs.threshold(this@BrowseActivity),
                    sourceType, sourceKey
                )
            } catch (e: ArchiveException) {
                errKind = e.kind.name
                emptyList<VirtualSeries>()
            } catch (e: Exception) {
                emptyList<VirtualSeries>()
            }
        }
        if (series.isEmpty()) {
            startActivity(
                Intent(this@BrowseActivity, ErrorActivity::class.java)
                    .putExtra("kind", errKind)
                    .putExtra("packagePath", sourceKey)
                    .putExtra("sourceType", sourceType)
            )
            return
        }
        SeriesRepo.putAll(series)
        startActivity(Intent(this@BrowseActivity, SeriesActivity::class.java)
            .putExtra("seriesId", series.first().seriesId))
    }

    private fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()

    private data class Row(
        val name: String,
        val isDir: Boolean,
        val sub: String,
        val tag: String,
        val file: File?,
        val node: SafNode?
    )

    private class RowAdapter(val onClick: (Row) -> Unit) :
        RecyclerView.Adapter<RowAdapter.VH>() {

        private var rows: List<Row> = emptyList()

        fun submit(list: List<Row>) {
            rows = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            root.setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))

            val icon = ctx.mkText("", 16f, false, INK)
            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.setPadding(ctx.dp(12), 0, ctx.dp(10), 0)
            val name = ctx.mkText("", 15f, false, INK)
            name.maxLines = 1
            val sub = ctx.mkText("", 11f, false, INK2)
            col.addView(name)
            col.addView(sub)

            val tag = ctx.mkText("", 11f, false, INK)
            tag.setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
            tag.setBackgroundColor(CHIP)

            root.addView(icon)
            root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(tag)
            return VH(root, icon, name, sub, tag)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rows[position]
            holder.icon.text = if (r.isDir) "▣" else "▤"
            holder.name.text = r.name
            holder.sub.text = r.sub
            holder.tag.text = r.tag
            holder.itemView.setOnClickListener { onClick(r) }
        }

        class VH(
            root: View, val icon: TextView, val name: TextView,
            val sub: TextView, val tag: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}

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
        // 压缩包一律显示中性的「打开」：到底进文件树还是直接开读，
        // 要看包里是不是还有子包/多作品，那个判断必须开包才知道，
        // 不能放在列表渲染里（一屏几十个包 = 几十次 IO）。
        val openLabel = getString(com.moyue.comic.R.string.open)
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
                            Row(n.name, false, sub, openLabel, null, n)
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
                    rows.add(Row(f.name, false, "${f.length() / 1024} KB · $tag",
                        openLabel, f, null))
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
        lifecycleScope.launch {
            val local = withContext(Dispatchers.IO) { SafScanner.materialize(this@BrowseActivity, node) }
            if (local == null) {
                startActivity(Intent(this@BrowseActivity, ErrorActivity::class.java)
                    .putExtra("kind", "DAMAGED"))
                return@launch
            }
            route(local, node.uri.toString(), VirtualSeries.SOURCE_SAF)
        }
    }

    private fun openArchive(packagePath: String, sourceType: String) {
        lifecycleScope.launch {
            route(File(packagePath), packagePath, sourceType)
        }
    }

    /**
     * 点一个包之后的唯一分岔口：进包内文件树，还是直接开读。
     *
     * 判定必须先开包（包中包/多作品只有开包才知道），所以只能放在**点击时**做，
     * 不能放进 [render] 的列表循环里 —— 一屏几十个包就是几十次磁盘 IO。
     *
     * 这里顺便把 [ArchiveEngine.openSeries] 的结果留着复用：真直读时就不用再开一次包。
     */
    private suspend fun route(local: File, sourceKey: String, sourceType: String) {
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
        // 纯「包中包」的合集（里层才是漫画，顶层没有图）开不出系列，
        // 这时唯一能去的地方就是文件树，不能报损坏。
        val wantsTree = Prefs.enterArchiveTree(this)
        val enterTree = if (series.isEmpty()) {
            withContext(Dispatchers.IO) { ArchiveEngine.hasInnerArchives(local) }
        } else {
            wantsTree && withContext(Dispatchers.IO) { ArchiveEngine.needsTreeEntry(local, series) }
        }

        val format = ArchiveEngine.ext(local)
        if (enterTree) {
            // 合集/包中包才值得多一层：让用户自己选具体哪一本
            Analytics.log(this, "archive_enter", "src" to sourceType, "fmt" to format,
                "works" to series.size)
            startActivity(Intent(this, ArchiveTreeActivity::class.java)
                .putExtra("packagePath", sourceKey)
                .putExtra("sourceType", sourceType))
            return
        }
        if (series.isEmpty()) {
            fail(errKind, sourceKey, sourceType)
            return
        }

        SeriesRepo.putAll(series)
        Analytics.log(this, "archive_direct_read", "src" to sourceType, "fmt" to format,
            "works" to series.size)
        startActivity(Intent(this, SeriesActivity::class.java)
            .putExtra("seriesId", series.first().seriesId))
    }

    private fun fail(kind: String, sourceKey: String, sourceType: String) {
        startActivity(
            Intent(this@BrowseActivity, ErrorActivity::class.java)
                .putExtra("kind", kind)
                .putExtra("packagePath", sourceKey)
                .putExtra("sourceType", sourceType)
        )
    }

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

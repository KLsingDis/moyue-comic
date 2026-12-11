package com.moyue.comic.ui

import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.SafNode
import com.moyue.comic.data.SafScanner
import com.moyue.comic.data.ScanFilter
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
    private var resumedOnce = false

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
        // 从设置页恢复名单后回来，已排除标记要立刻更新
        if (resumedOnce) render() else resumedOnce = true
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        // 返回/上一级统一放在顶栏最左（与其它二级页同一位置、同一样式）。
        // 浏览页的语义是「上一层目录」，到书库根再按就退出回书架。
        val header = mkHeader(
            getString(com.moyue.comic.R.string.tab_browse),
            onBack = { goUp() },
            backLabel = getString(com.moyue.comic.R.string.back_up)
        )
        root.addView(header)

        crumb = mkText("", 11f, false, INK2)
        crumb.setPadding(dp(16), 0, dp(16), dp(8))
        root.addView(crumb)
        root.addView(mkLine())

        list = RecyclerView(this)
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        adapter = RowAdapter({ row -> onRow(row) }, { row -> onRowLongPress(row) })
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
            // 到了书库根就退出，不要一路往上走到 /sdcard（那等于绕过书库根）
            val rootPath = File(Prefs.libraryRoot(this)).absolutePath
            val parent = dir.parentFile
            if (dir.absolutePath == rootPath || parent == null) {
                finish()
            } else {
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
        val tagExcluded = getString(com.moyue.comic.R.string.browse_tag_excluded)
        val excludedKeys = Prefs.excludedKeysFor(this, Prefs.libraryRoot(this))

        if (isSaf) {
            crumb.text = getString(com.moyue.comic.R.string.browse_saf_root) +
                (if (relPath.isEmpty()) " /" else " / $relPath")
            lifecycleScope.launch {
                val rows = withContext(Dispatchers.IO) {
                    SafScanner.listChildren(this@BrowseActivity, safRoot, relPath).map { n ->
                        if (n.isDir) {
                            val excluded = n.uri.toString() in excludedKeys
                            val sub = if (excluded) "$dirLabel · $tagExcluded" else dirLabel
                            Row(n.name, true, sub, enterLabel, null, n, excluded)
                        } else {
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
                f.isDirectory -> {
                    val excluded = f.absolutePath in excludedKeys
                    val sub = if (excluded) "$dirLabel · $tagExcluded" else dirLabel
                    rows.add(Row(f.name, true, sub, enterLabel, f, null, excluded))
                }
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

    /** 长按文件夹：排除 / 恢复；退出通道始终保留（D4） */
    private fun onRowLongPress(row: Row) {
        if (!row.isDir) return
        val key = if (isSaf) row.node?.uri?.toString() ?: return
        else row.file?.absolutePath ?: return
        val root = Prefs.libraryRoot(this)
        val effective = Prefs.excludedKeysFor(this, root)

        if (key in effective) {
            showMoyueDialog(
                title = getString(com.moyue.comic.R.string.browse_restore_folder),
                actions = listOf(
                    getString(com.moyue.comic.R.string.browse_restore_folder) to {
                        Prefs.removeExcludedDir(this, root, key)
                        Toast.makeText(
                            this, com.moyue.comic.R.string.browse_restore_done, Toast.LENGTH_SHORT
                        ).show()
                        render()
                    }
                ),
                cancel = getString(com.moyue.comic.R.string.cancel)
            )
            return
        }

        // 上级已经排除时不写入新条目，否则名单里全是永远不生效的冗余项
        if (effective.any { it != key && ScanFilter.isDescendant(key, it) }) {
            Toast.makeText(
                this, com.moyue.comic.R.string.browse_excluded_parent, Toast.LENGTH_SHORT
            ).show()
            return
        }

        showMoyueDialog(
            title = getString(com.moyue.comic.R.string.browse_exclude_folder),
            body = mkText(
                getString(com.moyue.comic.R.string.browse_exclude_folder_msg, row.name),
                14f, false, INK
            ),
            actions = listOf(
                getString(com.moyue.comic.R.string.browse_exclude_folder) to {
                    Prefs.addExcludedDir(this, root, key)
                    Toast.makeText(
                        this, com.moyue.comic.R.string.browse_exclude_done, Toast.LENGTH_SHORT
                    ).show()
                    render()
                }
            ),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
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
                startActivity(ArchiveRouter.errorIntent(
                    this@BrowseActivity, "DAMAGED", node.uri.toString(), VirtualSeries.SOURCE_SAF
                ))
                return@launch
            }
            route(node.uri.toString(), VirtualSeries.SOURCE_SAF)
        }
    }

    private fun openArchive(packagePath: String, sourceType: String) {
        lifecycleScope.launch { route(packagePath, sourceType) }
    }

    /**
     * 点一个包之后交给 [ArchiveRouter]：单本直读，多作品/包中包进封面网格。
     *
     * 判定必须先开包（里面几本只有开包才知道），所以只能放在**点击时**做，
     * 不能放进 [render] 的列表循环里 —— 一屏几十个包就是几十次磁盘 IO。
     */
    private suspend fun route(sourceKey: String, sourceType: String) {
        when (val out = ArchiveRouter.openPackage(this, sourceKey, sourceType)) {
            is ArchiveRouter.Outcome.Go -> startActivity(out.intent)
            is ArchiveRouter.Outcome.Fail -> startActivity(
                ArchiveRouter.errorIntent(this, out.kind, sourceKey, sourceType)
            )
        }
    }

    private fun fail(kind: String, sourceKey: String, sourceType: String) {
        startActivity(ArchiveRouter.errorIntent(this, kind, sourceKey, sourceType))
    }

    private data class Row(
        val name: String,
        val isDir: Boolean,
        val sub: String,
        val tag: String,
        val file: File?,
        val node: SafNode?,
        /** 目录是否已被排除出扫描（仅目录行有意义） */
        val excluded: Boolean = false
    )

    private class RowAdapter(
        val onClick: (Row) -> Unit,
        val onLongClick: (Row) -> Unit
    ) :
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
            // RecyclerView 给 item 的默认 LayoutParams 是 WRAP_CONTENT：
            // 行根只有内容宽，下面 col 的 weight=1 分不到任何剩余空间，
            // 「进入/打开」chip 就会紧跟在文件名后面、每行参差。
            // 必须显式声明 MATCH_PARENT，weight 才有意义。
            root.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )

            val icon = ctx.mkText("", 16f, false, INK)
            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.setPadding(ctx.dp(12), 0, ctx.dp(10), 0)
            val name = ctx.mkText("", 15f, false, INK)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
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
            // 已排除的目录压灰并标 ⊘：仍然可以点进去看（退出通道始终保留）
            val ink = if (r.excluded) INK2 else INK
            holder.icon.setTextColor(ink)
            holder.name.setTextColor(ink)
            holder.sub.setTextColor(if (r.excluded) LINE else INK2)
            holder.tag.setTextColor(ink)
            if (r.excluded) holder.icon.text = "⊘"
            holder.itemView.setOnClickListener { onClick(r) }
            holder.itemView.setOnLongClickListener {
                if (!r.isDir) {
                    false
                } else {
                    onLongClick(r)
                    true
                }
            }
        }

        class VH(
            root: View, val icon: TextView, val name: TextView,
            val sub: TextView, val tag: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}

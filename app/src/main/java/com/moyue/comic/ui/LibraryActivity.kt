package com.moyue.comic.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.BookmarkStore
import com.moyue.comic.data.CoverLoader
import com.moyue.comic.data.CropStore
import com.moyue.comic.data.DeleteResult
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.ProgressStore
import com.moyue.comic.data.RarVolumes
import com.moyue.comic.data.SafIndexer
import com.moyue.comic.data.SafScanner
import com.moyue.comic.data.ScanFilter
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.ShelfCache
import com.moyue.comic.data.ShelfFilterSort
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LibraryActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var adapter: ShelfAdapter
    private lateinit var emptyView: TextView
    private lateinit var statusView: TextView
    private lateinit var skeleton: LinearLayout
    private lateinit var toggleBtn: TextView
    private lateinit var searchBtn: TextView
    private lateinit var searchRow: LinearLayout
    private lateinit var searchInput: android.widget.EditText
    private lateinit var sortBtn: TextView
    private val filterChips = HashMap<String, TextView>()

    private var searchQuery: String = ""

    private var grid: Boolean = true
    private var importing: String = ""

    /** 扫描进行中（防止 onCreate 与 onResume 各扫一遍） */
    private var scanning = false
    private var scanJob: Job? = null

    /** 冷启动快照读取中：期间 onResume 不要抢先开扫，否则快照白读 */
    private var cacheLoading = false
    /** 本次进程是否已经尝试过读快照（只试一次，后续重扫直接走真实扫描） */
    private var cacheTried = false

    /** 已完成至少一次扫描，且 [loadedSig] 是那次扫描用的参数 */
    private var scanned = false
    private var loadedSig = ""

    /** 内存快照：从阅读器返回时只刷进度，不再碰磁盘 */
    private var snapshot: List<VirtualSeries> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        grid = Prefs.gridMode(this)

        if (!hasStorageAccess() && !Prefs.isSafLibrary(this)) {
            startActivity(Intent(this, PermissionGuideActivity::class.java))
        }

        setContentView(buildUi())
        ensureLoaded()
    }

    override fun onResume() {
        super.onResume()
        // 界面缩放档位变了就按新档位重建（dp()/sp() 是构建 View 时求值的）
        if (ScaleGate.rebuildIfChanged(this)) return
        // 从阅读器/设置返回：参数没变就只刷进度，参数变了（换了书库目录、改了拆分开关）才重扫
        adapter.grid = grid
        ensureLoaded()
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
        searchBtn = mkText(getString(com.moyue.comic.R.string.shelf_search), 13f, false, INK)
        searchBtn.gravity = Gravity.CENTER
        searchBtn.setPadding(dp(10), dp(6), dp(10), dp(6))
        searchBtn.minHeight = dp(40)
        searchBtn.setBackgroundColor(CHIP)
        searchBtn.setOnClickListener {
            val show = searchRow.visibility != View.VISIBLE
            searchRow.visibility = if (show) View.VISIBLE else View.GONE
            if (!show && searchQuery.isNotEmpty()) {
                searchQuery = ""
                searchInput.setText("")
                refreshFilteredView()
            } else if (show) {
                searchInput.requestFocus()
            }
        }
        header.addView(searchBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })

        val refreshBtn = mkText(getString(com.moyue.comic.R.string.library_refresh), 13f, false, INK)
        refreshBtn.gravity = Gravity.CENTER
        refreshBtn.setPadding(dp(10), dp(6), dp(10), dp(6))
        refreshBtn.minHeight = dp(40)
        refreshBtn.setBackgroundColor(CHIP)
        refreshBtn.setOnClickListener {
            if (scanning) {
                Toast.makeText(
                    this, com.moyue.comic.R.string.library_scanning_busy, Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            // 显式刷新：作废快照，强制重新扫盘（新放进去的包不用重启进程）
            scanned = false
            loadedSig = ""
            ensureLoaded()
        }
        header.addView(refreshBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })

        toggleBtn = mkText(
            getString(if (grid) com.moyue.comic.R.string.library_view_list else com.moyue.comic.R.string.library_view_grid),
            13f, false, INK
        )
        toggleBtn.gravity = Gravity.CENTER
        toggleBtn.setPadding(dp(10), dp(6), dp(10), dp(6))
        toggleBtn.minHeight = dp(40)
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

        searchRow = LinearLayout(this)
        searchRow.orientation = LinearLayout.HORIZONTAL
        searchRow.gravity = Gravity.CENTER_VERTICAL
        searchRow.setPadding(dp(12), dp(6), dp(12), dp(6))
        searchRow.visibility = View.GONE
        searchInput = android.widget.EditText(this)
        searchInput.hint = getString(com.moyue.comic.R.string.shelf_search_hint)
        searchInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sp(13f))
        searchInput.setTextColor(INK)
        searchInput.setHintTextColor(INK2)
        searchInput.isSingleLine = true
        searchInput.setBackgroundColor(CHIP)
        searchInput.setPadding(dp(10), dp(8), dp(10), dp(8))
        searchInput.minHeight = dp(40)
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim() ?: ""
                if (q != searchQuery) {
                    searchQuery = q
                    refreshFilteredView()
                }
            }
        })
        val clearBtn = mkText("✕", 13f, false, INK)
        clearBtn.gravity = Gravity.CENTER
        clearBtn.setPadding(dp(12), dp(8), dp(12), dp(8))
        clearBtn.minHeight = dp(40)
        clearBtn.setBackgroundColor(CHIP)
        clearBtn.setOnClickListener {
            searchInput.setText("")
            searchQuery = ""
            searchRow.visibility = View.GONE
            refreshFilteredView()
        }
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        searchRow.addView(clearBtn)
        root.addView(searchRow)

        val filterBar = LinearLayout(this)
        filterBar.orientation = LinearLayout.HORIZONTAL
        filterBar.gravity = Gravity.CENTER_VERTICAL
        filterBar.setPadding(dp(12), dp(6), dp(12), dp(4))
        val filters = listOf(
            Prefs.FILTER_ALL to com.moyue.comic.R.string.shelf_filter_all,
            Prefs.FILTER_READING to com.moyue.comic.R.string.shelf_filter_reading,
            Prefs.FILTER_UNREAD to com.moyue.comic.R.string.shelf_filter_unread,
            Prefs.FILTER_FINISHED to com.moyue.comic.R.string.shelf_filter_finished
        )
        for ((key, resId) in filters) {
            val chip = mkText(getString(resId), 12f, false, INK)
            chip.gravity = Gravity.CENTER
            chip.setPadding(dp(8), dp(5), dp(8), dp(5))
            chip.minHeight = dp(40)
            chip.setOnClickListener {
                if (Prefs.shelfFilter(this) != key) {
                    Prefs.setShelfFilter(this, key)
                    updateFilterBar()
                    refreshFilteredView()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.marginEnd = dp(4)
            filterBar.addView(chip, lp)
            filterChips[key] = chip
        }
        sortBtn = mkText("", 12f, false, INK)
        sortBtn.gravity = Gravity.CENTER
        sortBtn.setPadding(dp(10), dp(5), dp(10), dp(5))
        sortBtn.minHeight = dp(40)
        sortBtn.setBackgroundColor(CHIP)
        sortBtn.setOnClickListener {
            val next = if (Prefs.shelfSort(this) == Prefs.SORT_RECENT) Prefs.SORT_TITLE else Prefs.SORT_RECENT
            Prefs.setShelfSort(this, next)
            updateFilterBar()
            refreshFilteredView()
        }
        filterBar.addView(sortBtn)
        root.addView(filterBar)
        updateFilterBar()

        statusView = mkText("", 11f, false, INK2)
        statusView.setPadding(dp(16), dp(4), dp(16), dp(6))
        // 有隐藏/排除时这行本身就是「去设置」的入口，必须够 40dp 才点得中
        statusView.minHeight = dp(40)
        statusView.gravity = Gravity.CENTER_VERTICAL
        root.addView(statusView)

        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )

        // 冷启动/换目录后第一次扫描要几秒。旧版这段时间是一片纯白，看起来像卡死；
        // 用静态文字 + 灰底骨架卡占位，不动画（墨水屏上动画只会留下残影）。
        skeleton = buildSkeleton()
        skeleton.visibility = View.GONE
        content.addView(skeleton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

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

        adapter = ShelfAdapter(this, grid, { s -> openSeries(s) }, { s -> showMenu(s) })
        applyLayoutManager()
        recycler.adapter = adapter
        return root
    }

    /** 扫描中的占位：一行提示 + 三张灰底卡片（与网格同一套栅格，视觉上不跳） */
    private fun buildSkeleton(): LinearLayout {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(10), dp(16), dp(10))

        val tip = mkText(getString(com.moyue.comic.R.string.library_scanning), 13f, false, INK2)
        box.addView(tip)
        box.addView(mkSpace(10))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until 3) {
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(dp(6), dp(6), dp(6), dp(10))

            val plate = View(this)
            plate.setBackgroundColor(CHIP)
            card.addView(plate, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(140)
            ))

            val line = View(this)
            line.setBackgroundColor(CHIP)
            val lp = LinearLayout.LayoutParams(dp(40), dp(9))
            lp.topMargin = dp(8)
            card.addView(line, lp)

            row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        box.addView(row)
        return box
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

    /**
     * 载入书架。
     *
     * 扫描参数（根目录 / 拆分开关 / 阈值 / SAF 惰性）没变时**只刷进度**：
     * 从阅读器返回、从设置返回都会走 onResume，每次都重扫整个书库意味着每次翻完
     * 一本书回来都要等几秒白屏。参数变了（换了书库目录、改了拆分）才重扫。
     *
     * 冷启动（本进程第一次）先画上次的快照，再后台重扫，见 [loadCacheThenScan]。
     */
    private fun ensureLoaded() {
        val p = params()
        statusView.text = when {
            !p.saf -> p.rootPath
            p.lazyScan -> getString(com.moyue.comic.R.string.library_lazy_mode)
            else -> getString(com.moyue.comic.R.string.library_saf_mode)
        }

        if (scanned && p.sig == loadedSig) {
            // 内存快照：重排 + 重画进度，一次磁盘 IO 都不做
            adapter.grid = grid
            adapter.submit(applyShelf(snapshot))
            updateShelfSummary(p.rootPath, p.saf, p.lazyScan, p.excluded.size)
            return
        }
        if (!cacheTried) {
            cacheTried = true
            loadCacheThenScan(p)
            return
        }
        // 快照还在读时不要抢跑扫描
        if (cacheLoading) return
        scanNow(p)
    }

    /** 一次扫描的全部参数 + 快照签名，集中算，避免各处拼签名拼出分歧 */
    private data class LoadParams(
        val rootPath: String,
        val vOn: Boolean,
        val th: String,
        val saf: Boolean,
        val lazyScan: Boolean,
        val excluded: Set<String>,
        val sig: String
    )

    private fun params(): LoadParams {
        val rootPath = Prefs.libraryRoot(this)
        val vOn = Prefs.virtualSeries(this)
        val th = Prefs.threshold(this)
        val saf = SafScanner.isSafRoot(rootPath)
        val lazyScan = saf && Prefs.lazyImport(this)
        val excluded = Prefs.excludedKeysFor(this, rootPath)
        // 名单摘要进签名：排除/恢复后回到书架，sig 变化即触发重扫
        val sig = "$rootPath|$vOn|$th|$lazyScan|${ScanFilter.digest(excluded)}"
        return LoadParams(rootPath, vOn, th, saf, lazyScan, excluded, sig)
    }

    /**
     * 冷启动第一屏：先把上次扫描的快照画出来，再在后台重扫。
     *
     * - 签名不一致（换书库 / 改拆分 / 改排除名单）或快照损坏 → 直接真实扫描，不展示过期书架；
     * - SAF 惰性模式把快照里已索引的作品灌回 [SafIndexer]，重扫不会退回「待导入」占位卡；
     * - 重扫结果与快照一致时不重绘（见 [scanNow]），墨水屏不会白闪一次。
     */
    private fun loadCacheThenScan(p: LoadParams) {
        cacheLoading = true
        lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) {
                val list = ShelfCache.load(this@LibraryActivity, p.sig)
                if (list != null) {
                    SeriesRepo.putAll(list)
                    if (p.saf && p.lazyScan) {
                        list.filter { it.indexed && it.entries.isNotEmpty() }
                            .groupBy { it.packageId }
                            .values.forEach { SafIndexer.remember(it) }
                    }
                }
                list
            }
            cacheLoading = false
            if (isFinishing || isDestroyed) return@launch
            // 读快照期间参数被改了：以最新参数为准
            if (params().sig != p.sig) {
                ensureLoaded()
                return@launch
            }
            if (!cached.isNullOrEmpty() && adapter.itemCount == 0) {
                snapshot = cached
                adapter.grid = grid
                adapter.submit(applyShelf(cached))
                updateShelfSummary(p.rootPath, p.saf, p.lazyScan, p.excluded.size)
            }
            scanNow(p)
        }
    }

    private fun scanNow(p: LoadParams) {
        if (scanning) return
        scanning = true
        // 书架空着才铺骨架；已有内容时不要闪（墨水屏上一次白屏要好几秒才能刷回来）
        if (adapter.itemCount == 0) {
            skeleton.visibility = View.VISIBLE
            emptyView.visibility = View.GONE
        }

        scanJob?.cancel()
        scanJob = lifecycleScope.launch {
            val started = System.currentTimeMillis()
            val list = withContext(Dispatchers.IO) {
                if (p.saf) SafScanner.scan(this@LibraryActivity, p.rootPath, p.vOn, p.th, p.lazyScan, p.excluded)
                else ArchiveEngine.scan(File(p.rootPath), p.vOn, p.th, excluded = p.excluded)
            }
            scanning = false
            if (isFinishing || isDestroyed) return@launch
            skeleton.visibility = View.GONE
            // 与当前画面（内存快照 / 冷启动快照）一致就不重绘
            val changed = snapshot != list
            snapshot = list
            scanned = true
            loadedSig = p.sig
            val ms = (System.currentTimeMillis() - started).coerceAtMost(600_000)
            Analytics.log(
                this@LibraryActivity, "scan_finish",
                "n" to list.size, "ms" to ms,
                "mode" to (if (p.saf) (if (p.lazyScan) "saf_lazy" else "saf") else "file"),
                "ok" to list.isNotEmpty()
            )
            // 扫描期间名单/根被改过就再扫一次；没变则这里只刷计数与空态
            if (params().sig != p.sig) {
                ensureLoaded()
                return@launch
            }
            if (changed) adapter.submit(applyShelf(snapshot))
            updateShelfSummary(p.rootPath, p.saf, p.lazyScan, p.excluded.size)
            withContext(Dispatchers.IO) {
                ShelfCache.save(this@LibraryActivity, p.sig, snapshot)
            }
            consumePending()
        }
    }

    private fun countText(
        n: Int,
        rootPath: String,
        saf: Boolean,
        lazyScan: Boolean,
        hidden: Int,
        excluded: Int
    ): String {
        val base = when {
            saf && lazyScan -> getString(com.moyue.comic.R.string.library_lazy_count, n)
            saf -> getString(com.moyue.comic.R.string.library_saf_count, n)
            else -> getString(com.moyue.comic.R.string.library_file_count, rootPath, n)
        }
        val parts = ArrayList<String>(2)
        if (hidden > 0) parts.add(getString(com.moyue.comic.R.string.library_count_hidden, hidden))
        if (excluded > 0) parts.add(getString(com.moyue.comic.R.string.library_count_excluded, excluded))
        return if (parts.isEmpty()) base else base + " · " + parts.joinToString(" · ")
    }

    /**
     * 「从书架移除」的包数。
     *
     * 有扫描结果时按 `packageId` 与结果求交集去重（同一包拆出的多本只算一部）；
     * 书库为空时退回名单大小，避免「全部被隐藏」时显示 0。
     */
    private fun hiddenPackageCount(): Int {
        val hidden = Prefs.hidden(this)
        if (hidden.isEmpty()) return 0
        if (snapshot.isEmpty()) return hidden.size
        return snapshot.asSequence()
            .map { it.packageId }
            .filter { it in hidden }
            .distinct()
            .count()
    }

    private fun updateShelfSummary(
        rootPath: String,
        saf: Boolean,
        lazyScan: Boolean,
        excludedCount: Int
    ) {
        val n = adapter.itemCount
        val hidden = hiddenPackageCount()
        statusView.text = countText(n, rootPath, saf, lazyScan, hidden, excludedCount)
        val filtered = hidden > 0 || excludedCount > 0
        val openSettings = { _: View ->
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        statusView.setOnClickListener(if (filtered) openSettings else null)

        if (n == 0) {
            emptyView.visibility = View.VISIBLE
            val filtering = searchQuery.isNotEmpty() || Prefs.shelfFilter(this) != Prefs.FILTER_ALL
            emptyView.text = when {
                filtering && snapshot.isNotEmpty() -> getString(com.moyue.comic.R.string.shelf_filter_empty)
                filtered -> getString(
                    com.moyue.comic.R.string.library_empty_filtered, hidden, excludedCount
                )
                else -> getString(com.moyue.comic.R.string.library_empty)
            }
            emptyView.setOnClickListener(if (!filtering && filtered) openSettings else null)
        } else {
            emptyView.visibility = View.GONE
            emptyView.setOnClickListener(null)
        }
    }

    private fun updateFilterBar() {
        val cur = Prefs.shelfFilter(this)
        for ((key, chip) in filterChips) {
            val on = key == cur
            chip.setBackgroundColor(if (on) INK else CHIP)
            chip.setTextColor(if (on) PAPER else INK)
        }
        val recent = Prefs.shelfSort(this) == Prefs.SORT_RECENT
        sortBtn.text = getString(
            if (recent) com.moyue.comic.R.string.shelf_sort_recent
            else com.moyue.comic.R.string.shelf_sort_title
        )
    }

    private fun refreshFilteredView() {
        val p = params()
        adapter.grid = grid
        adapter.submit(applyShelf(snapshot))
        updateShelfSummary(p.rootPath, p.saf, p.lazyScan, p.excluded.size)
    }

    /** 网格里点了一张还没导入的占位卡：回到书架把这一包按需导入 */
    private fun consumePending() {
        val pkg = intent.getStringExtra("pendingPackage") ?: return
        intent.removeExtra("pendingPackage")
        val card = adapter.items.firstOrNull { it.packagePath == pkg } ?: return
        openSeries(card)
    }

    /** 过滤掉隐藏包、按搜索词与阅读状态筛选，置顶排最前，其余按名称或最近阅读排序 */
    private fun applyShelf(list: List<VirtualSeries>): List<VirtualSeries> =
        ShelfFilterSort.apply(
            list = list,
            hidden = Prefs.hidden(this),
            pinned = Prefs.pinned(this),
            filter = Prefs.shelfFilter(this),
            sort = Prefs.shelfSort(this),
            query = searchQuery,
            progressLookup = { ProgressStore.getWork(this, it.packageId, it.seriesId) }
        )

    /**
     * 点卡片。与浏览页同一套规则（见 [ArchiveRouter]）：
     *  - 单本 → 直接进阅读器，接着上次那页；
     *  - 多作品 → 进封面网格，让用户挑；
     *  - 占位卡（SAF 惰性模式还没导入）→ 先按需导入这一包，再走上面同一套规则。
     */
    private fun openSeries(s: VirtualSeries) {
        if (s.indexed) {
            // 一个包拆成多本时，书架上是多张卡；点哪张都先进网格，一屏看清同包都有什么
            if (s.workCount > 1) {
                startActivity(
                    Intent(this, WorksGridActivity::class.java)
                        .putExtra("packagePath", s.packagePath)
                        .putExtra("sourceType", s.sourceType)
                )
                return
            }
            startActivity(ArchiveRouter.readIntent(this, s, ArchiveRouter.startIndexOf(this, s)))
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
                    ArchiveRouter.errorIntent(
                        this, err ?: "DAMAGED", s.packagePath, s.sourceType
                    )
                )
                return@index
            }
            analyticsLogImport(list, ms)
            // 快照也要跟着换，否则从阅读器回来又把占位卡画回去
            snapshot = snapshot.filter { it.packageId != s.packageId } + list
            ensureLoaded()
            emptyView.visibility = View.GONE
            val single = ArchiveEngine.directReadTarget(list)
            if (single != null) {
                startActivity(ArchiveRouter.readIntent(this, single, ArchiveRouter.startIndexOf(this, single)))
            } else {
                startActivity(
                    Intent(this, WorksGridActivity::class.java)
                        .putExtra("packagePath", s.packagePath)
                        .putExtra("sourceType", s.sourceType)
                )
            }
        }
    }

    private fun analyticsLogImport(list: List<VirtualSeries>, ms: Long) {
        Analytics.log(
            this, "saf_lazy_import",
            "n" to list.size, "fmt" to list.first().format, "ms" to ms, "ok" to true
        )
    }

    /**
     * 长按卡片的菜单。
     *
     * 两个删除入口语义不同，文案必须能区分：
     *  - 「从书架移除」只隐藏记录，**不动磁盘文件**，从浏览页再点一次那个包即可恢复；
     *  - 「删除文件」真删磁盘，二次确认后清掉进度/书签/裁边/封面，不可恢复。
     */
    private fun showMenu(s: VirtualSeries) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        if (s.indexed) {
            val p = ProgressStore.getWork(this, s.packageId, s.seriesId)
            val hasProgress = p != null && p.hasProgress
            labels.add(getString(
                if (hasProgress) com.moyue.comic.R.string.shelf_menu_continue
                else com.moyue.comic.R.string.shelf_menu_start
            ))
            actions.add {
                startActivity(ArchiveRouter.readIntent(this, s, ArchiveRouter.startIndexOf(this, s)))
            }
            if (hasProgress) {
                labels.add(getString(com.moyue.comic.R.string.shelf_menu_restart))
                actions.add {
                    startActivity(ArchiveRouter.readIntent(this, s, 0))
                }
                labels.add(getString(com.moyue.comic.R.string.shelf_menu_reset))
                actions.add {
                    ProgressStore.clearWork(this, s.packageId, s.seriesId, true)
                    adapter.notifyDataSetChanged()
                    statusView.text = getString(com.moyue.comic.R.string.shelf_reset_done)
                }
            }
            labels.add(getString(com.moyue.comic.R.string.shelf_menu_detail))
            actions.add {
                SeriesRepo.put(s)
                startActivity(Intent(this, SeriesActivity::class.java).putExtra("seriesId", s.seriesId))
            }
        } else {
            labels.add(getString(com.moyue.comic.R.string.shelf_menu_import))
            actions.add { openSeries(s) }
        }

        val pinned = Prefs.isPinned(this, s.packageId, s.seriesId)
        labels.add(getString(
            if (pinned) com.moyue.comic.R.string.shelf_menu_unpin
            else com.moyue.comic.R.string.shelf_menu_pin
        ))
        actions.add {
            val now = Prefs.togglePinned(this, s.packageId, s.seriesId)
            adapter.submit(applyShelf(snapshot))
            statusView.text = getString(
                if (now) com.moyue.comic.R.string.shelf_pinned_on
                else com.moyue.comic.R.string.shelf_pinned_off
            )
        }

        labels.add(getString(com.moyue.comic.R.string.shelf_menu_delete))
        actions.add { confirmDelete(s) }

        labels.add(getString(com.moyue.comic.R.string.shelf_menu_remove))
        actions.add { confirmRemove(s) }

        showMoyueDialog(
            title = displaySeriesTitle(s.title),
            items = labels.zip(actions),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    /**
     * 真删除磁盘文件（二次确认）。
     *
     * 粒度是**整个物理包**：一个压缩包拆出的多部作品共用同一个文件，删一个必须一起删，
     * 否则用户会以为只删了一部、结果其余几部也打不开。确认文案里明确写出这一点。
     */
    private fun confirmDelete(s: VirtualSeries) {
        val works = maxOf(s.workCount, snapshot.count { it.packageId == s.packageId })
        val name = packageFileName(s)
        val msg = if (works > 1)
            getString(com.moyue.comic.R.string.shelf_delete_msg_multi, name, works)
        else
            getString(com.moyue.comic.R.string.shelf_delete_msg, name)
        showMoyueDialog(
            title = getString(com.moyue.comic.R.string.shelf_delete_title),
            body = mkText(msg, 14f, false, INK),
            actions = listOf(
                getString(com.moyue.comic.R.string.shelf_delete_confirm) to { runDelete(s) }
            ),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    /** 确认框里给人看的文件名：SAF 用文档显示名，普通路径取末段 */
    private fun packageFileName(s: VirtualSeries): String {
        if (s.isSaf) {
            val n = SafScanner.displayName(this, s.packagePath)
            if (!n.isNullOrBlank()) return n
        }
        val raw = s.packagePath.substringAfterLast('/')
        return if (raw.isBlank()) displaySeriesTitle(s.title) else raw
    }

    private fun runDelete(s: VirtualSeries) {
        val pkg = s.packageId
        val siblings = snapshot.filter { it.packageId == pkg }
        statusView.text = getString(com.moyue.comic.R.string.shelf_delete_working)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val r = if (s.isSaf) {
                    SafScanner.deleteDocument(this@LibraryActivity, s.packagePath)
                } else {
                    val f = File(s.packagePath)
                    val targets = if (s.format == "rar") RarVolumes.volumesOf(f) else listOf(f)
                    var anyNoPerm = false
                    var anyFailed = false
                    for (t in targets) {
                        if (!t.exists()) continue
                        if (!t.delete()) {
                            if (!t.canWrite()) anyNoPerm = true else anyFailed = true
                        }
                    }
                    when {
                        anyNoPerm -> DeleteResult.NO_PERMISSION
                        anyFailed -> DeleteResult.FAILED
                        else -> DeleteResult.OK
                    }
                }
                if (r == DeleteResult.OK) purgePackage(pkg, siblings)
                r
            }
            if (isFinishing || isDestroyed) return@launch

            when (result) {
                DeleteResult.OK -> {
                    val p = params()
                    // 先从画面和快照里摘掉，再重扫；重扫结果相同就不会再重绘
                    snapshot = snapshot.filterNot { it.packageId == pkg }
                    scanned = false
                    loadedSig = ""
                    adapter.grid = grid
                    adapter.submit(applyShelf(snapshot))
                    updateShelfSummary(p.rootPath, p.saf, p.lazyScan, p.excluded.size)
                    withContext(Dispatchers.IO) {
                        ShelfCache.save(this@LibraryActivity, p.sig, snapshot)
                    }
                    Toast.makeText(
                        this@LibraryActivity, com.moyue.comic.R.string.shelf_delete_done,
                        Toast.LENGTH_SHORT
                    ).show()
                    Analytics.log(this@LibraryActivity, "shelf_delete", "fmt" to s.format, "ok" to true)
                    ensureLoaded()
                }
                DeleteResult.NO_PERMISSION -> {
                    // SAF 老授权只有读权限；普通目录则是系统没给写权限
                    statusView.text = getString(com.moyue.comic.R.string.shelf_delete_no_permission)
                    Toast.makeText(
                        this@LibraryActivity, com.moyue.comic.R.string.shelf_delete_no_permission,
                        Toast.LENGTH_LONG
                    ).show()
                    Analytics.log(
                        this@LibraryActivity, "shelf_delete",
                        "fmt" to s.format, "ok" to false, "why" to "perm"
                    )
                }
                DeleteResult.FAILED -> {
                    statusView.text = getString(com.moyue.comic.R.string.shelf_delete_failed)
                    Toast.makeText(
                        this@LibraryActivity, com.moyue.comic.R.string.shelf_delete_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                    Analytics.log(
                        this@LibraryActivity, "shelf_delete",
                        "fmt" to s.format, "ok" to false, "why" to "failed"
                    )
                }
            }
        }
    }

    /** 文件已删：把只属于这个包的记录全部清掉，不留「打了不开」的脏数据 */
    private fun purgePackage(pkg: String, siblings: List<VirtualSeries>) {
        ProgressStore.clearPackage(this, pkg, sync = true)
        BookmarkStore.clearPackage(this, pkg)
        CropStore.clearPackage(this, pkg)
        Prefs.forgetPackage(this, pkg)
        siblings.forEach { CoverLoader.remove(this, it.seriesId) }
        SafIndexer.forget(pkg)
        SeriesRepo.removePackage(pkg)
    }

    private fun confirmRemove(s: VirtualSeries) {
        showMoyueDialog(
            title = getString(com.moyue.comic.R.string.shelf_remove_title),
            body = mkText(
                getString(com.moyue.comic.R.string.shelf_remove_msg, displaySeriesTitle(s.title)),
                14f, false, INK
            ),
            actions = listOf(
                getString(com.moyue.comic.R.string.shelf_menu_remove) to {
                    Prefs.hide(this, s.packageId)
                    // 快照保留原始扫描结果：计数要按 hidden ∩ 结果求交集，
                    // 这里直接删掉会让「已隐藏 N 部」归零。
                    ensureLoaded()
                    Toast.makeText(this, com.moyue.comic.R.string.shelf_remove_done, Toast.LENGTH_SHORT).show()
                    Analytics.log(this, "shelf_remove", "fmt" to s.format)
                }
            ),
            cancel = getString(com.moyue.comic.R.string.cancel)
        )
    }

    private class ShelfAdapter(
        val ctx: Context,
        var grid: Boolean,
        val onClick: (VirtualSeries) -> Unit,
        val onLongClick: (VirtualSeries) -> Unit
    ) : RecyclerView.Adapter<ShelfAdapter.VH>() {

        var items: List<VirtualSeries> = emptyList()

        fun submit(l: List<VirtualSeries>) {
            items = l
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

            // 网格副标题 11sp → 12sp：书架是全局最常看的一屏，11sp 在 212PPI
            // 上只有约 15px 高，「12 页 · 58%」这种数字容易被墨水屏吃掉笔画。
            // 加 ellipsize END，长副标题省略在末尾而不是硬切半个字。
            val sub = ctx.mkText("", 12f, false, INK2)
            sub.setPadding(ctx.dp(2), ctx.dp(5), ctx.dp(2), 0)
            sub.maxLines = 1
            sub.ellipsize = TextUtils.TruncateAt.END
            root.addView(sub)
            return VH(root, cover, sub, null)
        }

        private fun createList(): VH {
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            root.setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            // 同 BrowseActivity：RecyclerView item 默认 WRAP_CONTENT，行根必须占满
            // 整行宽度，否则点击热区只有文字那么宽，右侧一大片点了没反应。
            root.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )

            val cover = CoverView(ctx)
            root.addView(cover, LinearLayout.LayoutParams(ctx.dp(56), ctx.dp(76)))

            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.setPadding(ctx.dp(12), 0, 0, 0)

            val title = ctx.mkText("", 15f, true, INK)
            title.maxLines = 1
            title.ellipsize = TextUtils.TruncateAt.END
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
            val pinned = Prefs.isPinned(ctx, s.packageId, s.seriesId)
            holder.cover.tag = s.seriesId
            holder.cover.title = shownTitle
            holder.cover.badge = when {
                pinned && s.workCount > 1 ->
                    ctx.getString(com.moyue.comic.R.string.shelf_pinned_badge) + " · " +
                        ctx.getString(com.moyue.comic.R.string.badge_same_package)
                pinned -> ctx.getString(com.moyue.comic.R.string.shelf_pinned_badge)
                s.workCount > 1 -> ctx.getString(com.moyue.comic.R.string.badge_same_package)
                else -> ""
            }
            holder.titleView?.text = shownTitle
            // 长按 = 菜单（继续/从头/重置/详情/置顶/删除记录）
            holder.root.setOnLongClickListener {
                onLongClick(s)
                true
            }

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

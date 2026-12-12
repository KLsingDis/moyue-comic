package com.moyue.comic

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.PixelMath
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.UiScale
import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import com.moyue.comic.ui.BrowseActivity
import com.moyue.comic.ui.ErrorActivity
import com.moyue.comic.ui.LibraryActivity
import com.moyue.comic.ui.PermissionGuideActivity
import com.moyue.comic.ui.ReaderActivity
import com.moyue.comic.ui.SeriesActivity
import com.moyue.comic.ui.SettingsActivity
import com.moyue.comic.ui.WorksGridActivity
import com.moyue.comic.ui.dp
import org.junit.After
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 1.5.0 全站 UI 适配门禁（真机进程内判定，不用 `uiautomator dump`）。
 *
 * 为什么不用 dump：EPD106A 上 `uiautomator dump` 报的窗口是 `[0,0][758,960]`，
 * 底部 64px 的导航栏区域在 dump 里根本不存在——「快捷栏第二行贴底被裁」这类
 * 问题会被它判成通过。这里直接遍历 `decorView`，坐标就是真实像素。
 *
 * 覆盖 3 档缩放（100 / 130 / 150）× 2 种语言（中文 / 日文）× 2 组页面：
 *  - 页面组：书架 / 浏览 / 设置 / 作品详情 / 包内网格 / 错误页 / 权限引导 / 阅读器，
 *    每张截一张图（`<档位>_<语言>_<页面>.png`，共 3×2×8=48 张）；
 *  - 浮层组：本书裁边 / 跳页 / 动作菜单 / 页码九宫格 / 手动裁剪 / 快捷栏。
 *
 * 四条判据（对应任务单 A4）：
 *  1. 可见 View 的 right / bottom 不越出父容器（滚动容器只放宽它的滚动轴）；
 *  2. 可点击的 TextView 没有被省略（`getEllipsisCount(0) == 0`）；
 *  3. TextView 的文字排版高度不超过 View 自身高度（不裁文字）；
 *  4. 可点击且可见的 View 高度不小于 40dp（墨水屏手指命中区）。
 *
 * 截图走 `UiAutomation.takeScreenshot()` 写到 `/sdcard/moyue-fit/`，
 * 由 `scripts/dev/ui-fit-gate.ps1` 用 `adb pull` 收走后按 8KB 下限校验。
 */
@RunWith(AndroidJUnit4::class)
class UiFitTest {

    private val ctx: Context by lazy { ApplicationProvider.getApplicationContext() }
    private lateinit var libDir: File
    private lateinit var cbz: File
    private lateinit var seriesId: String
    private lateinit var outDir: File

    /**
     * 实验条件（存储权限 / 合成样张 / 书架目录）只在第一次用到时准备一次。
     *
     * 这里**故意不放在 `@Before`**：EPD106A 的厂商清理器在「进程已经起来、但还没有
     * 任何可见窗口」的一两秒里会直接 kill（logcat: `BEGIN_MOGU_KILL_APP kill
     * com.moyue.comic.debug`，紧跟着 `Crash of app ... running instrumentation`）。
     * 合成样张要现画三页 758×1024 的网点图再压包，正好占掉这段时间。
     * 所以每个用例先 `configure()` + 起锚点活动把窗口顶上去，再回来干重活。
     */
    private var prepared = false

    private fun prepare() {
        if (prepared) return
        prepared = true

        // 书架要能直接扫目录，必须先拿到存储权限，否则会被权限引导页挡住
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ 存储权限改成「所有文件访问」，运行时权限授了也没用，
            // 直接走 shell 的 appops 开关（adb 级权限，仪器测试拿得到）
            runCatching { shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow") }
            // 老系统 / 定制 ROM 没有这个 op，退回下面的运行时权限分支
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            for (p in listOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )) {
                grantOrFail(p)
            }
        }

        // 墨水屏是 Android 8.1：`grantRuntimePermission` 在部分 ROM 上不生效，
        // 目录建不出来时截图会一路 FileNotFoundException。先用 shell 建好（uid 2000），
        // 再让 mkdirs 兜底；两者都失败就直接报清楚，别等到第 8 页才炸。
        outDir = File(Environment.getExternalStorageDirectory(), "moyue-fit")
        runCatching { shell("mkdir -p ${outDir.absolutePath}") }
        outDir.mkdirs()
        if (!outDir.isDirectory || !outDir.canWrite()) {
            throw AssertionError(
                "截图目录不可写：${outDir.absolutePath}（外部存储权限没到手，先执行 " +
                    "adb shell pm grant ${ctx.packageName} android.permission.WRITE_EXTERNAL_STORAGE）"
            )
        }

        // 固定实验条件：普通目录 + 不解包内虚拟系列 + 列表模式 + 整页阅读
        Prefs.setSafTreeUri(ctx, "")
        Prefs.setVirtualSeries(ctx, false)
        Prefs.setGridMode(ctx, false)
        Prefs.setShelfFilter(ctx, Prefs.FILTER_ALL)
        Prefs.setFitMode(ctx, Prefs.FIT_PAGE)
        Prefs.setCropLevel(ctx, PixelMath.CropLevel.OFF)
        File(ctx.filesDir, "shelf_snapshot").delete()

        libDir = File(ctx.filesDir, "fit-lib").apply { mkdirs() }
        libDir.listFiles()?.forEach { it.delete() }
        cbz = File(libDir, "fit sweep.cbz")
        val entries = buildArchive(cbz)
        seriesId = "fit-sweep"
        SeriesRepo.put(
            VirtualSeries(
                seriesId = seriesId,
                title = "Fit Sweep",
                packagePath = cbz.absolutePath,
                packageId = ArchiveEngine.packageId(cbz),
                innerRoot = "",
                splitMode = SplitMode.P3,
                splitReason = "test",
                workCount = 1,
                entries = entries,
                coverEntryPath = entries.firstOrNull()?.path,
                format = "zip"
            )
        )
        Prefs.setLibraryRoot(ctx, libDir.absolutePath)
    }

    @After
    fun tearDown() {
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
        Prefs.setUiScalePct(ctx, 0)
        UiScale.invalidate()
        SeriesRepo.clear()
        if (::libDir.isInitialized) libDir.deleteRecursively()
    }

    // ------------------------------------------------------------ 页面组 6 例

    @Test
    fun pagesAt100Zh() = pageGroup(100, "zh")

    @Test
    fun pagesAt100Ja() = pageGroup(100, "ja")

    @Test
    fun pagesAt130Zh() = pageGroup(130, "zh")

    @Test
    fun pagesAt130Ja() = pageGroup(130, "ja")

    @Test
    fun pagesAt150Zh() = pageGroup(150, "zh")

    @Test
    fun pagesAt150Ja() = pageGroup(150, "ja")

    // ------------------------------------------------------------ 浮层组 6 例

    @Test
    fun overlaysAt100Zh() = overlayGroup(100, "zh")

    @Test
    fun overlaysAt100Ja() = overlayGroup(100, "ja")

    @Test
    fun overlaysAt130Zh() = overlayGroup(130, "zh")

    @Test
    fun overlaysAt130Ja() = overlayGroup(130, "ja")

    @Test
    fun overlaysAt150Zh() = overlayGroup(150, "zh")

    @Test
    fun overlaysAt150Ja() = overlayGroup(150, "ja")

    // ------------------------------------------------------------------ 分组

    private fun pageGroup(pct: Int, lang: String) {
        configure(pct, lang)
        val problems = ArrayList<String>()

        // 墨水屏（EPD106A）的厂商清理器会在「应用没有前台 Activity」时立刻 freeze 并
        // kill 整个进程（logcat: `remove TOP_APP -> com.moyue.comic.debug` 之后
        // `BEGIN_MOGU_KILL_APP`）。`ActivityScenario.close()` 会启动 test APK 自己的
        // `InstrumentationActivityInvoker$EmptyActivity`——那是一个独立进程的界面，
        // 会把我们的任务整个顶到后台，于是每组跑到一半就被杀（表现为
        // `shortMsg=Process crashed`）。
        //
        // 所以这里不用 ActivityScenario：直接 `startActivitySync` + 主线程 `finish()`，
        // 活动都落在本应用同一个任务里，再常驻一个 PermissionGuideActivity 当锚点，
        // 整组期间应用始终有前台界面。
        //
        // 锚点**不能**和自己的被测页面用同一个活动类：这台机器的
        // ActivityManager 在「同任务里已经有一个同类实例、再来一次 NEW_TASK 启动」时
        // 会卡死在 `START u0 ... PermissionGuideActivity` 之后（实测整整 45s 没有任何
        // 生命周期回调，直到 `startActivitySync` 超时；6 个页面组 6 次全中）。
        // 所以锚点直接兼职当 permission 页：先测它，再往它上面叠其余 7 页，
        // 重活（合成样张）排在它后面，别拖慢冷启动。
        val anchor = openAnchor()
        try {
            prepare()
            problems += measure(anchor, "permission", pct, lang, 600) { true }

            problems += shoot<LibraryActivity>(
                Intent(ctx, LibraryActivity::class.java), "library", pct, lang, 1200
            ) { hasLoadedList(it) }

            problems += shoot<BrowseActivity>(
                Intent(ctx, BrowseActivity::class.java), "browse", pct, lang, 800
            ) { hasLoadedList(it) }

            problems += shoot<SettingsActivity>(
                Intent(ctx, SettingsActivity::class.java), "settings", pct, lang, 800
            ) { true }

            problems += shoot<SeriesActivity>(
                Intent(ctx, SeriesActivity::class.java).putExtra("seriesId", seriesId),
                "series", pct, lang, 1000
            ) { true }

            problems += shoot<WorksGridActivity>(
                Intent(ctx, WorksGridActivity::class.java)
                    .putExtra("packagePath", cbz.absolutePath),
                "worksgrid", pct, lang, 1000
            ) { hasLoadedList(it) }

            problems += shoot<ErrorActivity>(
                Intent(ctx, ErrorActivity::class.java).putExtra("kind", "DAMAGED"),
                "error", pct, lang, 600
            ) { true }

            problems += shoot<ReaderActivity>(
                Intent(ctx, ReaderActivity::class.java)
                    .putExtra("seriesId", seriesId)
                    .putExtra("startIndex", 0),
                "reader", pct, lang, 900
            ) { pageLoaded(it) }
        } finally {
            runCatching { finish(anchor) }
        }

        if (problems.isNotEmpty()) failWith("页面组", pct, lang, problems)
    }

    private fun overlayGroup(pct: Int, lang: String) {
        configure(pct, lang)
        val problems = ArrayList<String>()
        val anchor = openAnchor()
        try {
            prepare()
            for (name in listOf("crop", "jump", "menu", "grid", "manual", "toolbar")) {
                problems += checkOverlay(pct, lang, name)
            }
        } finally {
            runCatching { finish(anchor) }
        }
        if (problems.isNotEmpty()) failWith("浮层组", pct, lang, problems)
    }

    private fun checkOverlay(pct: Int, lang: String, name: String): List<String> {
        val intent = Intent(ctx, ReaderActivity::class.java)
            .putExtra("seriesId", seriesId)
            .putExtra("startIndex", 0)
        val problems = ArrayList<String>()
        val act = open<ReaderActivity>(intent)
        try {
            waitFor("阅读器未完成加载（浮层 $name）") { onMain { pageLoaded(act) } }

            val localeProblem = onMain {
                val actual = act.resources.configuration.locales[0].language
                if (actual != lang) {
                    "语言未生效：期望 $lang，实际 $actual（AppCompat 语言切换失败会让本轮判据失去意义）"
                } else {
                    null
                }
            }
            if (localeProblem != null) problems += localeProblem

            val dialog = onMain { act.fitOpenOverlay(name) }
            Thread.sleep(1400)
            ins.waitForIdleSync()

            onMainVoid {
                val target = dialog?.window?.decorView ?: act.window.decorView
                val local = ArrayList<String>()
                walk(target, null, act, "overlay:$name", local)
                if (dialog != null) {
                    val loc = IntArray(2)
                    dialog.window!!.decorView.getLocationOnScreen(loc)
                    // 墨水屏（EPD106A / 758x1024）上 displayMetrics.heightPixels 只有 960：
                    // 厂商把底部 64px 导航条从「可用区」里扣掉了，而对话框窗口铺的是整块
                    // 1024 的面板。拿 960 当边界会把全屏浮层误判成越界，所以必须用
                    // getRealSize()（真实面板尺寸）做判据。
                    val real = Point()
                    @Suppress("DEPRECATION")
                    act.windowManager.defaultDisplay.getRealSize(real)
                    val bottom = loc[1] + dialog.window!!.decorView.height
                    if (loc[1] < 0 || bottom > real.y + 1) {
                        local.add(
                            "对话框超出屏幕：top=${loc[1]} bottom=$bottom 屏幕高=${real.y}"
                        )
                    }
                }
                problems += local
            }
        } finally {
            finish(act)
        }
        if (problems.isNotEmpty()) {
            shot("overlay_${name}", pct, lang, subdir = "diag")
        }
        return problems
    }

    // ------------------------------------------------------------ 断言主体

    private fun <A : Activity> shoot(
        intent: Intent,
        screen: String,
        pct: Int,
        lang: String,
        settleMs: Long,
        ready: (Activity) -> Boolean
    ): List<String> {
        val act = open<A>(intent)
        try {
            return measure(act, screen, pct, lang, settleMs, ready)
        } finally {
            finish(act)
        }
    }

    /** 对已经在前台的活动做断言并截图（锚点复用同一条链路）。 */
    private fun measure(
        act: Activity,
        screen: String,
        pct: Int,
        lang: String,
        settleMs: Long,
        ready: (Activity) -> Boolean
    ): List<String> {
        val problems = ArrayList<String>()
        waitFor("$screen 未完成布局") {
            val d = onMain { act.window.decorView }
            d.width > 0 && d.height > 0 && onMain { ready(act) }
        }
        Thread.sleep(settleMs)
        ins.waitForIdleSync()

        val localeProblem = onMain {
            val actual = act.resources.configuration.locales[0].language
            if (actual != lang) {
                "语言未生效：期望 $lang，实际 $actual（AppCompat 语言切换失败会让本轮判据失去意义）"
            } else {
                null
            }
        }
        if (localeProblem != null) problems += "$screen: $localeProblem"

        onMainVoid {
            val local = ArrayList<String>()
            walk(act.window.decorView, null, act, screen, local)
            problems += local.map { "$screen: $it" }
        }
        if (problems.isNotEmpty()) {
            shot(screen, pct, lang, subdir = "diag")
        } else {
            shot(screen, pct, lang)
        }
        return problems
    }

    private fun failWith(where: String, pct: Int, lang: String, problems: List<String>) {
        val head = "${pct}% / $lang 的 $where 有 ${problems.size} 处适配问题："
        fail(head + "\n" + problems.joinToString("\n"))
    }

    /** 递归遍历：几何越界 / 文字省略 / 文字被裁 / 点击区过小。 */
    private fun walk(
        v: View,
        parent: ViewGroup?,
        act: Activity,
        path: String,
        out: MutableList<String>
    ) {
        if (v.visibility != View.VISIBLE) return
        if (v.width <= 0 || v.height <= 0) return
        val here = "$path/${brief(v)}"

        if (parent != null && parent.width > 0 && parent.height > 0) {
            val axis = scrollAxis(parent)
            val overflowW = v.right > parent.width + 1
            val overflowH = v.bottom > parent.height + 1
            if (overflowW && axis != AXIS_H && axis != AXIS_BOTH) {
                out.add("$here 右侧越界：right=${v.right} > ${parent.javaClass.simpleName}.width=${parent.width}")
            }
            if (overflowH && axis != AXIS_V && axis != AXIS_BOTH) {
                out.add("$here 底部越界：bottom=${v.bottom} > ${parent.javaClass.simpleName}.height=${parent.height}")
            }
        }

        if (v is TextView) {
            val lay = v.layout
            if (lay != null && lay.lineCount > 0) {
                if (v.isClickable && lay.getEllipsisCount(0) > 0) {
                    out.add("$here 可点击文字被省略：「${v.text.toString().take(18)}」")
                }
                if (lay.height > v.height + 1) {
                    out.add("$here 文字被纵向裁掉：layout.height=${lay.height} > height=${v.height}")
                }
            }
        }

        // 40dp 命中区（墨水屏手指按压面积大，小于这个值实机上很难点中）
        if (v.isClickable && v.isShown) {
            val minTap = act.dp(40)
            if (v.height < minTap - 1) {
                out.add("$here 点击区过小：height=${v.height}px < ${minTap}px(40dp)")
            }
        }

        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val child = v.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                walk(child, v, act, here, out)
            }
        }
    }

    private fun brief(v: View): String {
        val name = v.javaClass.simpleName
        if (v is TextView) {
            val t = v.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            if (t.isNotEmpty()) return "$name(\"${t.take(16)}\")"
        }
        return name
    }

    // 滚动容器只放宽自己的滚动轴：ScrollView 里子项可以更高，但不该更宽
    private val AXIS_NONE = 0
    private val AXIS_V = 1
    private val AXIS_H = 2
    private val AXIS_BOTH = 3

    private fun scrollAxis(v: View): Int {
        var c: Class<*>? = v.javaClass
        while (c != null) {
            when (c.simpleName) {
                "ScrollView", "NestedScrollView" -> return AXIS_V
                "HorizontalScrollView" -> return AXIS_H
                "RecyclerView", "ListView", "GridView", "ViewPager", "ViewPager2" -> return AXIS_BOTH
            }
            c = c.superclass
        }
        return AXIS_NONE
    }

    // ------------------------------------------------------------------ 环境

    private val ins get() = InstrumentationRegistry.getInstrumentation()

    /**
     * 跑一条 shell 命令并**读到 EOF**。
     *
     * 这里必须把输出读干净：只 `close()` 会提前关掉管道，子进程吃到 SIGPIPE，
     * `pm grant` 半路被杀——权限看起来「执行过」，实际没授上，`canWrite()` 仍然 false。
     * 2026-12-12 的首轮真机门禁就是栽在这个 12 例全红上。
     */
    private fun shell(cmd: String): String {
        val pfd = ins.uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
    }

    /** 授运行时权限：shell `pm grant` 优先，`UiAutomation` 兜底，最后校验真实生效。 */
    private fun grantOrFail(perm: String) {
        val pkg = ctx.packageName
        if (ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return
        val out = runCatching { shell("pm grant $pkg $perm") }.getOrDefault("")
        if (ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            runCatching { ins.uiAutomation.grantRuntimePermission(pkg, perm) }
        }
        if (ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            throw AssertionError(
                "无法授予 $perm（pm grant 输出：${out.trim()}）。" +
                    "先执行 adb shell pm grant $pkg $perm 再跑门禁。"
            )
        }
    }

    /**
     * 启动活动并等到窗口测量完成。
     *
     * 不用 `ActivityScenario`：它关闭活动时会在 test APK 里拉起
     * `InstrumentationActivityInvoker$EmptyActivity`（独立进程），我们的任务被顶到
     * 后台，墨水屏的厂商清理器随即 freeze + kill 整个进程。`startActivitySync`
     * 走的是本应用自己的任务栈，活动之间只换栈顶，锚点始终在下面。
     */
    private fun <A : Activity> open(intent: Intent): A {
        @Suppress("UNCHECKED_CAST")
        val act = ins.startActivitySync(intent) as A
        waitFor("${act.javaClass.simpleName} 未拿到窗口") {
            onMain {
                val d = act.window?.decorView
                d != null && d.width > 0 && d.height > 0
            }
        }
        ins.waitForIdleSync()
        return act
    }

    private fun openAnchor(): Activity = open(Intent(ctx, PermissionGuideActivity::class.java))

    private fun finish(act: Activity) {
        onMainVoid { if (!act.isFinishing) act.finish() }
        // 让锚点回到前台再继续，别给系统留「没有前台 Activity」的空档
        ins.waitForIdleSync()
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        var failure: Throwable? = null
        ins.runOnMainSync {
            try {
                result = block()
            } catch (t: Throwable) {
                failure = t
            }
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun onMainVoid(block: () -> Unit) {
        onMain { block() }
    }

    private fun configure(pct: Int, lang: String) {
        Prefs.setUiScalePct(ctx, pct)
        UiScale.invalidate()
        val tag = if (lang == "ja") "ja" else "zh-CN"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        UiScale.invalidate()
    }

    private fun hasLoadedList(act: Activity): Boolean {
        var found = false
        fun scan(v: View) {
            if (found) return
            if (v is androidx.recyclerview.widget.RecyclerView) {
                if (v.childCount > 0) found = true
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) scan(v.getChildAt(i))
            }
        }
        scan(act.window.decorView)
        return found
    }

    private fun pageLoaded(act: Activity): Boolean {
        val tv = findByTag(act.window.decorView, "reader_page_indicator") as? TextView
        return tv != null && tv.text.isNotBlank()
    }

    private fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val hit = findByTag(root.getChildAt(i), tag)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun waitFor(message: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(100)
        }
        throw AssertionError(message)
    }

    // ------------------------------------------------------------ 截图落盘

    private fun shot(screen: String, pct: Int, lang: String, subdir: String? = null) {
        val ins = InstrumentationRegistry.getInstrumentation()
        val bmp = ins.uiAutomation.takeScreenshot()
            ?: 错误("takeScreenshot 返回 null：$screen")
        val dir = if (subdir == null) outDir else File(outDir, subdir).apply { mkdirs() }
        val f = File(dir, "${pct}_${lang}_${screen}.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun 错误(msg: String): Nothing = throw AssertionError(msg)

    // ------------------------------------------------------------ 合成样张

    private fun buildArchive(file: File): List<ArchiveEntry> {
        val dm = ctx.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(480)
        val h = dm.heightPixels.coerceAtLeast(800)
        val entries = ArrayList<ArchiveEntry>()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for (i in 0 until 3) {
                val name = String.format("%03d.png", i + 1)
                zip.putNextEntry(ZipEntry(name))
                val bmp = comicPage(w, h, i)
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                zip.write(out.toByteArray())
                zip.closeEntry()
                bmp.recycle()
                entries.add(
                    ArchiveEntry(path = name, name = name, isDir = false, pageCount = 1, order = i)
                )
            }
        }
        return entries
    }

    /**
     * 漫画页：三个带黑框的分格 + 条状「台词」+ 网点（screentone）。
     *
     * 网点不是为了好看——纯白页压出来的 PNG 只有几 KB，
     * 门禁的 8KB 下限会把它判成「截图没截到内容」。
     */
    private fun comicPage(w: Int, h: Int, variant: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val stroke = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val fill = Paint().apply { color = Color.BLACK }

        val margin = (w * 0.04f).toInt()
        val gap = (h * 0.02f).toInt()
        val rows = 3
        val panelH = (h - margin * 2 - gap * (rows - 1)) / rows
        var y = margin
        for (r in 0 until rows) {
            c.drawRect(
                margin.toFloat(), y.toFloat(),
                (w - margin).toFloat(), (y + panelH).toFloat(), stroke
            )
            var ty = y + (panelH * 0.12f).toInt()
            for (k in 0 until 3) {
                val ratio = 0.35f + 0.15f * ((r + k + variant) % 4)
                val lineW = ((w - margin * 2) * ratio).toInt()
                c.drawRect(
                    (margin * 1.4f), ty.toFloat(),
                    (margin * 1.4f + lineW), ty + (panelH * 0.07f), fill
                )
                ty += (panelH * 0.24f).toInt()
            }
            // 网点：4px 网格上的 2px 点
            val sx = w - margin - (w * 0.20f).toInt()
            val sy = y + (panelH * 0.55f).toInt()
            var px = sx
            while (px < w - margin - 2) {
                var py = sy
                while (py < y + panelH - 4) {
                    c.drawRect(px.toFloat(), py.toFloat(), (px + 2).toFloat(), (py + 2).toFloat(), fill)
                    py += 4
                }
                px += 4
            }
            y += panelH + gap
        }
        return bmp
    }
}

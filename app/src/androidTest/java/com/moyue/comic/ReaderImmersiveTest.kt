package com.moyue.comic

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.PixelMath
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.model.ArchiveEntry
import com.moyue.comic.model.SplitMode
import com.moyue.comic.model.VirtualSeries
import com.moyue.comic.ui.ReaderActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 阅读页真机验收：
 *  1. 进入阅读页后状态栏与导航栏都不可见（沉浸式）；
 *  2. 点击左 / 中 / 右永远分别是上一页 / 菜单 / 下一页，与是否分段无关；
 *  3. 分段页右下角按钮只走段、不翻页。
 *
 * 合成包放在 cacheDir，不依赖外部样张；所有等待都用轮询 + 超时，
 * 不 sleep 固定时长，真机慢一点也不会误判。
 */
@RunWith(AndroidJUnit4::class)
class ReaderImmersiveTest {

    private lateinit var context: Context
    private lateinit var cbz: File
    private lateinit var seriesId: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // 固定实验条件：整页模式、关闭自动裁边、默认锐化/对比度
        Prefs.setFitMode(context, Prefs.FIT_PAGE)
        Prefs.setCropLevel(context, PixelMath.CropLevel.OFF)
        Prefs.setHqScale(context, true)
        Prefs.setContrastLevel(context, PixelMath.ContrastLevel.OFF)
        Prefs.setSharpenLevel(context, PixelMath.SharpenLevel.OFF)

        val stamp = System.nanoTime()
        cbz = File(context.cacheDir, "reader_immersive_$stamp.cbz")
        val entries = buildArchive(cbz)
        seriesId = "test-reader-immersive-$stamp"
        SeriesRepo.put(
            VirtualSeries(
                seriesId = seriesId,
                title = "Immersive Test",
                packagePath = cbz.absolutePath,
                packageId = ArchiveEngine.packageId(cbz),
                innerRoot = "",
                splitMode = SplitMode.P1,
                splitReason = "test",
                workCount = 1,
                entries = entries,
                coverEntryPath = entries.firstOrNull()?.path,
                format = "zip"
            )
        )
    }

    @After
    fun tearDown() {
        Prefs.setFitMode(context, Prefs.FIT_PAGE)
        Prefs.setCropLevel(context, PixelMath.CropLevel.OFF)
        SeriesRepo.clear()
        if (::cbz.isInitialized) cbz.delete()
    }

    // ---------------------------------------------------------------- 1. 沉浸

    @Test
    fun readerHidesStatusAndNavigationBars() {
        withReader { scenario ->
            awaitPageLoaded(scenario)
            val hidden = AtomicBoolean(false)
            val diag = AtomicReference("no sample taken")
            try {
                waitFor("system bars never became invisible") {
                    scenario.onActivity { act ->
                        val insets = ViewCompat.getRootWindowInsets(act.window.decorView)
                        hidden.set(systemBarsHidden(act, insets))
                        diag.set(describeWindow(act, insets))
                    }
                    hidden.get()
                }
            } catch (e: AssertionError) {
                throw AssertionError(e.message + " | " + diag.get())
            }
            // 再确认一次：轮询命中后状态保持稳定（系统栏不会被 onWindowFocusChanged 重新拉出来）
            Thread.sleep(300)
            scenario.onActivity { act ->
                val insets = ViewCompat.getRootWindowInsets(act.window.decorView)
                assertTrue(
                    "system bars came back after settling | " + describeWindow(act, insets),
                    systemBarsHidden(act, insets)
                )
                // 页面区必须真正铺满窗口（不是只铺到状态栏下面）
                val pageArea = findByTag(act.window.decorView, "reader_page_area")
                assertTrue("reader_page_area missing", pageArea != null)
                assertEquals(act.window.decorView.width, pageArea!!.width)
                assertEquals(act.window.decorView.height, pageArea.height)
            }
        }
    }

    // ------------------------------------------------------- 2. 固定横三段翻页

    @Test
    fun tapZonesStayHorizontalAndAlwaysTurnWholePage() {
        withReader { scenario ->
            awaitPageLoaded(scenario)
            assertEquals(1, currentPage(scenario))

            // 右 1/3 = 下一页
            tapZone(scenario, 2)
            awaitPage(scenario, 2)
            // 左 1/3 = 上一页
            tapZone(scenario, 0)
            awaitPage(scenario, 1)
            // 中 1/3 = 菜单，绝不翻页
            val before = indicatorText(scenario)
            tapZone(scenario, 1)
            Thread.sleep(500)
            assertEquals("middle tap must not change page", before, indicatorText(scenario))
            assertEquals(1, currentPage(scenario))
        }
    }

    // --------------------------------------------------------- 3. 分段按钮只走段

    @Test
    fun segmentButtonMovesInsidePageWithoutTurningIt() {
        // 适应宽度 + 3 倍高的合成页：切点只有整行白沟，保证一定分段
        Prefs.setFitMode(context, Prefs.FIT_WIDTH)
        withReader { scenario ->
            awaitPageLoaded(scenario)
            // 第 1 页是普通页；翻到第 2 页（超长页）
            tapZone(scenario, 2)
            awaitPage(scenario, 2)

            val segButton = AtomicReference<TextView>()
            waitFor("segment page never produced a segment button") {
                scenario.onActivity { act ->
                    val b = findByTag(act.window.decorView, "reader_seg_next") as? TextView
                    segButton.set(b)
                }
                val b = segButton.get()
                b != null && b.visibility == View.VISIBLE
            }

            val button = segButton.get()!!
            val nextLabel = context.getString(R.string.reader_seg_next)
            val prevLabel = context.getString(R.string.reader_seg_prev)
            assertEquals("segment page must stay on page 2", 2, currentPage(scenario))
            assertEquals("first segment should point forward", nextLabel, button.text.toString())

            // 连续点「下一段」直到末段：页码始终是 2，按钮变成「上一段」
            var guard = 0
            while (segButtonText(scenario) == nextLabel && guard++ < 24) {
                val before = indicatorText(scenario)
                clickSegButton(scenario)
                waitFor("segment button did not advance the segment") {
                    indicatorText(scenario) != before
                }
                assertEquals("segment button must never turn the page", 2, currentPage(scenario))
            }
            assertEquals("last segment should point back", prevLabel, segButtonText(scenario))

            // 末段再点一下：退回上一段，仍然不翻页
            val atLast = indicatorText(scenario)
            clickSegButton(scenario)
            waitFor("segment button did not go back") { indicatorText(scenario) != atLast }
            assertEquals("segment button must never turn the page", 2, currentPage(scenario))
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 「系统栏不可见」的可判定口径。
     *
     * API 30+ 直接问 insets controller，权威。
     *
     * API < 30 不能用 `WindowInsetsCompat.isVisible()`：它退化成「inset 尺寸是否为 0」，
     * 而 `setDecorFitsSystemWindows(false)` 本身就会带上 `LAYOUT_STABLE`，状态栏藏起来之后
     * inset 依然是 56px。真机 EPD106A / API 27 上实测过：截图顶部 56px 一个时钟一个图标都没有、
     * `dumpsys window` 里本窗口 `mFrame=[0,0][758,1024]`，insets 却仍旧报
     * `statusInset=0,56,0,0 statusVisible=true`。旧断言因此在这台机上是永久假阴性。
     *
     * 所以老系统改看两个都是平台给的真信号：
     *  1. 窗口确实请求了隐藏（FULLSCREEN / HIDE_NAVIGATION / IMMERSIVE_STICKY 三个标志都还在）——
     *     只要有人把 `hide()` 换成 `show()` 或删掉，这里立刻变红；
     *  2. 窗口的可见显示区域就是整块屏幕（没有被系统栏吃掉一块）。
     */
    private fun systemBarsHidden(act: ReaderActivity, insets: WindowInsetsCompat?): Boolean {
        val decor = act.window.decorView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return insets != null &&
                !insets.isVisible(WindowInsetsCompat.Type.statusBars()) &&
                !insets.isVisible(WindowInsetsCompat.Type.navigationBars())
        }
        val flags = decor.systemUiVisibility
        val requested = flags and View.SYSTEM_UI_FLAG_FULLSCREEN != 0 &&
            flags and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION != 0 &&
            flags and View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY != 0
        val frame = Rect()
        decor.getWindowVisibleDisplayFrame(frame)
        val coversScreen = frame.left <= 0 && frame.top <= 0 &&
            frame.right >= decor.width && frame.bottom >= decor.height
        return requested && coversScreen
    }

    /** 失败时把现场打出来：是标志位没下去，还是这台设备压根不认沉浸式。 */
    private fun describeWindow(act: ReaderActivity, insets: WindowInsetsCompat?): String {
        val decor = act.window.decorView
        val page = findByTag(decor, "reader_page_area")
        val content = act.findViewById<View>(android.R.id.content)
        val sb = insets?.getInsets(WindowInsetsCompat.Type.statusBars())
        val nb = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())
        return buildString {
            append("decorSysUi=").append(decor.systemUiVisibility)
            append(" contentSysUi=").append(content?.systemUiVisibility)
            append(" decor=").append(decor.width).append('x').append(decor.height)
            append(" page=").append(page?.width).append('x').append(page?.height)
            append(" insets=").append(if (insets == null) "null" else "ok")
            append(" statusVisible=")
                .append(insets?.isVisible(WindowInsetsCompat.Type.statusBars()))
            append(" statusInset=").append(sb?.left).append(',').append(sb?.top)
                .append(',').append(sb?.right).append(',').append(sb?.bottom)
            append(" navVisible=")
                .append(insets?.isVisible(WindowInsetsCompat.Type.navigationBars()))
            append(" navInset=").append(nb?.left).append(',').append(nb?.top)
                .append(',').append(nb?.right).append(',').append(nb?.bottom)
            val frame = Rect()
            decor.getWindowVisibleDisplayFrame(frame)
            append(" visFrame=").append(frame.left).append(',').append(frame.top)
                .append(',').append(frame.right).append(',').append(frame.bottom)
        }
    }

    private fun withReader(block: (ActivityScenario<ReaderActivity>) -> Unit) {
        val intent = Intent(context, ReaderActivity::class.java).apply {
            putExtra("seriesId", seriesId)
            putExtra("startIndex", 0)
        }
        ActivityScenario.launch<ReaderActivity>(intent).use { scenario ->
            block(scenario)
        }
    }

    private fun awaitPageLoaded(scenario: ActivityScenario<ReaderActivity>) {
        waitFor("page indicator never appeared") { indicatorText(scenario).isNotBlank() }
    }

    private fun awaitPage(scenario: ActivityScenario<ReaderActivity>, page: Int) {
        waitFor("page $page never rendered") { currentPage(scenario) == page }
    }

    private fun indicatorText(scenario: ActivityScenario<ReaderActivity>): String {
        val ref = AtomicReference("")
        scenario.onActivity { act ->
            val v = findByTag(act.window.decorView, "reader_page_indicator") as? TextView
            ref.set(v?.text?.toString() ?: "")
        }
        return ref.get()
    }

    private fun currentPage(scenario: ActivityScenario<ReaderActivity>): Int =
        pageNumber(indicatorText(scenario))

    /** 「Page 2 / 3 · 1/4」→ 2；多语言下都取第一个 x / y 的 x。 */
    private fun pageNumber(text: String): Int =
        Regex("""(\d+)\s*/""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    private fun segButtonText(scenario: ActivityScenario<ReaderActivity>): String {
        val ref = AtomicReference("")
        scenario.onActivity { act ->
            val v = findByTag(act.window.decorView, "reader_seg_next") as? TextView
            ref.set(if (v != null && v.visibility == View.VISIBLE) v.text.toString() else "")
        }
        return ref.get()
    }

    private fun clickSegButton(scenario: ActivityScenario<ReaderActivity>) {
        val clicked = AtomicBoolean(false)
        scenario.onActivity { act ->
            val v = findByTag(act.window.decorView, "reader_seg_next") as? TextView
            if (v != null && v.visibility == View.VISIBLE) {
                clicked.set(v.performClick())
            }
        }
        assertTrue("segment button not clickable", clicked.get())
    }

    /**
     * 在左 / 中 / 右三块热区的正中央各发一次真实 DOWN/UP。
     * 直接按 zone 子 View 接收，坐标用子 View 自身的中心；与用户手指落点等价。
     */
    private fun tapZone(scenario: ActivityScenario<ReaderActivity>, zone: Int) {
        scenario.onActivity { act ->
            val pageArea = findByTag(act.window.decorView, "reader_page_area") as? ViewGroup
                ?: error("reader_page_area missing")
            val zones = pageArea.getChildAt(1) as? ViewGroup
                ?: error("tap zone container missing")
            val v = zones.getChildAt(zone) ?: error("tap zone $zone missing")
            val x = v.width / 2f
            val y = v.height / 2f
            val t = SystemClock.uptimeMillis()
            v.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            v.dispatchTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_UP, x, y, 0))
        }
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

    private fun waitFor(message: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(100)
        }
        throw AssertionError(message)
    }

    // ------------------------------------------------------------ 合成 cbz 页面

    private fun buildArchive(file: File): List<ArchiveEntry> {
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(480)
        val h = dm.heightPixels.coerceAtLeast(800)

        val pages = listOf(
            plainPage(w, h),
            tallSegmentedPage(w, (h * 1.9f).toInt()),
            plainPage(w, h)
        )
        val entries = ArrayList<ArchiveEntry>()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            pages.forEachIndexed { i, bmp ->
                val name = String.format("%03d.png", i + 1)
                zip.putNextEntry(ZipEntry(name))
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

    /** 普通页：白底 + 黑框，无切点（整页模式也不会分段）。 */
    private fun plainPage(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = (w / 60f).coerceAtLeast(2f)
        }
        val inset = (w / 10f).toInt()
        c.drawRect(
            inset.toFloat(), inset.toFloat(),
            (w - inset).toFloat(), (h - inset).toFloat(), p
        )
        return bmp
    }

    /**
     * 超长页：若干条**整幅宽**的黑块，块之间留整行白沟（≥3 行）。
     * 这正是 PixelMath.pageCuts 的两类安全切点之一（纸张白带），
     * 保证适应宽度下 segStarts.size > 1，而不是靠运气。
     */
    private fun tallSegmentedPage(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val blocks = 4
        val gap = 96
        val blockH = (h - gap * (blocks - 1)) / blocks
        val paint = Paint().apply { color = Color.BLACK }
        var y = 0
        repeat(blocks) {
            c.drawRect(0f, y.toFloat(), w.toFloat(), (y + blockH).toFloat(), paint)
            y += blockH + gap
        }
        return bmp
    }
}

package com.moyue.comic.data

import android.content.Context

/**
 * UI 尺寸归一（解决「界面颗粒感明显」）。
 *
 * ## 根因
 * 小米阅读器 / 多数国产墨水屏把 `densityDpi` 报成 160（1dp = 1px），但面板实际
 * 是 212 PPI。于是 `13sp` 的字只有 13 个物理像素高、`dp(8)` 只有 8px ——
 * 在 212PPI 上等于把一张 160PPI 的图直接贴上去，笔画发虚、间距挤成一团。
 *
 * ## 做法
 * 「1dp 应该占多少物理像素」的正确值是 `xdpi / 160`；系统实际按 `density`
 * 换算。两者一比就是要补的倍率：
 *
 *     factor = (xdpi / 160) / density
 *
 * 设备如实上报时两者一致 → factor = 1，行为零变化；
 * 墨水屏虚报 160 时 → factor ≈ 1.33，`dp()` 与 `sp()` 一起放大。
 *
 * ## 为什么不用 Activity 的 configOverrides
 * 那是另一条路（把 densityDpi 直接改写），但它会连带影响 RecyclerView 的
 * 缓存尺寸、图片解码尺寸、以及所有 `resources.displayMetrics` 读法，
 * 改动面比「在 dp()/sp() 出口乘一个倍率」大得多。这里选最小侵入。
 */
object UiScale {

    /** 自动倍率的上下限：低于 1 不缩小（会破坏既有布局），高于 1.6 太肥 */
    private const val MIN = 1.0f
    private const val MAX = 1.6f

    /** 手动档位可选值；0 = 自动 */
    val PRESETS = intArrayOf(0, 100, 115, 130, 150)

    @Volatile
    private var cached: Float = 0f
    @Volatile
    private var cachedKey: String = ""

    /**
     * 自动倍率：按 xdpi 与 density 的差异推导。
     *
     * 故意**不用** `widthPixels` 反推对角线 PPI —— 那需要知道物理面板尺寸，
     * Android 并不提供。`xdpi` 才是系统真正拿来做字体渲染的基准。
     */
    fun autoFactor(dm: android.util.DisplayMetrics): Float {
        val xdpi = dm.xdpi
        val density = dm.density
        if (density <= 0f) return 1f
        // 部分廉价面板 xdpi 报 0 或离谱值，这类设备宁可不放大
        if (xdpi < 80f || xdpi > 1000f) return 1f
        val raw = (xdpi / 160f) / density
        if (raw.isNaN() || raw.isInfinite()) return 1f
        return raw.coerceIn(MIN, MAX)
    }

    /**
     * 最终生效倍率。
     *
     * @param pct 手动档位（0 = 自动 / 100 / 115 / 130 / 150）
     *
     * 手动档位是**绝对值**而非叠加：选 130% 就是 1.30，不再乘自动倍率。
     * 否则「自动 1.33 × 手动 1.30 = 1.73」会让设置项完全无法预测。
     */
    fun factor(dm: android.util.DisplayMetrics, pct: Int): Float =
        if (pct > 0) (pct / 100f).coerceIn(MIN, MAX) else autoFactor(dm)

    /** 带缓存的取用入口（Settings 改档位后调 [invalidate]） */
    fun factor(ctx: Context): Float {
        val dm = ctx.resources.displayMetrics
        val pct = Prefs.uiScalePct(ctx)
        val key = "${dm.xdpi}|${dm.density}|$pct"
        val hit = cached
        if (hit > 0f && key == cachedKey) return hit
        val f = factor(dm, pct)
        cachedKey = key
        cached = f
        return f
    }

    fun invalidate() {
        cached = 0f
        cachedKey = ""
    }

    /**
     * 当前生效设置的签名，用来发现「档位变了」。
     *
     * `dp()` / `sp()` 是在**构建 View 时**求值的，所以改档位后已经建好的界面
     * 不会自己变。各 Activity 在 onResume 里比对这个签名，变了就 recreate。
     */
    fun signature(ctx: Context): String {
        val dm = ctx.resources.displayMetrics
        return "${dm.xdpi}|${dm.density}|${Prefs.uiScalePct(ctx)}"
    }

    // ---------------- 诊断信息（设置页底部面板用） ----------------

    /**
     * 面板真实分辨率。
     *
     * Android 8.1（MiReader）没有 `maximumWindowMetrics`，只能读
     * `Display.getRealSize()`；部分定制 ROM 会把它也改写成窗口尺寸，
     * 这时窗口与面板相等，就看不出兼容模式 —— 所以两个值都要报。
     */
    fun realSize(ctx: Context): IntArray {
        val dm = ctx.resources.displayMetrics
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val wm = ctx.getSystemService(android.view.WindowManager::class.java)
                val b = wm?.maximumWindowMetrics?.bounds
                if (b != null && b.width() > 0) return intArrayOf(b.width(), b.height())
            } catch (e: Throwable) {
                // 落到下面的老接口
            }
        }
        try {
            val wm = ctx.getSystemService(android.view.WindowManager::class.java)
            @Suppress("DEPRECATION")
            val d = wm?.defaultDisplay
            if (d != null) {
                val p = android.graphics.Point()
                @Suppress("DEPRECATION")
                d.getRealSize(p)
                if (p.x > 0 && p.y > 0) return intArrayOf(p.x, p.y)
            }
        } catch (e: Throwable) {
        }
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }

    /** 应用窗口分辨率（被兼容模式缩放，是「画面被上采样」的直接证据） */
    fun windowSize(ctx: Context): IntArray {
        val dm = ctx.resources.displayMetrics
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }
}

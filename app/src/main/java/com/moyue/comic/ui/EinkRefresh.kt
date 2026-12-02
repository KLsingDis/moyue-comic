package com.moyue.comic.ui

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.moyue.comic.R

/**
 * 墨水屏全刷桥。
 *
 * 现实约束先讲清楚：BOOX（Onyx）的 EPD SDK 只在他们自己的 Maven 仓库发布，
 * 掌阅 / 海信 / 汉王没有公开全刷接口。若直接写依赖，Gradle 同步就会失败，
 * 所以这里一律走**反射**：调得到就用厂商的全刷（GC 模式，真正清残影），
 * 调不到就降级，任何设备都不会因此崩。
 *
 * 降级分两级：
 *  1. `fullRefresh()` 返回 false，阅读器仍按正常流程重绘（只是可能留残影）；
 *  2. 用户在设置里打开「黑白闪屏」后，用一帧纯黑覆盖强制面板整屏重画。
 */
object EinkRefresh {

    enum class Vendor { ONYX, IREADER, HISENSE, MEEBOOK, BIGME, LIKEBOOK, XIAOMI, OTHER }

    private val ONYX_EPD = arrayOf(
        "com.onyx.android.sdk.api.device.epd.EpdController",
        "com.onyx.android.sdk.device.EpdController",
        "com.onyx.android.sdk.api.device.EpdController"
    )

    private val ONYX_MODE = arrayOf(
        "com.onyx.android.sdk.api.device.epd.UpdateMode",
        "com.onyx.android.sdk.api.device.UpdateMode"
    )

    /** GC = 整屏全刷，GU = 局刷；优先 GC */
    private val MODE_PREFERENCE = arrayOf("GC", "FULL", "GU", "ANIMATION")

    fun vendor(): Vendor {
        val m = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL).lowercase()
        return when {
            m.contains("onyx") || m.contains("boox") -> Vendor.ONYX
            m.contains("ireader") || m.contains("zhangyue") -> Vendor.IREADER
            m.contains("hisense") -> Vendor.HISENSE
            m.contains("meebook") -> Vendor.MEEBOOK
            m.contains("bigme") -> Vendor.BIGME
            m.contains("likebook") || m.contains("boyue") -> Vendor.LIKEBOOK
            m.contains("xiaomi") || m.contains("duokan") || m.contains("mireader") -> Vendor.XIAOMI
            else -> Vendor.OTHER
        }
    }

    fun vendorName(ctx: Context): String = when (vendor()) {
        Vendor.ONYX -> ctx.getString(R.string.vendor_onyx)
        Vendor.IREADER -> ctx.getString(R.string.vendor_ireader)
        Vendor.HISENSE -> ctx.getString(R.string.vendor_hisense)
        Vendor.MEEBOOK -> ctx.getString(R.string.vendor_meebook)
        Vendor.BIGME -> ctx.getString(R.string.vendor_bigme)
        Vendor.LIKEBOOK -> ctx.getString(R.string.vendor_likebook)
        Vendor.XIAOMI -> ctx.getString(R.string.vendor_xiaomi)
        Vendor.OTHER -> ctx.getString(R.string.vendor_other)
    }

    fun vendorName(): String = when (vendor()) {
        Vendor.ONYX -> "BOOX / Onyx"
        Vendor.IREADER -> "掌阅 iReader"
        Vendor.HISENSE -> "海信"
        Vendor.MEEBOOK -> "Meebook"
        Vendor.BIGME -> "Bigme"
        Vendor.LIKEBOOK -> "Likebook / 博阅"
        Vendor.XIAOMI -> "小米 / 多看"
        Vendor.OTHER -> "通用设备"
    }

    /** 该机型是否有可用的厂商全刷接口（用于设置页展示，不保证 100% 命中） */
    fun hasVendorApi(): Boolean = onyxUpdateMode() != null

    /**
     * 尝试厂商全刷。返回 true 表示已经由厂商接口完成整屏刷新。
     */
    fun fullRefresh(view: View): Boolean = onyxRefresh(view)

    private fun onyxRefresh(view: View): Boolean {
        val mode = onyxUpdateMode() ?: return false
        val modeType: Class<*> = mode.javaClass

        // 显式标注泛型：Kotlin 数组不变（Array<Any> 不是 Array<Any?>），推断会报错
        val onlyMode = arrayOf<Class<*>>(modeType)
        val viewAndMode = arrayOf<Class<*>>(View::class.java, modeType)
        val noArgs = arrayOf<Class<*>>()
        val argMode = arrayOf<Any?>(mode)
        val argViewMode = arrayOf<Any?>(view, mode)
        val argNone = arrayOf<Any?>()

        for (clsName in ONYX_EPD) {
            val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue

            // 新版：EpdController.repaintEveryThing(UpdateMode)
            if (invokeStatic(cls, "repaintEveryThing", onlyMode, argMode)) return true
            // 老版：无参
            if (invokeStatic(cls, "repaintEveryThing", noArgs, argNone)) return true
            // 指定视图刷：invalidate(View, UpdateMode) / postInvalidate(View, UpdateMode)
            if (invokeStatic(cls, "invalidate", viewAndMode, argViewMode)) return true
            if (invokeStatic(cls, "postInvalidate", viewAndMode, argViewMode)) return true
            // 设置默认模式后重绘
            if (invokeStatic(cls, "setViewDefaultUpdateMode", viewAndMode, argViewMode)) {
                view.invalidate()
                return true
            }
        }
        return false
    }

    private fun onyxUpdateMode(): Any? {
        for (clsName in ONYX_MODE) {
            val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
            if (!cls.isEnum) continue
            val consts = cls.enumConstants ?: continue
            for (want in MODE_PREFERENCE) {
                for (c in consts) {
                    val n = (c as? Enum<*>)?.name ?: continue
                    if (n.equals(want, true)) return c
                }
            }
        }
        return null
    }

    private fun invokeStatic(
        cls: Class<*>,
        name: String,
        types: Array<Class<*>>,
        args: Array<Any?>
    ): Boolean = try {
        val m = cls.getMethod(name, *types)
        m.invoke(null, *args)
        true
    } catch (e: Throwable) {
        false
    }

    /**
     * 通用兜底：铺一帧纯黑再撤掉，逼面板整屏重画。
     * 只在 FrameLayout 根上做（阅读器就是），避免打乱其它布局。
     */
    fun flash(root: ViewGroup) {
        if (root !is FrameLayout) return
        try {
            val cover = View(root.context)
            cover.setBackgroundColor(Color.BLACK)
            cover.isClickable = false
            root.addView(cover, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            root.postDelayed({
                try { root.removeView(cover) } catch (e: Exception) { }
            }, 45)
        } catch (e: Exception) {
            // 闪屏失败无所谓，绝不能影响阅读
        }
    }

    // ---------------- 策略 ----------------

    const val MODE_OFF = "off"
    const val MODE_EACH = "each"
    const val MODE_N6 = "n6"
    const val MODE_N10 = "n10"

    fun shouldRefresh(mode: String, pageNo: Int): Boolean = when (mode) {
        MODE_EACH -> pageNo > 0
        MODE_N10 -> pageNo > 0 && pageNo % 10 == 0
        MODE_N6 -> pageNo > 0 && pageNo % 6 == 0
        else -> false
    }

    fun modeLabel(ctx: Context, key: String): String = when (key) {
        MODE_OFF -> ctx.getString(R.string.settings_refresh_off)
        MODE_EACH -> ctx.getString(R.string.settings_refresh_each)
        MODE_N10 -> ctx.getString(R.string.settings_refresh_n10)
        else -> ctx.getString(R.string.settings_refresh_n6)
    }

    fun modeLabel(key: String): String = when (key) {
        MODE_OFF -> "关闭"
        MODE_EACH -> "每页"
        MODE_N10 -> "每 10 页"
        else -> "每 6 页"
    }
}

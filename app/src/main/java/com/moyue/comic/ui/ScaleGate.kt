package com.moyue.comic.ui

import android.app.Activity
import com.moyue.comic.data.UiScale
import java.util.WeakHashMap

/**
 * 「界面缩放档位变了 → 当前 Activity 重建一次」的闸门。
 *
 * `dp()` / `sp()` 在构建 View 时求值，档位改了之后已经建好的界面不会自己变。
 * 用 WeakHashMap 按 Activity 记一份上次生效的签名，各 Activity 只要在
 * `onResume` 里调一行 [rebuildIfChanged]，从设置页返回时就会自动按新档位重建。
 *
 * 用 WeakHashMap 而不是放在各 Activity 的字段里：不需要每个页面都加成员变量，
 * 也不需要额外复写 onCreate/onDestroy，Activity 销毁后条目自动消失。
 */
object ScaleGate {

    private val lastSig = WeakHashMap<Activity, String>()

    /**
     * @return true 表示已经触发 recreate，调用方应立刻 return
     */
    fun rebuildIfChanged(activity: Activity): Boolean {
        val sig = try {
            UiScale.signature(activity)
        } catch (e: Exception) {
            return false
        }
        val prev = lastSig.put(activity, sig)
        if (prev == null || prev == sig) return false
        if (activity.isFinishing || activity.isDestroyed) return false
        activity.recreate()
        return true
    }

    /** recreate 之前先把签名记成正准备生效的值，避免重建后再次触发 */
    fun markCurrent(activity: Activity) {
        try {
            lastSig[activity] = UiScale.signature(activity)
        } catch (e: Exception) {
        }
    }
}

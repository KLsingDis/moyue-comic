package com.moyue.comic.ui

/**
 * 阅读页点击语义（纯 Kotlin，无 Android 依赖）。
 *
 * 唯一不变量：**热区永远是横三段**。分段只改变「翻页一次走多少行」的
 * 辅助按钮，不改变「点左边 = 上一页 / 点右边 = 下一页」。
 *
 * 这里只做判断，不碰 View、Prefs 或解码；[com.moyue.comic.ui.ReaderActivity]
 * 负责把结果执行成翻页、半页步进或段内跳转。
 */
object ReaderTapZones {

    /** 横三段：左 / 中 / 右 */
    enum class Zone { LEFT, MIDDLE, RIGHT }

    /** 点击语义：上一页 / 呼出菜单 / 下一页 */
    enum class Action { PREV, MENU, NEXT }

    /** 跨页页面的点击结果 */
    enum class SpreadStep {
        /** 直接翻整页 */
        PAGE,
        /** 同一页从第一半走到第二半 */
        HALF_FORWARD,
        /** 同一页从第二半回到第一半 */
        HALF_BACK,
        /** 菜单不翻页 */
        NONE
    }

    /** 中间 1/3 的左右边界（比例） */
    const val MIDDLE_START = 1f / 3f
    const val MIDDLE_END = 2f / 3f

    /**
     * 触点落到哪一段。宽度异常（≤0）时按中间处理，避免除零。
     * 边界值 1/3、2/3 归入右侧一段：三段宽度一致，左段 [0, 1/3)。
     */
    fun zoneAt(x: Float, width: Float): Zone {
        if (width <= 0f) return Zone.MIDDLE
        val ratio = (x / width).coerceIn(0f, 1f)
        return when {
            ratio < MIDDLE_START -> Zone.LEFT
            ratio < MIDDLE_END -> Zone.MIDDLE
            else -> Zone.RIGHT
        }
    }

    /** 右开模式只交换左右两段，中间恒为菜单。 */
    fun actionFor(zone: Zone, rtl: Boolean): Action = when (zone) {
        Zone.MIDDLE -> Action.MENU
        Zone.LEFT -> if (rtl) Action.NEXT else Action.PREV
        Zone.RIGHT -> if (rtl) Action.PREV else Action.NEXT
    }

    /** 一步算出「触点 + 阅读方向」对应的语义。 */
    fun actionAt(x: Float, width: Float, rtl: Boolean): Action =
        actionFor(zoneAt(x, width), rtl)

    /**
     * 点击左/右之后本页要走到哪：
     * 普通页直接翻页；跨页且开启拆分时，先在同一页的两半之间走一步。
     */
    fun spreadStep(
        action: Action,
        part: Int,
        isSpread: Boolean,
        splitSpread: Boolean
    ): SpreadStep {
        if (action == Action.MENU) return SpreadStep.NONE
        if (!isSpread || !splitSpread) return SpreadStep.PAGE
        val half = if (part == 1) 1 else 0
        return when {
            action == Action.NEXT && half == 0 -> SpreadStep.HALF_FORWARD
            action == Action.PREV && half == 1 -> SpreadStep.HALF_BACK
            else -> SpreadStep.PAGE
        }
    }

    /**
     * 右下角分段按钮的方向：未到末段 → +1（下一段），已到末段 → -1（上一段）。
     * 单段页没有按钮，返回 0。
     */
    fun segmentButtonDirection(segIndex: Int, segCount: Int): Int = when {
        segCount <= 1 -> 0
        segIndex >= segCount - 1 -> -1
        else -> 1
    }

    /** 按钮点击后的目标段；越界或单段返回 null —— 按钮永远不翻页。 */
    fun segmentTarget(segIndex: Int, segCount: Int, direction: Int): Int? {
        if (segCount <= 1 || direction == 0) return null
        val target = segIndex + direction
        return if (target in 0 until segCount) target else null
    }
}

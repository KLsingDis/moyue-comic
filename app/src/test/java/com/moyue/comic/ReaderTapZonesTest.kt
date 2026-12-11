package com.moyue.comic

import com.moyue.comic.ui.ReaderTapZones
import com.moyue.comic.ui.ReaderTapZones.Action
import com.moyue.comic.ui.ReaderTapZones.SpreadStep
import com.moyue.comic.ui.ReaderTapZones.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 阅读页点击语义：热区横三段恒不变，右开只交换左右。 */
class ReaderTapZonesTest {

    // ---------- zoneAt：x / 宽度 → 左中右 ----------

    @Test
    fun zoneAt_leftEdge_isLeft() {
        assertEquals(Zone.LEFT, ReaderTapZones.zoneAt(0f, 600f))
    }

    @Test
    fun zoneAt_justBeforeOneThird_isLeft() {
        assertEquals(Zone.LEFT, ReaderTapZones.zoneAt(199f, 600f))
    }

    @Test
    fun zoneAt_exactOneThird_isMiddle() {
        assertEquals(Zone.MIDDLE, ReaderTapZones.zoneAt(200f, 600f))
    }

    @Test
    fun zoneAt_center_isMiddle() {
        assertEquals(Zone.MIDDLE, ReaderTapZones.zoneAt(300f, 600f))
    }

    @Test
    fun zoneAt_exactTwoThirds_isRight() {
        assertEquals(Zone.RIGHT, ReaderTapZones.zoneAt(400f, 600f))
    }

    @Test
    fun zoneAt_rightEdge_isRight() {
        assertEquals(Zone.RIGHT, ReaderTapZones.zoneAt(600f, 600f))
    }

    @Test
    fun zoneAt_outsideLeft_isClampedToLeft() {
        assertEquals(Zone.LEFT, ReaderTapZones.zoneAt(-50f, 600f))
    }

    @Test
    fun zoneAt_outsideRight_isClampedToRight() {
        assertEquals(Zone.RIGHT, ReaderTapZones.zoneAt(900f, 600f))
    }

    @Test
    fun zoneAt_zeroWidth_isMiddle() {
        assertEquals(Zone.MIDDLE, ReaderTapZones.zoneAt(10f, 0f))
    }

    @Test
    fun zoneAt_negativeWidth_isMiddle() {
        assertEquals(Zone.MIDDLE, ReaderTapZones.zoneAt(10f, -20f))
    }

    // ---------- actionFor：左中右 → 上一页 / 菜单 / 下一页 ----------

    @Test
    fun actionFor_ltr_leftIsPrev_middleIsMenu_rightIsNext() {
        assertEquals(Action.PREV, ReaderTapZones.actionFor(Zone.LEFT, rtl = false))
        assertEquals(Action.MENU, ReaderTapZones.actionFor(Zone.MIDDLE, rtl = false))
        assertEquals(Action.NEXT, ReaderTapZones.actionFor(Zone.RIGHT, rtl = false))
    }

    @Test
    fun actionFor_rtl_onlySwapsLeftAndRight() {
        assertEquals(Action.NEXT, ReaderTapZones.actionFor(Zone.LEFT, rtl = true))
        assertEquals(Action.MENU, ReaderTapZones.actionFor(Zone.MIDDLE, rtl = true))
        assertEquals(Action.PREV, ReaderTapZones.actionFor(Zone.RIGHT, rtl = true))
    }

    @Test
    fun actionAt_combinesPositionAndDirection() {
        assertEquals(Action.PREV, ReaderTapZones.actionAt(10f, 300f, rtl = false))
        assertEquals(Action.MENU, ReaderTapZones.actionAt(150f, 300f, rtl = false))
        assertEquals(Action.NEXT, ReaderTapZones.actionAt(290f, 300f, rtl = false))
        assertEquals(Action.NEXT, ReaderTapZones.actionAt(10f, 300f, rtl = true))
        assertEquals(Action.PREV, ReaderTapZones.actionAt(290f, 300f, rtl = true))
    }

    // ---------- spreadStep：跨页先走半页 ----------

    @Test
    fun spreadStep_normalPage_flipsPage() {
        assertEquals(
            SpreadStep.PAGE,
            ReaderTapZones.spreadStep(Action.NEXT, part = 0, isSpread = false, splitSpread = true)
        )
    }

    @Test
    fun spreadStep_spreadDisabled_flipsPage() {
        assertEquals(
            SpreadStep.PAGE,
            ReaderTapZones.spreadStep(Action.NEXT, part = 0, isSpread = true, splitSpread = false)
        )
    }

    @Test
    fun spreadStep_forwardFromFirstHalf_showsSecondHalf() {
        assertEquals(
            SpreadStep.HALF_FORWARD,
            ReaderTapZones.spreadStep(Action.NEXT, part = 0, isSpread = true, splitSpread = true)
        )
    }

    @Test
    fun spreadStep_backFromFirstHalf_flipsPage() {
        assertEquals(
            SpreadStep.PAGE,
            ReaderTapZones.spreadStep(Action.PREV, part = 0, isSpread = true, splitSpread = true)
        )
    }

    @Test
    fun spreadStep_backFromSecondHalf_showsFirstHalf() {
        assertEquals(
            SpreadStep.HALF_BACK,
            ReaderTapZones.spreadStep(Action.PREV, part = 1, isSpread = true, splitSpread = true)
        )
    }

    @Test
    fun spreadStep_forwardFromSecondHalf_flipsPage() {
        assertEquals(
            SpreadStep.PAGE,
            ReaderTapZones.spreadStep(Action.NEXT, part = 1, isSpread = true, splitSpread = true)
        )
    }

    @Test
    fun spreadStep_menu_neverTurnsPage() {
        assertEquals(
            SpreadStep.NONE,
            ReaderTapZones.spreadStep(Action.MENU, part = 0, isSpread = true, splitSpread = true)
        )
    }

    // ---------- segmentButton：分段按钮只走段 ----------

    @Test
    fun segmentButton_singleSegment_hasNoDirection() {
        assertEquals(0, ReaderTapZones.segmentButtonDirection(0, 1))
    }

    @Test
    fun segmentButton_firstSegment_pointsForward() {
        assertEquals(1, ReaderTapZones.segmentButtonDirection(0, 3))
    }

    @Test
    fun segmentButton_middleSegment_pointsForward() {
        assertEquals(1, ReaderTapZones.segmentButtonDirection(1, 3))
    }

    @Test
    fun segmentButton_lastSegment_pointsBack() {
        assertEquals(-1, ReaderTapZones.segmentButtonDirection(2, 3))
    }

    @Test
    fun segmentTarget_forwardMovesOne() {
        assertEquals(1, ReaderTapZones.segmentTarget(0, 3, 1))
    }

    @Test
    fun segmentTarget_backMovesOne() {
        assertEquals(1, ReaderTapZones.segmentTarget(2, 3, -1))
    }

    @Test
    fun segmentTarget_firstSegmentBack_isNull() {
        assertNull(ReaderTapZones.segmentTarget(0, 3, -1))
    }

    @Test
    fun segmentTarget_lastSegmentForward_isNull() {
        assertNull(ReaderTapZones.segmentTarget(2, 3, 1))
    }

    @Test
    fun segmentTarget_singleSegment_isNull() {
        assertNull(ReaderTapZones.segmentTarget(0, 1, 1))
    }

    @Test
    fun segmentTarget_zeroDirection_isNull() {
        assertNull(ReaderTapZones.segmentTarget(1, 3, 0))
    }
}

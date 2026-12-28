package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationFollowAndStartupPolicyTest {
    private fun sample(old: DictationFollowPolicy.Horizontal, at: Int, end: Int,
                       moving: Boolean = false, automatic: Boolean = false) =
        DictationFollowPolicy.observeHorizontal(old, at, end, moving, automatic)
    @Test fun initialUnmeasuredAndLayoutGrowthDoNotDisableFollow() {
        val initial = DictationFollowPolicy.Horizontal()
        assertEquals(initial, sample(initial, 0, Int.MAX_VALUE))
        val measured = sample(initial, 0, 500)
        assertTrue(measured.mode.following)
        val latest = sample(measured, 500, 500, automatic = true)
        assertTrue(sample(latest, 500, 600).mode.following)
    }
    @Test fun manualAnchorSurvivesNewContentAndReturnToTailRestoresFollow() {
        val tail = sample(DictationFollowPolicy.Horizontal(), 500, 500)
        val drag = sample(tail, 210, 500, moving = true)
        assertFalse(drag.mode.following); assertTrue(drag.mode.manualScroll)
        val released = sample(drag, 210, 500)
        assertFalse(released.mode.following); assertFalse(released.mode.manualScroll)
        val wider = sample(released, 210, 800)
        assertFalse(wider.mode.following); assertEquals(210, wider.position)
        val returnTail = sample(wider, 800, 800, moving = true)
        assertTrue(returnTail.mode.manualScroll)
        val returned = sample(returnTail, 800, 800)
        assertTrue(returned.mode.following); assertFalse(returned.mode.manualScroll)
        assertTrue(sample(returned, 800, 1000).mode.following)
    }
    @Test fun discreteAccessibilityScrollAndLayoutClampAreNotConfused() {
        val tail = sample(DictationFollowPolicy.Horizontal(), 500, 500)
        val earlier = sample(tail, 100, 500)
        assertFalse(earlier.mode.following)
        val resized = sample(earlier, 50, 50)
        assertFalse(resized.mode.following)
        val expanded = sample(resized, 50, 600)
        assertFalse(expanded.mode.following)
        assertTrue(sample(expanded, 600, 600).mode.following)
    }
    @Test fun accessibilityMovementCoalescedWithGrowthWinsOverTailFollow() {
        val tail = sample(DictationFollowPolicy.Horizontal(), 500, 500)
        // User moves away and the new text grows the maximum in one sample.
        val coalesced = sample(tail, 100, 800)
        assertFalse(coalesced.mode.following); assertEquals(100, coalesced.position)
        assertFalse(sample(coalesced, 100, 1000).mode.following)
        assertTrue(sample(coalesced, 1000, 1000).mode.following)
        // A shrinking width that merely clamps the prior offset does not invent
        // user intent; movement to a different position is still manual.
        assertTrue(sample(tail, 300, 300).mode.following)
        assertFalse(sample(tail, 100, 300).mode.following)
    }
    @Test fun staleAutomaticRequestCannotRaceNewUserPosition() {
        val tail = sample(DictationFollowPolicy.Horizontal(), 500, 500)
        val growth = sample(tail, 500, 800)
        val request = checkNotNull(DictationFollowPolicy.requestHorizontal(growth, false))
        assertTrue(DictationFollowPolicy.requestStillCurrent(request, 500, 800, false))
        assertFalse(DictationFollowPolicy.requestStillCurrent(request, 100, 800, false))
        assertFalse(DictationFollowPolicy.requestStillCurrent(request, 500, 900, false))
        assertFalse(DictationFollowPolicy.requestStillCurrent(request, 500, 800, true))
        val moved = sample(growth, 100, 800)
        assertNull(DictationFollowPolicy.requestHorizontal(moved, false))
    }
    @Test fun programmaticMotionCannotUnfollow() {
        val tail = sample(DictationFollowPolicy.Horizontal(), 500, 500)
        assertTrue(sample(tail, 300, 500, moving = true, automatic = true).mode.following)
    }
    @Test fun pendingGuideCancelOnlyWhenPreparingOrCaptureIsActive() {
        assertTrue(DictationStartupPolicy.showStop(true, true, true, true, true))
        assertFalse(DictationStartupPolicy.showStop(true, true, false, true, true))
        assertTrue(DictationStartupPolicy.showStop(true, false, false, true, true))
        assertTrue(DictationStartupPolicy.showStop(true, true, false, true, false))
        assertFalse(DictationStartupPolicy.showStop(false, true, true, true, true))
    }
    @Test fun cancelledModelAndConnectionRevisionsCannotStartLater() {
        for (request in listOf(10, 20)) {
            assertTrue(DictationStartupPolicy.mayContinue(request, request, true))
            assertFalse(DictationStartupPolicy.mayContinue(request, request + 1, false))
            assertFalse(DictationStartupPolicy.mayContinue(request, request + 2, true))
            assertTrue(DictationStartupPolicy.mayContinue(request + 2, request + 2, true))
        }
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationLiveRowsTest {
    private fun row(stream: String?, stable: String, tentative: String = "") =
        DictationLiveRows.Row(stream, LocalCaptionPreview.View(stable, tentative))

    @Test fun simultaneousRealSourceIdsUpdateIndependently() {
        val a = row("actual-stream-A", "기술")
        val b = row("actual-stream-B", "질문")
        val updatedA = row("actual-stream-A", "기술 발표", " 중")
        val first = DictationLiveRows.project(listOf(a, b))
        val second = DictationLiveRows.project(listOf(a, b, updatedA))
        assertEquals(first.map { it.key }, second.map { it.key })
        assertEquals(listOf(updatedA, b), second)
        assertEquals(listOf(a, b), first)
    }

    @Test fun unknownRouteIsNotAssignedFakeSpeaker() {
        val initial = row(null, "", "발표")
        val next = row(null, "발표", " 시작")
        assertEquals(listOf(next), DictationLiveRows.project(listOf(initial, next)))
        assertNull(next.streamId)
        assertEquals("live:unclassified", next.key)
    }

    @Test fun blankStreamIdAndClearedRowDoNotCreatePhantomText() {
        assertTrue(DictationLiveRows.project(listOf(row(" ", "ignore"))).isEmpty())
        assertEquals(listOf(row("B", "keep")), DictationLiveRows.project(
            listOf(row("A", "old"), row("B", "keep"), row("A", "", " "))))
    }

    @Test fun longTextAndTentativeSuffixAreNotTruncatedInProjection() {
        val text = "한국어 English ".repeat(120)
        val a = row("A", text, " suffix")
        assertEquals(a, DictationLiveRows.project(listOf(a)).single())
    }
}

class DictationFollowPolicyTest {
    @Test fun growthDoesNotDisableFollowingButUserScrollingAwayDoes() {
        val initial = DictationFollowPolicy.Mode()
        val grown = DictationFollowPolicy.observe(initial, false, false, false)
        assertTrue(grown.following)
        val user = DictationFollowPolicy.observe(grown, true, false, false)
        assertFalse(user.following)
        assertTrue(user.manualScroll)
        val idle = DictationFollowPolicy.observe(user, false, false, false)
        assertFalse(idle.following)
        assertFalse(idle.manualScroll)
        assertEquals(idle, DictationFollowPolicy.observe(idle, false, false, false))
    }
    @Test fun returningToTailResumesButAutomaticScrollDoesNotChangeDecision() {
        val away = DictationFollowPolicy.Mode(false)
        assertEquals(away, DictationFollowPolicy.observe(away, true, true, true))
        val returned = DictationFollowPolicy.observe(away, true, true, false)
        assertTrue(returned.following)
        assertEquals(DictationFollowPolicy.Mode(),
            DictationFollowPolicy.observe(returned, false, true, false))
    }
    @Test fun nearTailRequiresLastItemsAndReasonableDistance() {
        assertTrue(DictationFollowPolicy.nearTail(false, null, null, 20, 500, 96))
        assertTrue(DictationFollowPolicy.nearTail(true, 18, 580, 20, 500, 96))
        assertFalse(DictationFollowPolicy.nearTail(true, 2, 400, 20, 500, 96))
        assertFalse(DictationFollowPolicy.nearTail(true, 18, 900, 20, 500, 96))
    }
}

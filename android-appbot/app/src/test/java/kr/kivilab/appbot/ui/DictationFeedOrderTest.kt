package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationFeedOrderTest {
    @Test fun aNoticeInterleavesWithoutTakingOneOfNineSentenceSlots() {
        val entries = (1L..13L).map { DictationFeedRowKey("s$it", it, "run", it) }
        val notice = DictationFeedRowKey("notice", 11)
        val out = DictationFeedOrder.rows(entries + notice, true) { it }
        assertEquals(listOf("s13", "s12", "notice", "s11"), out.take(4).map { it.id })
        assertEquals((13L downTo 5L).toList(), out.mapNotNull { it.sequence })
    }

    @Test fun sameTimeRowsHaveDeterministicOrderAndArchiveRetainsMoreThanNine() {
        val entries = (1L..14L).map { DictationFeedRowKey("s$it", 1, "run", it) }
        val notice = DictationFeedRowKey("notice", 1)
        val left = DictationFeedOrder.rows(entries + notice, false) { it }
        val right = DictationFeedOrder.rows((entries + notice).reversed(), false) { it }
        assertEquals(left, right)
        assertEquals(15, left.size)
        assertEquals("notice", left.first().id)
    }
}

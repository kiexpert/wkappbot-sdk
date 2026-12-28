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

    @Test fun coalesceOnlyAdjacentEqualStatusAndSeverityNeverActualSentences() {
        data class Item(val id: Int, val text: String, val error: Boolean? = null, val count: Int = 1)
        val items = listOf(Item(12,"밀림",false), Item(11,"밀림",false), Item(10,"밀림",false),
            Item(9,"밀림"), Item(8,"밀림"), // real identical spoken sentences
            Item(7,"밀림",false), Item(6,"밀림",true), Item(5,"밀림",true),
            Item(4,"다름",false), Item(3,"밀림",false), Item(2,"메모"), Item(1,"밀림",false))
        val merged = DictationFeedOrder.coalesceAdjacentStatus(items,
            { item -> item.error?.let { item.text to it } }, { item,n -> item.copy(count=n) })
        assertEquals(listOf(12,9,8,7,6,4,3,2,1), merged.map { it.id })
        assertEquals(listOf(3,1,1,1,2,1,1,1,1), merged.map { it.count })
        assertEquals(true, merged.single { it.id == 6 }.error)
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

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationCompactStatusTest {
    @Test fun compactDoesNotPresentHistoricalPhasesAsCurrent() {
        var now = 0L
        val events = DictationStatusEvents { ++now }
        events.phase("STARTING")
        events.backlog(DictationBacklogMonitor.Level.BEHIND)
        events.phase("ACTIVE")
        events.weakCandidates(2)
        events.phase("STOPPING")
        events.phase("OFF")
        assertEquals(6, events.snapshot().size)
        assertEquals(listOf("받아쓰기가 밀리고 있어요.", "약한 음향 단서 2회"),
            DictationFeedOrder.compactStatus(events.snapshot()).map { it.text })
        assertEquals(6, events.snapshot().size) // compact projection does not mutate full history
    }

    private data class Item(val id: Int, val status: Pair<String,Boolean>? = null, val count: Int = 1)

    @Test fun aggregateStatusAcrossSentencesOnlyInCompact() {
        val warning = "받아쓰기가 밀리고 있어요." to false
        val error = warning.first to true
        val items = listOf(Item(9,warning),Item(8),Item(7,warning),Item(6,error),Item(5),Item(4,warning))
        val compact = DictationFeedOrder.coalesceCompactStatus(items,{it.status},{item,n -> item.copy(count=n)})
        assertEquals(listOf(Item(9,warning,3),Item(8),Item(6,error),Item(5)),compact)
        val history = DictationFeedOrder.coalesceAdjacentStatus(items,{it.status},{item,n -> item.copy(count=n)})
        assertEquals(items, history)
    }
}

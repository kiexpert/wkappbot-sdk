package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationStatusEventsTest {
    @Test fun latchedLossAppearsOnlyOnceAndSortsWithSentences() {
        var at = 100L
        val status = DictationStatusEvents { at }
        status.phase("ACTIVE")
        at = 200L
        repeat(1000) { status.backlog(DictationBacklogMonitor.Level.LOST) }
        at = 400L
        status.phase("STOPPING")
        status.phase("OFF")
        val events = status.snapshot()
        assertEquals(4, events.size)
        assertEquals(1, events.count { it.error })
        val keys = events.map { DictationFeedRowKey("status:${it.id}", it.at) } +
            DictationFeedRowKey("sentence", 300L, "s", 1L)
        val rows = DictationFeedOrder.rows(keys, false) { it }.asReversed()
        assertTrue(rows.indexOfFirst { it.at == 200L } < rows.indexOfFirst { it.id == "sentence" })
        assertTrue(rows.indexOfFirst { it.id == "sentence" } < rows.indexOfFirst { it.at == 400L })
        status.backlog(DictationBacklogMonitor.Level.KEEPING_UP)
        status.backlog(DictationBacklogMonitor.Level.LOST)
        assertEquals(2, status.snapshot().count { it.error })
    }

    @Test fun weakCountUpdatesOneExistingEvent() {
        val status = DictationStatusEvents { 42L }
        status.weakCandidates(1)
        status.weakCandidates(5)
        status.weakCandidates(5)
        assertEquals(1, status.snapshot().size)
        assertEquals("약한 음향 단서 5회", status.snapshot().single().text)
        status.weakCandidates(0)
        status.weakCandidates(1)
        assertEquals(2, status.snapshot().size)
    }

    @Test fun actualGateTransitionsAreCapturedEvenWithoutAVisibleTimeline() {
        val status = DictationStatusEvents { 42L }
        val gate = DictationForegroundGate { status.phase(it.name) }
        val token = requireNotNull(gate.start(true, true) { true })
        assertTrue(gate.ready(token))
        assertTrue(gate.stop(token) {})
        assertTrue(gate.finished(token) { true })
        assertEquals(listOf("마이크와 모델 준비 중", "받아쓰는 중 · 자동 음향 분석",
            "받아쓰기 중지 중", "받아쓰기 종료"), status.snapshot().map { it.text })
    }

    @Test fun lastKnownLossSurvivesVolatileCacheEviction() {
        val status = DictationStatusEvents { 42L }
        status.backlog(DictationBacklogMonitor.Level.LOST)
        repeat(100) { status.phase("ACTIVE"); status.phase("OFF") }
        assertEquals(1, status.snapshot().count { it.error })
        assertEquals(1L, status.snapshot().first().id)
    }

    @Test fun statusRowsDoNotConsumeRecentSentenceSlots() {
        val status = DictationStatusEvents { 1000L }
        status.phase("ACTIVE")
        val keys = (1L..12L).map { DictationFeedRowKey("s${it}", it, "session", it) } +
            status.snapshot().map { DictationFeedRowKey("status:${it.id}", it.at) }
        val rows = DictationFeedOrder.rows(keys, true) { it }
        assertEquals(9, rows.count { it.isSentence })
        assertEquals(1, rows.count { !it.isSentence })
    }
    @Test fun routineQueuePressureNeverCreatesTranscriptRowsButLossRemains() {
        val status = DictationStatusEvents { 42L }
        repeat(1000) {
            status.backlog(DictationBacklogMonitor.Level.BEHIND)
            status.backlog(DictationBacklogMonitor.Level.KEEPING_UP)
        }
        assertTrue(status.snapshot().isEmpty())
        repeat(1000) { status.backlog(DictationBacklogMonitor.Level.LOST) }
        assertEquals(1, status.snapshot().size)
        assertTrue(status.snapshot().single().error)
        status.backlog(DictationBacklogMonitor.Level.KEEPING_UP)
        status.backlog(DictationBacklogMonitor.Level.BEHIND)
        assertEquals(1, status.snapshot().size)
    }

    @Test fun technicalQueueLabelIsQuietAndLossPersistsAfterStop() {
        assertEquals("처리 상태: 순차 처리 중", DictationQueuePresentation.label(DictationBacklogMonitor.Level.BEHIND,true))
        assertEquals("처리 상태: 정상 범위", DictationQueuePresentation.label(DictationBacklogMonitor.Level.KEEPING_UP,true))
        assertEquals(null, DictationQueuePresentation.label(DictationBacklogMonitor.Level.BEHIND,false))
        assertEquals(null, DictationQueuePresentation.label(DictationBacklogMonitor.Level.KEEPING_UP,false))
        assertEquals("처리 상태: 일부 입력 누락", DictationQueuePresentation.label(DictationBacklogMonitor.Level.LOST,false))
    }
}

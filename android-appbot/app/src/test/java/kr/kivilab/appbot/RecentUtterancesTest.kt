package kr.kivilab.appbot

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RecentUtterancesTest {
    /** Synthetic test double; reuse across controllers models a retained store, not actual disk. */
    private class FakeStore : FinalTranscriptStore {
        private var nextId = 1L
        private val sessions = mutableMapOf<Long, FinalTranscriptStore.Session>()
        val rows = linkedMapOf<Pair<Long, Long>, FinalTranscriptStore.Final>()
        val limits = mutableListOf<Int>()
        var failWrite = false

        override fun beginSession(startedAtEpochMillis: Long) =
            FinalTranscriptStore.Session(nextId++, startedAtEpochMillis).also { sessions[it.id] = it }

        override fun append(final: FinalTranscriptStore.Final): Boolean {
            if (failWrite) throw IOException("fixture write failed")
            check(sessions[final.session.id] == final.session)
            return rows.putIfAbsent(final.session.id to final.sequence, final) == null
        }

        override fun recentFinals(limit: Int): List<FinalTranscriptStore.Final> {
            limits += limit
            return rows.values.toList().asReversed().take(limit)
        }

        override fun deleteSession(sessionId: Long) {
            sessions.remove(sessionId)
            rows.keys.removeAll { it.first == sessionId }
        }

        override fun deleteAll() {
            sessions.clear()
            rows.clear()
        }
    }

    @Test fun retainsAllFinalsAndOnlyShowsLatestNineWithoutDeletingOldRows() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val session = model.start()
        for (index in 0L..11L) assertTrue(model.appendFinal(session, index, "문장 $index"))
        val snapshot = model.snapshot()
        assertEquals(12, store.rows.size)
        assertEquals((11L downTo 3L).toList(), snapshot.finalized.map { it.sequence })
        assertEquals("문장 11", snapshot.finalized.first().text)
        assertEquals(listOf(9), store.limits)
        assertNull(snapshot.interim)
    }

    @Test fun latestInterimRevisesSeparatelyAndOnlyFinalWritesToStore() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val session = model.start()
        repeat(9) { assertTrue(model.appendFinal(session, it.toLong(), "Earlier $it")) }
        assertTrue(model.updateInterim(session, 9, "Start"))
        assertTrue(model.updateInterim(session, 9, "Start meeting"))
        assertEquals(9, model.snapshot().finalized.size)
        assertEquals(9, store.rows.size)
        assertEquals("Start meeting", model.snapshot().interim?.text)
        assertTrue(model.appendFinal(session, 9, "Start meeting."))
        assertNull(model.snapshot().interim)
        assertEquals(10, store.rows.size)
        assertEquals(9, model.snapshot().finalized.size)
        assertEquals("Start meeting.", model.snapshot().finalized.first().text)
        assertFalse(model.updateInterim(session, 9, "Old callback"))
    }

    @Test fun earlierFinalDoesNotClearAYoungerInterimAndBlankFinalIsNotStored() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val session = model.start()
        assertTrue(model.updateInterim(session, 2, "Next"))
        assertFalse(model.updateInterim(session, 1, "  "))
        assertFalse(model.appendFinal(session, 1, " \t "))
        assertTrue(model.appendFinal(session, 1, "Prior sentence."))
        assertEquals("Next", model.snapshot().interim?.text)
        assertTrue(model.updateInterim(session, 2, " "))
        assertNull(model.snapshot().interim)
        assertEquals(1, store.rows.size)
    }

    @Test fun repeatedIdsNeverAddOrRewriteFinalsAndIdenticalTextAtNewIdIsValid() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val session = model.start()
        (1L..12L).forEach { assertTrue(model.appendFinal(session, it, "반복")) }
        assertFalse(model.appendFinal(session, 12, "rewrite"))
        assertFalse(model.appendFinal(session, 1, "old result retried"))
        assertFalse(model.updateInterim(session, 1, "stale interim"))
        assertTrue(model.appendFinal(session, 13, "반복"))
        assertEquals(13, store.rows.size)
        assertEquals((13L downTo 5L).toList(), model.snapshot().finalized.map { it.sequence })
        assertTrue(store.rows.values.all { it.text == "반복" })
    }

    @Test fun stopAndModelRestartRetainTextWithDatesAndSessionOrderAndRejectLateCallbacks() {
        val store = FakeStore()
        var time = 100L
        val model = RecentUtterances(store) { time }
        assertFalse(model.snapshot().active)
        val old = model.start()
        time = 110
        (0L..11L).forEach { assertTrue(model.appendFinal(old, it, "Previous $it.")) }
        model.updateInterim(old, 12, "Unfinished")
        assertTrue(model.stop(old))
        assertFalse(model.snapshot().active)
        assertNull(model.snapshot().interim)
        assertEquals(12, store.rows.size)
        assertFalse(model.appendFinal(old, 12, "late after stop"))
        assertFalse(model.updateInterim(old, 13, "late interim"))

        time = 200
        val recreated = RecentUtterances(store) { time }
        assertEquals("Previous 11.", recreated.snapshot().finalized.first().text)
        val fresh = recreated.start()
        assertFalse(recreated.stop(old))
        assertFalse(recreated.appendFinal(old, 100, "old session delivered after restart"))
        time = 190 // Clock changes do not reorder the append history.
        assertTrue(recreated.appendFinal(fresh, 0, "Fresh."))
        val displayed = recreated.snapshot().finalized
        assertEquals("Fresh.", displayed.first().text)
        assertEquals(200L, displayed.first().session.startedAtEpochMillis)
        assertEquals(190L, displayed.first().finalizedAtEpochMillis)
        assertEquals(100L, displayed[1].session.startedAtEpochMillis)
        assertEquals(13, store.rows.size)
        assertFalse(store.rows.values.any { it.text == "Unfinished" })
    }

    @Test fun explicitDeleteCanRemoveOneSessionOrAllWithoutRevivingLateResults() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val older = model.start()
        assertTrue(model.appendFinal(older, 0, "keep temporarily"))
        assertTrue(model.stop(older))
        val active = model.start()
        (0L..11L).forEach { assertTrue(model.appendFinal(active, it, "delete $it")) }
        model.updateInterim(active, 12, "discard")
        model.deleteSession(active.record.id)
        assertFalse(model.snapshot().active)
        assertNull(model.snapshot().interim)
        assertFalse(model.appendFinal(active, 12, "late"))
        assertEquals(listOf("keep temporarily"), store.rows.values.map { it.text })
        model.deleteAll()
        assertTrue(model.snapshot().finalized.isEmpty())
        assertTrue(store.rows.isEmpty())
        assertTrue(model.start().record.id > active.record.id)
    }

    @Test fun lateButPreviouslyUnseenFinalInTheSameSessionIsNotLost() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val active = model.start()
        assertTrue(model.appendFinal(active, 2, "newer first"))
        assertTrue(model.appendFinal(active, 1, "earlier delivered later"))
        assertFalse(model.appendFinal(active, 1, "duplicate"))
        assertFalse(model.updateInterim(active, 2, "outdated interim"))
        assertEquals(2, store.rows.size)
        assertEquals(listOf(1L, 2L), model.snapshot().finalized.map { it.sequence })
    }

    @Test fun failedWriteIsNotReportedAsSavedAndSameSequenceCanBeRetried() {
        val store = FakeStore()
        val model = RecentUtterances(store)
        val now = model.start()
        store.failWrite = true
        assertThrows(IOException::class.java) { model.appendFinal(now, 0, "retry") }
        assertTrue(model.snapshot().finalized.isEmpty())
        store.failWrite = false
        assertTrue(model.appendFinal(now, 0, "retry"))
        assertEquals("retry", model.snapshot().finalized.single().text)
    }

    @Test fun snapshotsAreIndependentAndRedactFinalAndInterimInDiagnosticStrings() {
        val model = RecentUtterances(FakeStore())
        val session = model.start()
        model.appendFinal(session, 1, "fixture_private_text")
        model.updateInterim(session, 2, "fixture_interim")
        val view = model.snapshot()
        assertFalse(view.toString().contains("fixture_private_text"))
        assertFalse(view.toString().contains("fixture_interim"))
        model.appendFinal(session, 2, "later")
        assertEquals(listOf(1L), view.finalized.map { it.sequence })
        assertEquals(listOf(2L, 1L), model.snapshot().finalized.map { it.sequence })
    }
}

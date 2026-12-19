package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

/** In-process assembly proof. The store below is a fake; Android SQLite is separately compiled. */
class LocalTranscriptionFoundationTest {
    private class FixtureStore : FinalTranscriptStore {
        private var id = 0L
        val rows = linkedMapOf<Pair<Long, Long>, FinalTranscriptStore.Final>()
        override fun beginSession(startedAtEpochMillis: Long) =
            FinalTranscriptStore.Session(++id, startedAtEpochMillis)
        override fun append(final: FinalTranscriptStore.Final) =
            rows.putIfAbsent(final.session.id to final.sequence, final) == null
        override fun recentFinals(limit: Int) = rows.values.toList().asReversed().take(limit)
        override fun deleteSession(sessionId: Long) { rows.keys.removeAll { it.first == sessionId } }
        override fun deleteAll() { rows.clear() }
    }

    private fun imeRows(snapshot: RecentUtterances.Snapshot) = snapshot.finalized.map {
        CaptionImeInsertion.Row(CaptionImeInsertion.RowId(it.session.id, it.sequence), it.text)
    }

    @Test fun framesComposeToStoredFinalsLatestNineAndExplicitlySelectedImeText() {
        val store = FixtureStore()
        val transcript = RecentUtterances(store) { 100 }
        val session = transcript.start()
        var frame = 0L
        val reader = object : LocalPcmTranscriptionBridge.Reader {
            override fun readInto(samples: ShortArray): Int =
                if (frame >= 14) -1 else { samples[0] = 1; 1 }
            override fun cancelRead() = Unit
            override fun close() = Unit
        }
        val decoder = object : LocalPcmTranscriptionBridge.Decoder {
            override fun accept(samples: ShortArray, sampleCount: Int, sampleRateHz: Int):
                LocalPcmTranscriptionBridge.Segment {
                val index = frame++
                return when (index) {
                    0L -> LocalPcmTranscriptionBridge.Segment(1, "unfinished example", false)
                    13L -> LocalPcmTranscriptionBridge.Segment(13, "volatile tail", false)
                    else -> LocalPcmTranscriptionBridge.Segment(index, "SDK 작업 $index", true)
                }
            }
            override fun close() = Unit
        }
        var insertCalls = 0
        val pipeline = LocalPcmTranscriptionBridge(reader, decoder, { segment ->
            if (segment.isFinal) {
                assertTrue(transcript.appendFinal(session, segment.sequence, segment.text))
            } else {
                assertTrue(transcript.updateInterim(session, segment.sequence, segment.text))
            }
        }, 100) { 0 }
        assertEquals(LocalPcmTranscriptionBridge.End.END_OF_INPUT, pipeline.run().end)
        assertEquals(0, insertCalls)
        assertEquals(12, store.rows.size)
        assertEquals("volatile tail", transcript.snapshot().interim!!.text)
        assertTrue(transcript.stop(session))
        assertFalse(transcript.appendFinal(session, 14, "late result"))
        val restored = RecentUtterances(store) { 200 }
        assertNull(restored.snapshot().interim)
        val rows = imeRows(restored.snapshot())
        assertEquals((12L downTo 4L).toList(), rows.map { it.id.sequence })
        assertFalse(store.rows.values.any { it.text == "volatile tail" || it.text == "late result" })
        val lease = CaptionImeInsertion.EditorLease(1, "fixture.editor", 2, Any())
        val editor = CaptionImeInsertion.Editor(lease, CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT,
            visible = true, unlocked = true, privateHint = false, selectionOrComposition = false)
        val insert: (String) -> Boolean = { text ->
            assertEquals("SDK 작업 12", text)
            insertCalls++
            true
        }
        assertFalse(CaptionImeInsertion.insert(true, null, editor, rows, insert))
        val selected = CaptionImeInsertion.Choice(lease, rows.first().id)
        assertFalse(CaptionImeInsertion.insert(true, selected,
            editor.copy(kind = CaptionImeInsertion.Kind.PASSWORD), rows, insert))
        assertFalse(CaptionImeInsertion.insert(true, selected,
            editor.copy(lease = lease.copy(generation = 2)), rows, insert))
        assertEquals(0, insertCalls)
        assertTrue(CaptionImeInsertion.insert(true, selected, editor, rows, insert))
        assertEquals(1, insertCalls)
    }

    @Test fun explicitDeletionRevokesRenderedFinalEvenWithUnchangedEditorLease() {
        val store = FixtureStore()
        val model = RecentUtterances(store)
        val session = model.start()
        assertTrue(model.appendFinal(session, 0, "fixture row"))
        val existing = imeRows(model.snapshot()).single()
        val lease = CaptionImeInsertion.EditorLease(1, "fixture.editor", 1, Any())
        val editor = CaptionImeInsertion.Editor(lease, CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT,
            visible = true, unlocked = true, privateHint = false, selectionOrComposition = false)
        val choice = CaptionImeInsertion.Choice(lease, existing.id)
        model.deleteAll()
        assertTrue(store.rows.isEmpty())
        assertFalse(model.appendFinal(session, 1, "late"))
        assertFalse(CaptionImeInsertion.insert(true, choice, editor, imeRows(model.snapshot())) {
            fail("deleted row must not reach the editor")
            true
        })
    }
}

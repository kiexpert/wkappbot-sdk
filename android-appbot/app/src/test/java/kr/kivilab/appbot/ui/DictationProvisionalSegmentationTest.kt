package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationProvisionalSegmentationTest {
    private val voice = ShortArray(320) { 1400 }
    private val silence = ShortArray(320)
    private class Fixture : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
        override fun reset() = Unit
    }

    @Test fun actualTimingCueSplitsDisplayButNotEvidenceOrEndpoint() {
        val updates = mutableListOf<DictationLiveProgress?>()
        var endpoints = 0
        val worker = BoundedOfflineUtterance(Fixture(), { _,_ ->
            endpoints++
            OfflineDictationPipeline.Observation.Endpoint("테스트", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, null, onProgress = { updates.add(it) }) // No live decoder: cadence must still reach the display.
        val raw = LiveAcousticShorthand()
        fun feed(frame: ShortArray, count: Int) {
            repeat(count) {
                raw.offer(frame)
                assertSame(OfflineDictationPipeline.Observation.None, worker.acceptPcm16(frame,320))
            }
        }
        feed(voice,4); feed(silence,2); feed(voice,6) // Actual pulse pair: 120ms.
        feed(silence,2); feed(voice,6) // Short gaps must not create candidate cuts.
        assertTrue(updates.filterNotNull().all { it.candidateBreaks.isEmpty() })
        assertTrue(updates.filterNotNull().any { it.estimatedSyllableFrames != null })
        feed(silence,8); feed(voice,12)
        val first = checkNotNull(updates.last())
        assertEquals(1,first.candidateBreaks.size)
        assertEquals(raw.snapshot(),first.shorthand)
        assertTrue(checkNotNull(DictationChatPresentation.displayAcoustic(first)).contains(" ? ="))
        feed(silence,8); feed(voice,12)
        val second = checkNotNull(updates.last())
        assertEquals(2,second.candidateBreaks.size)
        assertEquals(raw.snapshot(),second.shorthand)
        assertEquals(0,endpoints)
        repeat(31) { assertSame(OfflineDictationPipeline.Observation.None,worker.acceptPcm16(silence,320)) }
        val final = worker.acceptPcm16(silence,320) as OfflineDictationPipeline.Observation.Endpoint
        assertEquals("테스트",final.text)
        assertEquals("테스트.",DictationChatPresentation.confirmed(final.text, finalizedSentence = true).text)
        assertEquals("테스트",DictationChatPresentation.confirmed(final.text).text)
        assertEquals("테스트?",DictationChatPresentation.confirmed("테스트?", finalizedSentence = true).text)
        assertEquals(1,endpoints)
        assertNull(updates.last())
        val nextSlot = DictationLiveRows.Snapshot(emptyList(),null,true).renderRows().single()
        assertEquals("live:unclassified",nextSlot.key)
        assertEquals("언논 1 : ",DictationChatPresentation.pending(nextSlot.progress).prefix)
        assertFalse(nextSlot.hasText)
        worker.acceptPcm16(voice,320)
        assertTrue(checkNotNull(updates.last()).candidateBreaks.isEmpty())
        worker.reset()
        assertNull(updates.last())
        assertEquals(1,endpoints) // Cancellation is not a sentence final.
    }

    @Test fun boundedDisplayDoesNotLoseProducerEvidenceOrInventBoundary() {
        val raw = "▁".repeat(35)
        val without = DictationLiveProgress.collecting(175,raw)
        assertEquals("▁".repeat(12),CompactAcousticDisplayCodec.decode(
            checkNotNull(DictationChatPresentation.displayAcoustic(without))))
        assertEquals(35,without.shorthand.length)
        val withCue = without.copy(candidateBreaks = listOf(20))
        val chunks = checkNotNull(DictationChatPresentation.displayAcoustic(withCue)).split(" ? =")
        assertEquals(2,chunks.size)
        assertEquals(listOf("▁".repeat(12),"▁".repeat(12)),chunks.map(CompactAcousticDisplayCodec::decode))
        assertEquals(raw,withCue.shorthand)
        // A false/uncertain timing cue never confirms text or creates another row.
        assertTrue(withCue.candidateBreaks.isNotEmpty())
        assertNull(DictationChatPresentation.displayAcoustic(withCue.copy(shorthand = "!" + raw)))
    }

    @Test fun anonymousIdentityIsStableAcrossUnknownAcousticWaitingAndText() {
        val unknown = DictationLiveProgress.unclassified("▁")
        val active = DictationLiveRows.SourceState.ACTIVE
        val view = LocalCaptionPreview.View("","")
        val a = DictationLiveRows.Row(null,view,unknown,active)
        val b = a.copy(progress = null)
        val c = a.copy(view = LocalCaptionPreview.View("","실제 부분"),progress = DictationLiveProgress.collecting(5,"▁"))
        assertEquals(listOf("live:unclassified"),listOf(a,b,c).map { it.key }.distinct())
        assertEquals("언논 1 : =",DictationChatPresentation.pending(unknown).prefix)
        assertEquals("언논 1 : ",DictationChatPresentation.pending(null).prefix)
        assertEquals("언논 1 : ",DictationChatPresentation.live(c).prefix)
        assertEquals(DictationChatPresentation.State.UNCLASSIFIED,DictationChatPresentation.pending(unknown).state)
        assertEquals("AQ",DictationChatPresentation.attachedAcoustic(c))
    }

    @Test fun unassignedTailNeverOverwritesActualSourceAndRelocatesOnlyOnProviderEvidence() {
        val active = DictationLiveRows.SourceState.ACTIVE
        val a = DictationLiveRows.Row("a",LocalCaptionPreview.View("첫째",""),sourceState = active,
            trackId = "a",speakerLabel = "화자 1")
        val b = DictationLiveRows.Row("b",LocalCaptionPreview.View("둘째",""),sourceState = active,
            trackId = "b",speakerLabel = "화자 2")
        val progress = DictationLiveProgress.unclassified("▁")
        val unknown = DictationLiveRows.Row(null,LocalCaptionPreview.View("",""),progress,active,trackId = "c")
        val snapshot = DictationLiveRows.Snapshot(listOf(a,b,unknown),null,true)
        assertEquals(listOf(a,b,unknown),snapshot.renderRows())
        assertEquals(listOf(a,b),snapshot.presentationRows())
        assertEquals("live:source:b",snapshot.unassignedTail()?.hostKey)
        assertEquals(progress,snapshot.unassignedTail()?.progress)
        assertNull(b.progress)
        assertEquals("둘째",DictationChatPresentation.live(b).text)
        val attributed = unknown.copy(streamId = "c",speakerLabel = "화자 3")
        val after = snapshot.copy(rows = listOf(a,b,unknown,attributed))
        assertNull(after.unassignedTail())
        assertEquals(listOf(a,b,attributed),after.presentationRows())
    }

    @Test fun acousticSegmentsStaySourceLocal() {
        val raw = LiveAcousticShorthand()
        val other = LiveAcousticShorthand()
        repeat(5) { raw.offer(voice); other.offer(voice) }
        raw.markCandidateBoundary()
        repeat(5) { raw.offer(voice); other.offer(voice) }
        val a = DictationLiveProgress.collecting(10,raw.snapshot(),raw.boundaries())
        val b = DictationLiveProgress.collecting(10,other.snapshot(),other.boundaries())
        assertTrue(checkNotNull(DictationChatPresentation.displayAcoustic(a)).contains("?"))
        assertFalse(checkNotNull(DictationChatPresentation.displayAcoustic(b)).contains("?"))
        raw.clear()
        assertTrue(raw.boundaries().isEmpty())
        assertTrue(other.boundaries().isEmpty())
        assertEquals("▃▃",other.snapshot())
    }
}

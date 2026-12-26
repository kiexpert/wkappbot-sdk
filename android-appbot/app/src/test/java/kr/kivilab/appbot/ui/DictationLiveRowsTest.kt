package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationLiveRowsTest {
    private fun row(stream: String?, stable: String, tentative: String = "") =
        DictationLiveRows.Row(stream, LocalCaptionPreview.View(stable, tentative))

    @Test fun actualConcurrentCaptureAndWorkerStageAreIndependent() {
        val timing = DictationWorkerTiming()
        val stages = DictationLiveRows.RunningStage.entries
        assertTrue(DictationLiveRows.runningStages(null, false, timing.activeStage()).isEmpty())
        timing.measure(DictationWorkerTiming.Stage.LEXICAL_ASR, 320, { true }) {
            assertEquals(listOf(stages[0], stages[1]), DictationLiveRows.runningStages(null, true, timing.activeStage()))
        }
        timing.measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, 320, { true }) {
            assertEquals(listOf(stages[0], stages[2]), DictationLiveRows.runningStages(null, true, timing.activeStage()))
        }
        assertNull(timing.activeStage())
        assertTrue(DictationLiveRows.runningStages(DictationLiveProgress.decoding(320), false, timing.activeStage()).isEmpty())
    }

    @Test fun actualWorkClearsOnFailureAndRouteOrStopInvalidation() {
        val timing = DictationWorkerTiming()
        var current = true
        try {
            timing.measure(DictationWorkerTiming.Stage.PLAIN_ASR, 320, { current }) {
                assertEquals(DictationWorkerTiming.Stage.PLAIN_ASR, timing.activeStage())
                current = false
                assertNull(timing.activeStage())
                error("cancel fixture")
            }
            fail()
        } catch (_: IllegalStateException) {}
        assertNull(timing.activeStage())
        timing.measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, 320, { false }) {
            assertNull(timing.activeStage())
        }
    }

    @Test fun oldCompletionCannotClearNewOperation() {
        val timing = DictationWorkerTiming()
        val oldEntered = java.util.concurrent.CountDownLatch(1)
        val oldFinish = java.util.concurrent.CountDownLatch(1)
        val newEntered = java.util.concurrent.CountDownLatch(1)
        val newFinish = java.util.concurrent.CountDownLatch(1)
        val epoch = java.util.concurrent.atomic.AtomicInteger(1)
        val old = Thread { timing.measure(DictationWorkerTiming.Stage.PLAIN_ASR, 320, { epoch.get()==1 }) {
            oldEntered.countDown(); check(oldFinish.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } }
        val newer = Thread { timing.measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, 320, { epoch.get()==2 }) {
            newEntered.countDown(); check(newFinish.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } }
        old.start()
        try {
            assertTrue(oldEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            epoch.set(2)
            assertNull(timing.activeStage())
            newer.start()
            assertTrue(newEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            oldFinish.countDown(); old.join(5000)
            assertEquals(DictationWorkerTiming.Stage.ACOUSTIC_HINT, timing.activeStage())
        } finally { oldFinish.countDown(); newFinish.countDown(); old.join(5000); newer.join(5000) }
        assertNull(timing.activeStage())
    }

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

    @Test fun anonymousCurrentSlotStaysKeyedAcrossActualProgressAndTextWithoutQueueMixing() {
        val current = DictationLiveRows.Snapshot(emptyList(), DictationLiveProgress.collecting(5, "▁"), true)
        val first = current.renderRows().single()
        assertEquals("live:unclassified", first.key)
        val partial = current.copy(rows = listOf(row(null, "partial"))).renderRows().single()
        assertEquals(first.key, partial.key)
        assertEquals("partial", DictationChatPresentation.live(partial).text)
        assertNull(partial.progress)
        assertNull(DictationChatPresentation.attachedAcoustic(partial))
        assertEquals(first.key, current.copy(progress = null).renderRows().single().key)
        assertTrue(current.copy(progress = null, captureActive = false).renderRows().isEmpty())
    }

    @Test fun genuineSourceEvidenceOnlyFollowsTheSourceItsProducerAttached() {
        val progress = DictationLiveProgress.collecting(5, "▁")
        val active = DictationLiveRows.SourceState.ACTIVE
        val a = row("source-a", "partial").copy(progress = progress, sourceState = active)
        val b = row("source-b", "other").copy(sourceState = active)
        val current = DictationLiveRows.Snapshot(listOf(a,b), progress, true)
        assertEquals("AQ", DictationChatPresentation.attachedAcoustic(current.renderRows()[0]))
        assertNull(DictationChatPresentation.attachedAcoustic(current.renderRows()[1]))
        val ended = a.copy(sourceState = DictationLiveRows.SourceState.ENDED)
        assertEquals(listOf(b), current.copy(rows = listOf(a,b,ended)).renderRows())
        assertEquals(listOf(b), current.copy(rows = listOf(b)).renderRows())
        assertNull(DictationChatPresentation.attachedAcoustic(a.copy(progress = DictationLiveProgress.unclassified("▂"))))
    }

    @Test fun longTextAndTentativeSuffixAreNotTruncatedInProjection() {
        val text = "한국어 English ".repeat(120)
        val a = row("A", text, " suffix")
        assertEquals(a, DictationLiveRows.project(listOf(a)).single())
    }

    @Test fun genuineTrackCanMoveFromProvisionalToConfirmedSpeakerWithoutDuplicating() {
        val active = DictationLiveRows.SourceState.ACTIVE
        val pending = DictationLiveRows.Row(null, LocalCaptionPreview.View("", ""),
            DictationLiveProgress.collecting(5, "▁"), active,
            trackId = "real-track", provisionalStreamId = "speaker-a", speakerLabel = "화자 3")
        val other = row("speaker-c", "다른 사람")
        assertEquals("live:source:speaker-a", DictationLiveRows.project(listOf(pending)).single().key)
        assertEquals("화자 3? : =", DictationChatPresentation.pending(pending.progress,pending.displaySpeakerLabel()).prefix)
        val confirmed = pending.copy(streamId = "speaker-b",
            view = LocalCaptionPreview.View("확인", ""), provisionalStreamId = null)
        val rows = DictationLiveRows.project(listOf(pending, other, confirmed))
        assertEquals(listOf("live:source:speaker-c", "live:source:speaker-b"), rows.map { it.key })
        assertEquals("확인", rows.last().view.stable)
        assertEquals("화자 3 : ", DictationChatPresentation.live(rows.last()).prefix)
        assertEquals("화자 3 : ", DictationChatPresentation.pending(null, rows.last().displaySpeakerLabel()).prefix)
        assertNull(rows.find { it.key == "live:source:speaker-a" })
    }

    @Test fun provisionalAssociationRequiresGenuineTrackAndEndingOneTrackDoesNotRemoveAnother() {
        val active = DictationLiveRows.SourceState.ACTIVE
        val bad = DictationLiveRows.Row(null, LocalCaptionPreview.View("아님",""),
            sourceState = active, provisionalStreamId = "guessed")
        assertTrue(DictationLiveRows.project(listOf(bad)).isEmpty())
        val a = row("speaker-a","첫").copy(trackId = "track-a", sourceState = active)
        val b = row("speaker-a","둘").copy(trackId = "track-b", sourceState = active)
        val ended = a.copy(sourceState = DictationLiveRows.SourceState.ENDED)
        assertEquals(listOf(b), DictationLiveRows.project(listOf(a,b,ended)))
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

    @Test fun genuineUnknownHintGetsStableAliasNotNoiseOrEveryEndpoint() {
        val aliases = DictationLiveRows.UnknownAliases()
        val active = DictationLiveRows.SourceState.ACTIVE
        val empty = LocalCaptionPreview.View("", "")
        val primary = DictationLiveRows.Row(null, LocalCaptionPreview.View("첫 문장", ""), sourceState=active)
        fun labels(rows: List<DictationLiveRows.Row>) = rows.map { it.displaySpeakerLabel() }
        assertEquals(listOf("언논 1"),labels(aliases.project(DictationLiveRows.Snapshot(listOf(primary),null))))
        val candidate = DictationLiveRows.Row(null, empty, DictationLiveProgress.collecting(5,"▁"),
            active, trackId="candidate-track", speakerCandidate=true)
        val noise = DictationLiveRows.Row(null, empty, DictationLiveProgress.unclassified("▂"),
            active, trackId="noise-track")
        // Genuine hint produces another line; generic unclassified noise is not a
        // physical speaker and must not overwrite the primary/confirmed candidate.
        val snapshot = DictationLiveRows.Snapshot(listOf(primary,candidate,noise),null)
        val shown = aliases.project(snapshot)
        assertEquals(listOf("언논 1","언논 2"),labels(shown))
        assertEquals(2,shown.map { it.key }.distinct().size)
        assertEquals("첫 문장",shown.first().view.stable)
        assertEquals(candidate.key,snapshot.unassignedTail()?.hostKey)
        assertEquals(listOf("언논 1"),labels(aliases.project(snapshot.copy(rows=listOf(primary,noise)))))
        assertEquals(primary.key,snapshot.copy(rows=listOf(primary,noise)).unassignedTail()?.hostKey)
        assertEquals(listOf("언논 1","언논 2"),labels(aliases.project(snapshot.copy(rows=listOf(primary,candidate,noise.copy(progress=null))))))
        val gap = candidate.copy(progress=null)
        assertEquals(listOf("언논 1","언논 2"),labels(aliases.project(snapshot.copy(rows=listOf(primary,gap)))))
        val moved = candidate.copy(provisionalStreamId="actual-hint-source",progress=null)
        assertEquals(listOf("언논 1","언논 2"),labels(aliases.project(snapshot.copy(rows=listOf(primary,candidate,moved)))))
        val confirmed = moved.copy(streamId="confirmed-source")
        assertEquals(listOf("언논 1","언논 2"),labels(aliases.project(snapshot.copy(rows=listOf(primary,moved,confirmed)))))
        // Endpoint is a new utterance on the same route, not a new person.
        assertEquals(listOf("언논 1"),labels(aliases.project(DictationLiveRows.Snapshot(emptyList(),null,captureActive=true))))
        assertEquals(listOf("언논 1"),labels(aliases.project(DictationLiveRows.Snapshot(listOf(primary.copy(view=LocalCaptionPreview.View("다음 문장",""))),null))))
        assertTrue(aliases.project(null).isEmpty())
        assertEquals(listOf("언논 1"),labels(aliases.project(DictationLiveRows.Snapshot(listOf(candidate),null))))
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class SingleRouteLivePresentationTest {
    @Test fun aFinalSentenceKeepsEachWordsLaneWhenTheWordCountMatches() {
        val p = SingleRouteLivePresentation<String>()
        val live = listOf(LiveWord("안녕", false, LiveWordLane.LEFT, 1), LiveWord("하세요", false, LiveWordLane.RIGHT, 1))
        p.hold("k", "route", LocalCaptionPreview.View("", "안녕 하세요", live))
        p.finalized("k", "안녕 하세요")
        assertEquals(listOf(LiveWordLane.LEFT, LiveWordLane.RIGHT), p.held().single().second.view.words.map { it.lane })
        p.finalized("k", "안녕")
        assertEquals(listOf(LiveWordLane.CENTER), p.held().single().second.view.words.map { it.lane })
    }

    private fun spoken(p: SingleRouteLivePresentation<String>, frames: Int = 10) =
        p.progress("route", DictationLiveProgress.collecting(frames, "", emptyList(), null))
    private fun late(vararg t: String) = OfflineDictationPipeline.Observation.Partial(t.joinToString(" "), t.map { LiveWord(it, false) })
    private fun SingleRouteLivePresentation<String>.texts() = held().map { (_, r) -> r.view.stable + r.view.tentative }

    @Test fun lateWordsGiveAWordlessSentenceItsRowButNeverTheNextOne() {
        val p = SingleRouteLivePresentation<String>()
        spoken(p)
        val tell = p.lateWords()
        p.progress("route", null)
        p.hold("k", "route", null)
        assertTrue(p.held().isEmpty())
        spoken(p)
        tell(late("늦은", "말"))
        assertEquals(listOf("늦은 말"), p.texts())
        assertEquals(1L, p.held().single().second.utteranceOrdinal)
        assertNull("the next utterance stays empty", p.current()?.view)
    }

    @Test fun lateWordsThatComeBeforeTheHoldAreKeptForIt() {
        val p = SingleRouteLivePresentation<String>()
        spoken(p)
        val tell = p.lateWords()
        tell(late("늦은", "말"))
        p.progress("route", null)
        p.hold("k", "route", null)
        assertEquals(listOf("늦은 말"), p.texts())
    }

    @Test fun waitingTextGivesTheRowsLiveWordsLateOnesIncludedUntilAFinalReplacesThem() {
        val p = SingleRouteLivePresentation<String>()
        spoken(p)
        val tell = p.lateWords()
        p.progress("route", null)
        p.hold("k", "route", LocalCaptionPreview.View("live", "", listOf(LiveWord("live", true))))
        assertEquals("live", p.waitingText("k"))
        tell(late("live", "꼬리", "말")) // the whole utterance as the window read returns it at the end
        assertEquals("live 꼬리 말", p.waitingText("k"))
        p.finalized("k", "live 꼬리 말입니다")
        assertEquals("live 꼬리 말입니다", p.waitingText("k"))
        p.release("k")
        assertNull(p.waitingText("k"))
        assertNull(p.waitingText("unknown"))
    }

    @Test fun waitingTextIsNullForARowWithNothingShown() {
        val p = SingleRouteLivePresentation<String>()
        spoken(p)
        p.progress("route", null)
        p.hold("k", "route", null)
        assertNull(p.waitingText("k"))
    }

    @Test fun lateWordsNeverReplaceAFinalTextAndDoNothingAfterItsRelease() {
        val p = SingleRouteLivePresentation<String>()
        spoken(p)
        val tell = p.lateWords()
        p.progress("route", null)
        p.hold("k", "route", LocalCaptionPreview.View("", "늦은", listOf(LiveWord("늦은", false))))
        p.finalized("k", "늦은 말입니다")
        tell(late("늦은", "말"))
        assertEquals(listOf("늦은 말입니다"), p.texts())
        p.release("k")
        tell(late("늦은", "말"))
        assertTrue(p.held().isEmpty())
    }

    @Test fun anUtteranceWithoutAReadyStreamIsCounted() {
        val stats = DictationLiveStats().also { it.start() }
        val absent = object : LiveWordStream {
            override fun begin() = false
            override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? = null
            override val failed = false
            override fun reset() = Unit
        }
        assertFalse(CountedLiveWordStream(absent, stats).begin())
        assertEquals(1L, stats.snapshot().streamsNotBegun)
        assertEquals(0L, stats.snapshot().streamsBegun)
    }

    @Test fun actualPipelineFirstVadRowPrecedesWordsAndEndpointThenNewUtterance() {
        val saved = mutableListOf<String>()
        val results = OfflineDictationResults(sink = { _, _, _, text, _ ->
            saved.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val capture = checkNotNull(lifecycle.start(true, true, true, true))
        val display = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        var pcm = ShortArray(320)
        var calls = 0
        lateinit var graph: OfflineDictationPipeline
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame.first() != 0.toShort()
            override fun reset() = Unit
        }
        val recognizer = BoundedOfflineUtterance(detector, { _, _ ->
            val row = checkNotNull(display.current()?.row())
            assertEquals(DictationLiveProgress.Stage.DECODING, row.progress?.stage)
            assertEquals("첫째 문장", row.view.stable + row.view.tentative)
            OfflineDictationPipeline.Observation.Endpoint("첫째 문장 종료",
                OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, null, onProgress = { display.progress(graph.routeForPresentation(), it) },
            livePreview = LiveWordPreviewCadence({ _, _ ->
                if (++calls == 1) "첫째" else "첫째 문장"
            }, { true }, { 0 }))
        graph = OfflineDictationPipeline(results, lifecycle, capture, object : LocalPcmCapture.Source {
            override fun read(buffer: ShortArray): Int { pcm.copyInto(buffer); return pcm.size }
            override fun activeDeviceId(): Int = 9
            override fun close() = Unit
        }, { true }, recognizer)
        fun tick() {
            graph.advance()
            display.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
        }
        try {
            repeat(6) { tick() }
            assertNull(display.current()?.row()) // quiet frames cannot create speaker/utterance rows
            pcm = ShortArray(320) { 1400 }
            tick()
            val initial = checkNotNull(display.current()?.row())
            assertFalse(initial.hasText)
            assertNull(initial.streamId); assertFalse(initial.hasSpeakerHint)
            assertEquals("live:utterance:1", initial.key)
            assertEquals("언논 1", initial.displaySpeakerLabel())
            assertNotNull(DictationChatPresentation.displayAcoustic(checkNotNull(initial.progress)))
            val initialSnapshot = DictationLiveRows.Snapshot(listOf(initial), DictationLiveProgress.unclassified("▄"))
            assertSame(initial.progress, initialSnapshot.displayProgress())
            assertTrue(saved.isEmpty())
            repeat(139) { tick() }
            val first = checkNotNull(display.current()?.row())
            assertEquals(initial.key, first.key)
            assertEquals("첫째", first.view.stable + first.view.tentative)
            assertNotNull(DictationChatPresentation.attachedAcoustic(first))
            repeat(80) { tick() }
            val second = checkNotNull(display.current()?.row())
            assertEquals(initial.key, second.key)
            assertEquals("첫째 문장", second.view.stable + second.view.tentative)
            assertTrue(saved.isEmpty())
            pcm = ShortArray(320)
            repeat(32) { tick() }
            assertNull(display.current()?.row())
            assertEquals(listOf("첫째 문장 종료"), saved)
            pcm = ShortArray(320) { 1800 }
            tick()
            val next = checkNotNull(display.current()?.row())
            assertEquals("live:utterance:2", next.key)
            assertEquals(initial.displaySpeakerLabel(), next.displaySpeakerLabel())
            assertFalse(next.hasText)
            assertEquals(listOf("첫째 문장 종료"), saved)
        } finally { graph.close(); display.stop() }
    }

    @Test fun actualCaptureIngressBeforeVadIsNeutralAndCannotReplaceCollecting() {
        val ingress = DictationLiveProgress.unclassified("▂")
        val fallback = DictationLiveRows.selectProgress(null, false) { ingress }
        val neutral = DictationLiveRows.Snapshot(emptyList(), fallback, true).renderRows().single()
        assertEquals("live:unclassified", neutral.key)
        assertNull(neutral.utteranceOrdinal)
        assertFalse(neutral.hasSpeakerHint)
        val accepted = DictationLiveProgress.collecting(1, "▃")
        assertSame(accepted, DictationLiveRows.selectProgress(accepted, true) { ingress })
        assertNull(DictationLiveRows.selectProgress(null, false) { accepted })
    }

    @Test fun noOpAdvancePreservesSnapshotIdentityAndRealChangeRetiresIt() {
        val display = SingleRouteLivePresentation<Any>()
        val route = Any()
        val firstProgress = DictationLiveProgress.collecting(1, "▃")
        display.progress(route, firstProgress)
        val first = checkNotNull(display.current())
        repeat(10) { display.advanced(route, null); display.progress(route, firstProgress.copy()) }
        assertSame(first, display.current()); assertTrue(display.isCurrent(first))
        display.advanced(route, route to LocalCaptionPreview.View("", "첫째"))
        val preview = checkNotNull(display.current())
        assertFalse(display.isCurrent(first)); assertTrue(display.isCurrent(preview))
        display.progress(route, null)
        assertFalse(display.isCurrent(preview))
        display.progress(route, firstProgress)
        assertFalse(display.isCurrent(preview))
        display.stop()
        assertFalse(display.isCurrent(null))
    }

    @Test fun unclassifiedNoiseAndStalePreviewCannotCreateOrRelocatePhysicalSpeaker() {
        val display = SingleRouteLivePresentation<Any>()
        val route = Any()
        display.progress(route, DictationLiveProgress.unclassified("▂"))
        assertNull(display.current()?.row())
        display.progress(route, DictationLiveProgress.collecting(1, "▂"))
        val first = checkNotNull(display.current()?.row())
        display.progress(route, null)
        display.advanced(route, route to LocalCaptionPreview.View("", "old"))
        assertNull(display.current()?.row())
        val nextRoute = Any()
        display.progress(nextRoute, DictationLiveProgress.collecting(1, "▃"))
        display.advanced(nextRoute, route to LocalCaptionPreview.View("", "old"))
        val second = checkNotNull(display.current()?.row())
        assertNotEquals(first.key, second.key)
        assertFalse(second.hasText); assertFalse(second.hasSpeakerHint)
        display.stop()
        display.progress(nextRoute, DictationLiveProgress.collecting(2, "▄"))
        display.advanced(nextRoute, nextRoute to LocalCaptionPreview.View("", "late"))
        assertNull(display.current())
    }
}

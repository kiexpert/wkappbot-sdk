package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class LiveWordStreamTest {
    private fun tok(vararg pairs: Pair<Float, String>) = pairs.map { StreamingAsr.Token(it.first, it.second) }
    private val mono: (Int, Int) -> List<Float> = { _, _ -> emptyList() }

    @Test fun wordsAppendAndOnlyTheMatchedPrefixIsStable() {
        val r = LiveWordDeltaReducer()
        assertEquals(listOf("지하"), r.update(tok(0f to "▁지", 0.1f to "하"), 20, mono)!!.map { it.text })
        val second = r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리"), 40, mono)!!
        assertEquals(listOf("지하철", "다리"), second.map { it.text })
        assertEquals(listOf(false, false), second.map { it.stable })
        val third = r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리", 0.6f to "를"), 50, mono)!!
        assertEquals(listOf(true, false), third.map { it.stable })
    }

    @Test fun theTailIsRewrittenAndAnUnchangedUpdateIsSilent() {
        val r = LiveWordDeltaReducer()
        r.update(tok(0f to " 큰", 0.3f to " 실"), 20, mono)
        val rewritten = r.update(tok(0f to " 큰", 0.3f to " 실수"), 25, mono)!!
        assertEquals(listOf("큰", "실수"), rewritten.map { it.text })
        assertEquals(listOf(true, false), rewritten.map { it.stable })
        assertNull(r.update(tok(0f to " 큰", 0.3f to " 실수"), 30, mono))
        assertNull(r.update(emptyList(), 35, mono))
    }

    @Test fun aShorterDuplicateRevisionDoesNotDemoteWordsAlreadyStable() {
        val r = LiveWordDeltaReducer()
        r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리"), 20, mono)
        val full = r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리", 0.6f to "▁를"), 30, mono)!!
        assertEquals(listOf("지하철", "다리", "를"), full.map { it.text })
        assertEquals(listOf(true, true, false), full.map { it.stable })
        // A shorter duplicate of the same utterance repeats only the words already shown: no change, no demotion.
        assertNull(r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철"), 32, mono))
        // The next real revision still grows from the last accepted words, keeping their stable prefix.
        val next = r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리", 0.6f to "▁를", 0.8f to "▁먹"), 40, mono)!!
        assertEquals(listOf(true, true, true, false), next.map { it.stable })
    }

    @Test fun aShorterRevisionThatChangesEarlierWordsIsStillShown() {
        val r = LiveWordDeltaReducer()
        r.update(tok(0f to "▁지", 0.1f to "하", 0.2f to "철", 0.5f to "▁다리", 0.6f to "▁를"), 30, mono)
        val corrected = r.update(tok(0f to "▁지", 0.1f to "하", 0.5f to "▁다리"), 32, mono)!!
        assertEquals(listOf("지하", "다리"), corrected.map { it.text })
        assertEquals(listOf(false, false), corrected.map { it.stable })
    }

    @Test fun resetForgetsThePreviousUtterance() {
        val r = LiveWordDeltaReducer()
        r.update(tok(0f to " 안녕", 0.5f to " 하세요"), 40, mono)
        r.reset()
        assertEquals(listOf(false, false), r.update(tok(0f to " 안녕", 0.5f to " 하세요"), 40, mono)!!.map { it.stable })
    }

    private fun stereo(left: Int, right: Int) = ShortArray(640) { i ->
        ((if (i % 2 == 0) left else right) * if (i % 4 < 2) 1 else -1).toShort()
    }

    @Test fun syntheticStereoLandsInItsLane() {
        fun lane(left: Int, right: Int) = StereoLaneClassifier.lane(listOfNotNull(StereoLaneClassifier.balanceDb(stereo(left, right), 640)))
        assertEquals(LiveWordLane.LEFT, lane(8000, 2000))
        assertEquals(LiveWordLane.RIGHT, lane(2000, 8000))
        assertEquals(LiveWordLane.CENTER, lane(5000, 4600))
        assertNull(StereoLaneClassifier.balanceDb(stereo(0, 0), 640))
        assertEquals(LiveWordLane.CENTER, StereoLaneClassifier.lane(emptyList()))
    }

    @Test fun eachWordTakesTheLaneOfItsOwnFrames() {
        val balances = List(25) { 9f } + List(25) { -9f }
        val words = LiveWordDeltaReducer().update(tok(0f to " 왼", 0.5f to " 오"), 50) { a, b -> balances.subList(a, b) }!!
        assertEquals(listOf(LiveWordLane.LEFT, LiveWordLane.RIGHT), words.map { it.lane })
    }

    private class FakeAsr(private val flushed: List<StreamingAsr.Token> = emptyList(),
        private val script: (Int) -> List<StreamingAsr.Token>) : StreamingAsr {
        var fed = 0
        var resets = 0
        override fun finish() = flushed
        override fun feed(pcm: ShortArray, offset: Int, count: Int) = script(++fed)
        override fun reset() { resets++; fed = 0 }
    }

    private fun utterance(stream: LiveWordStream, whisper: MutableList<Int>): BoundedOfflineUtterance {
        var voiced = 0
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = voiced++ < 200
            override fun reset() { voiced = 0 }
        }
        return BoundedOfflineUtterance(detector, { _, _ ->
            OfflineDictationPipeline.Observation.Endpoint("확정", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, null, livePreview = LiveWordPreviewCadence({ _, n -> whisper.add(n); "위스퍼" }, { true }), liveStream = stream)
    }

    private fun run(u: BoundedOfflineUtterance, frames: Int) = (1..frames).map { u.acceptPcm16(ShortArray(320), 320) }

    @Test fun everyFrameReachesTheEngineAndTheEndpointStillDecides() {
        val asr = FakeAsr { n -> if (n < 10) emptyList() else tok(0f to " 안녕") }
        val whisper = mutableListOf<Int>()
        val out = run(utterance(StreamingLiveWords { asr }, whisper), 232)
        val partials = out.filterIsInstance<OfflineDictationPipeline.Observation.Partial>()
        assertEquals("안녕", partials.first().text)
        assertEquals(9, out.indexOfFirst { it is OfflineDictationPipeline.Observation.Partial })
        assertEquals("확정", out.filterIsInstance<OfflineDictationPipeline.Observation.Endpoint>().single().text)
        assertTrue("the whisper preview must not run beside the stream", whisper.isEmpty())
        assertTrue(asr.resets > 0)
    }

    @Test fun withoutAnEngineTheWhisperPreviewIsUnchanged() {
        val whisper = mutableListOf<Int>()
        val out = run(utterance(StreamingLiveWords { null }, whisper), 160)
        assertEquals(listOf(140 * 320), whisper)
        assertEquals("위스퍼", out.filterIsInstance<OfflineDictationPipeline.Observation.Partial>().single().text)
    }

    @Test fun aFailingEngineFallsBackToTheWhisperPreview() {
        val asr = FakeAsr { n -> if (n == 5) error("native") else emptyList() }
        val whisper = mutableListOf<Int>()
        run(utterance(StreamingLiveWords { asr }, whisper), 160)
        assertEquals(listOf(140 * 320), whisper)
    }

    private fun endOfShortUtterance(asr: FakeAsr): List<String> {
        val stream = StreamingLiveWords { asr }
        check(stream.begin())
        stream.frame(ShortArray(320), 0, 320, null)
        return listOfNotNull(stream.finish()?.text)
    }

    @Test fun theEndOfAnUtteranceShowsWhatTheFlushReads() {
        assertEquals(listOf("가"), endOfShortUtterance(FakeAsr(flushed = tok(0f to " 가")) { emptyList() }))
    }

    @Test fun aBlankResultStaysBlank() {
        assertTrue(endOfShortUtterance(FakeAsr { emptyList() }).isEmpty())
    }

    @Test fun wordsFoundAtTheEndAreHandedOverBeforeTheFinalDecode() {
        val order = mutableListOf<String>()
        var voiced = 0
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = voiced++ < 10
            override fun reset() { voiced = 0 }
        }
        val recognizer = BoundedOfflineUtterance(detector, { _, _ ->
            order.add("decode")
            OfflineDictationPipeline.Observation.Discard
        }, null, liveStream = StreamingLiveWords { FakeAsr(flushed = tok(0f to " 가")) { emptyList() } },
            onLiveTail = { order.add(it.text) })
        run(recognizer, 60)
        assertEquals(listOf("가", "decode"), order)
    }

    @Test fun thePreviewKeepsTheWordsAndSplitsAtTheStablePrefix() {
        val preview = LocalCaptionPreview()
        preview.start(1)
        val words = listOf(LiveWord("큰", true), LiveWord("실수", false))
        val view = preview.update(1, 0, "큰 실수", words)!!
        assertEquals("큰", view.stable)
        assertEquals(" 실수", view.tentative)
        assertEquals(words, view.words)
    }
}

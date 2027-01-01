package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whisper final vs whole-clip SenseVoice live words through the real final queue and archive seam.
 * Synthetic frames and string doubles only; no microphone, model or database. */
class DictationFusionPipelineTest {
    private class Source : LocalPcmCapture.Source {
        val frames = ConcurrentLinkedQueue<Short>()
        override val needsRestart = false
        override fun restartAfterDiscontinuity() = false
        override fun activeDeviceId(): Int? = 1
        override fun read(buffer: ShortArray): Int {
            val sample = frames.poll() ?: return 0
            buffer.fill(sample)
            return buffer.size
        }
        override fun close() {}
    }
    /** A live word stream that shows [text] on the first speech frame; [window] marks the whole-clip SenseVoice engine. */
    private class WindowLive(private val text: String, override val wholeClipWindow: Boolean,
        override val tailComplete: Boolean = true) : LiveWordStream {
        private var shown = false
        override fun begin(): Boolean { shown = false; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (shown || pcm[offset].toInt() == 0) return null
            shown = true
            return OfflineDictationPipeline.Observation.Partial(text)
        }
        override val failed = false
        override fun reset() {}
    }
    private class Fixture(private val liveText: String, window: Boolean = true, tailComplete: Boolean = true,
        private val whisperText: String, private val evidence: RetryDecoderEvidence?,
        private val withReview: Boolean = true, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<String>()
        val results = OfflineDictationResults({ _, _, _, text, _ ->
            rows.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        val review = WhisperReviewStore(nowMs)
        private val capture = if (withReview) {
            review.armNext(); review.begin { true }
        } else null
        val allowed = AtomicBoolean(true)
        val canary = DeferredReviewCanary(true, allowed::get, .55, review = capture, retainRetryPcm = false)
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { _, _ -> OfflineDictationPipeline.Observation.Discard },
                { _, _ -> OfflineWhisperSession.LexicalProbe(whisperText, evidence) },
                // Production wraps the streaming engine in CountedLiveWordStream; the flag must pass through the wrapper.
                liveStream = CountedLiveWordStream(WindowLive(liveText, window, tailComplete), stats),
                deferFinals = true, onProgress = { presentation.progress(route(), it) }),
            canary, asynchronousCapture = true, asyncFinals = true,
            onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onFinalText = presentation::finalized,
            onSubmitted = stats::submitted, onReason = stats::reason, onFusion = stats::fusion,
            liveTextNow = presentation::waitingText)
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        /** Ten speech frames then the 32 quiet frames that end the sentence; advances until its final is done. */
        fun runSentence() {
            repeat(10) { source.frames.add(100) }
            repeat(32) { source.frames.add(0) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (finals.get() == 0) {
                check(System.nanoTime() < deadline)
                graph.advance()
                presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
                Thread.sleep(1)
            }
        }
        fun counters(): JSONObject = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP, false,
            stats.snapshot(), emptyList(), 1, 0L)) { 1L }.getJSONObject("counters")
        override fun close() { canary.close(); graph.close() }
    }

    private val low = checkNotNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.12f, .18f, .22f, .3f)))
    private val doubt = checkNotNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.45f, .45f)))
    private val high = checkNotNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.9f, .85f, .8f)))

    @Test fun veryLowWhisperGivesWayToTheWholeClipSenseVoiceReading() {
        Fixture("가나다라마바사", whisperText = "간호다랑어 봐서", evidence = low).use { f ->
            f.runSentence()
            assertEquals(listOf("가나다라마바사"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(1L, s.senseVoiceWon)
            assertEquals(0L, s.whisperWon)
            assertEquals(0L, s.altPreserved)
            assertEquals(1L, s.finals) // an ordinary archived final, not the decode-failure fallback total
            assertEquals(0L, s.finalsFromLive)
            assertEquals(0L, s.droppedClips)
            assertTrue(f.review.snapshot().isEmpty()) // the switched row keeps no Whisper review metadata
            val c = f.counters()
            assertEquals(1L, c.getLong("sensevoice_won"))
            assertEquals(0L, c.getLong("whisper_won"))
            assertEquals(0L, c.getLong("alt_preserved"))
            // Fusion outcomes are their own counters, not exception reasons under reason_threads.
            assertFalse(c.getJSONObject("reason_threads").getJSONObject("final_queue").has("sensevoice_won"))
        }
    }

    @Test fun confidentWhisperIsKeptWhenTheLiveWordEnginesDisagree() {
        Fixture("오늘 날씨가 정말 좋아", whisperText = "오늘 날씨가 정말 좋아요", evidence = high).use { f ->
            f.runSentence()
            assertEquals(listOf("오늘 날씨가 정말 좋아요"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(1L, s.whisperWon)
            assertEquals(0L, s.senseVoiceWon)
            assertEquals(0L, s.altPreserved)
            assertEquals(1L, s.finals)
            assertNull(f.review.snapshot().single().altText)
        }
    }

    @Test fun doubtBandKeepsWhisperAndPreservesTheLiveTextInTheReviewOverlay() {
        var now = 1_000L
        Fixture("가나다라마바사", whisperText = "간호다랑어 봐서", evidence = doubt, nowMs = { now }).use { f ->
            f.runSentence()
            assertEquals(listOf("간호다랑어 봐서"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(1L, s.whisperWon + s.senseVoiceWon + s.altPreserved) // mutually exclusive outcomes
            assertEquals(1L, s.altPreserved)
            assertEquals(0L, s.whisperWon)
            assertEquals(0L, s.senseVoiceWon)
            assertEquals(1L, s.finals)
            val row = f.review.snapshot().single()
            assertEquals("가나다라마바사", row.altText)
            assertTrue(row.uncertain)
            assertTrue("라이브 원문 (미확정): 가나다라마바사" in WhisperReviewPresentation.details(row))
            assertEquals(1L, f.counters().getLong("alt_preserved"))
            now += WhisperReviewStore.ALT_TTL_MS // the kept alternative expires from RAM like a retry candidate
            assertNull(f.review.snapshot().single().altText)
        }
    }

    @Test fun aCutWindowReadingWithLateWordsPendingIsNeverUsedForFusion() {
        Fixture("가나다라마바사", tailComplete = false, whisperText = "간호다랑어 봐서", evidence = low).use { f ->
            f.runSentence()
            assertEquals(listOf("간호다랑어 봐서"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(0L, s.whisperWon + s.senseVoiceWon + s.altPreserved)
            assertEquals(1L, s.finals)
        }
    }

    @Test fun anotherLiveEngineIsNeverUsedForFusionAndCountsNoOutcome() {
        Fixture("가나다라마바사", window = false, whisperText = "간호다랑어 봐서", evidence = low).use { f ->
            f.runSentence()
            assertEquals(listOf("간호다랑어 봐서"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(0L, s.whisperWon + s.senseVoiceWon + s.altPreserved)
            assertEquals(1L, s.finals)
        }
    }

    @Test fun withoutAReviewStoreAltPreservedFallsBackToWhisperWon() {
        Fixture("가나다라마바사", whisperText = "간호다랑어 봐서", evidence = doubt, withReview = false).use { f ->
            f.runSentence()
            assertEquals(listOf("간호다랑어 봐서"), f.rows)
            val s = f.stats.snapshot()
            assertEquals(1L, s.whisperWon)
            assertEquals(0L, s.altPreserved)
            assertFalse(s.senseVoiceWon > 0)
            assertTrue(f.review.snapshot().isEmpty())
        }
    }
}

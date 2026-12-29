package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The additive reason counters beside dropped_clips / finals_from_live_words, and the old totals they never change.
 * Synthetic frames only; no microphone, model or archive is opened. */
class DictationReasonCounterTest {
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
    /** A streaming engine that shows the value of the first frame it heard in this utterance. */
    private class Live : LiveWordStream {
        private var first = 0
        override fun begin(): Boolean { first = 0; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (first != 0 || pcm[offset].toInt() == 0) return null
            first = pcm[offset].toInt()
            return OfflineDictationPipeline.Observation.Partial("live$first")
        }
        override val failed = false
        override fun reset() {}
    }
    /** [decodeAs] receives the value of the first speech sample and the time limit the decode ran under. */
    private class Fixture(words: Boolean,
        private val write: (String) -> OfflineDictationResults.Write = { OfflineDictationResults.Write.INSERTED },
        private val decodeAs: (Short, Int) -> OfflineDictationPipeline.Observation) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<Pair<Long, String>>()
        val results = OfflineDictationResults({ _, sequence, _, text, _ ->
            rows.add(sequence to text); write(text)
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                val value = audio.take(count).first { it.toInt() != 0 }
                decodeAs(value, FinalDecodeLimit.ms())
            }, null, liveStream = if (words) Live() else null, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onSubmitted = stats::submitted, onReason = stats::reason)
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        /** Advances as the owner's loop does, then returns the on-screen live rows' text. */
        fun screen(): List<String> {
            graph.advance()
            presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
            return (presentation.held().map { it.second } + listOfNotNull(presentation.current()?.row()))
                .map { it.view.stable + it.view.tentative }
        }
        fun screenUntil(done: (List<String>) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done(screen())) { check(System.nanoTime() < deadline); Thread.sleep(1) }
        }
        fun advanceUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        /** Ten 20 ms speech frames, then the 32 quiet frames that end the sentence. */
        fun sentence(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
        }
        /** A sentence with live words on screen: ends it and waits until its final has left the queue. */
        fun endedWithLiveWords(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            screenUntil { it == listOf("live$value") }
            repeat(32) { source.frames.add(0) }
            advanceUntil { finals.get() == 1 }
        }
        /** A sentence with no live words: ends it and waits until its final has left the queue. */
        fun endedAndFinished(value: Int) {
            sentence(value)
            advanceUntil { finals.get() == 1 }
        }
        fun counters(): JSONObject = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP, false,
            stats.snapshot(), emptyList(), 1, 0L)) { 1L }.getJSONObject("counters")
        override fun close() { graph.close() }
    }

    @Test fun aNullDecodeWithLiveWordsCountsTheLiveReasonAndKeepsTheOldTotal() {
        Fixture(words = true, decodeAs = { _, _ -> OfflineDictationPipeline.Observation.Discard }).use { f ->
            f.endedWithLiveWords(100)
            assertEquals(listOf("live100"), f.rows.map { it.second })
            val s = f.stats.snapshot()
            assertEquals(1L, s.finalsFromLive) // the existing total is unchanged
            assertEquals(0L, s.finals)
            assertEquals(0L, s.droppedClips)
            assertEquals(1L, s.fromLiveDecodeNull)
            assertEquals(0L, s.finalLimitHits) // an empty answer, not the time limit
            assertEquals(0L, s.droppedNoLive)
            assertEquals(0L, s.droppedBracketRemark)
            assertEquals(0L, s.droppedArchiveRefusal)
            val c = f.counters()
            for (key in listOf("live_updates", "finals", "finals_from_live_words", "dropped_clips", "since_ms"))
                assertTrue(key, c.has(key))
            assertEquals(1L, c.getLong("finals_from_live_words"))
            assertEquals(0L, c.getLong("dropped_clips"))
            assertEquals(0L, c.getLong("dropped_bracket_remark"))
            assertEquals(0L, c.getLong("dropped_archive_refusal"))
            assertEquals(0L, c.getLong("dropped_no_live"))
            assertEquals(1L, c.getLong("from_live_decode_null"))
            assertEquals(0L, c.getLong("final_limit_hits"))
            val threads = c.getJSONObject("reason_threads")
            for (tag in listOf("capture", "vad", "live_window", "final_queue", "archive")) assertTrue(tag, threads.has(tag))
            assertEquals(0, threads.getJSONObject("capture").length())
            assertEquals(0, threads.getJSONObject("vad").length())
            assertEquals(0, threads.getJSONObject("live_window").length())
            assertEquals(1L, threads.getJSONObject("final_queue").getLong("from_live_decode_null"))
            assertEquals(0L, threads.getJSONObject("final_queue").getLong("final_limit_hits"))
            assertEquals(0L, threads.getJSONObject("final_queue").getLong("dropped_no_live"))
            assertEquals(0L, threads.getJSONObject("archive").getLong("dropped_bracket_remark"))
            assertEquals(0L, threads.getJSONObject("archive").getLong("dropped_archive_refusal"))
        }
    }

    @Test fun aNullDecodeWithoutLiveWordsCountsDroppedNoLiveOutsideDroppedClips() {
        Fixture(words = false, decodeAs = { _, _ -> OfflineDictationPipeline.Observation.Discard }).use { f ->
            f.endedAndFinished(100)
            assertTrue(f.rows.isEmpty())
            val s = f.stats.snapshot()
            assertEquals(1L, s.droppedNoLive)
            assertEquals(0L, s.droppedClips) // this silent end was never a dropped clip; the old total stays untouched
            assertEquals(0L, s.finalsFromLive)
            assertEquals(0L, s.fromLiveDecodeNull)
            assertEquals(0L, s.finalLimitHits)
            val c = f.counters()
            assertEquals(1L, c.getLong("dropped_no_live"))
            assertEquals(0L, c.getLong("dropped_clips"))
        }
    }

    @Test fun aBracketRemarkOnlyFinalIsCountedAsItsOwnDropReason() {
        Fixture(words = false, decodeAs = { _, _ ->
            OfflineDictationPipeline.Observation.Endpoint("(음악)", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }).use { f ->
            f.endedAndFinished(100)
            assertTrue(f.rows.isEmpty())
            val s = f.stats.snapshot()
            assertEquals(1L, s.droppedClips)
            assertEquals(1L, s.droppedBracketRemark)
            assertEquals(0L, s.droppedArchiveRefusal)
            assertEquals(0L, s.droppedNoLive)
            val c = f.counters()
            assertEquals(1L, c.getLong("dropped_clips"))
            assertEquals(1L, c.getLong("dropped_bracket_remark"))
            assertEquals(0L, c.getLong("dropped_archive_refusal"))
        }
    }

    @Test fun aRefusedArchiveWriteIsCountedAsItsOwnDropReason() {
        Fixture(words = false, write = { OfflineDictationResults.Write.ALREADY_EXISTS }, decodeAs = { _, _ ->
            OfflineDictationPipeline.Observation.Endpoint("저장될문장", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }).use { f ->
            f.endedAndFinished(100)
            val s = f.stats.snapshot()
            assertEquals(0L, s.finals)
            assertEquals(1L, s.droppedClips)
            assertEquals(1L, s.droppedArchiveRefusal)
            assertEquals(0L, s.droppedBracketRemark)
            assertEquals(0L, s.droppedNoLive)
        }
    }

    @Test fun oldTotalsStayAndTheNewDropReasonsAddUp() {
        Fixture(words = false, write = { if (it == "거절될문장") OfflineDictationResults.Write.ALREADY_EXISTS else OfflineDictationResults.Write.INSERTED },
            decodeAs = { value, _ ->
                when (value.toInt()) {
                    100 -> OfflineDictationPipeline.Observation.Endpoint("(끝)", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
                    200 -> OfflineDictationPipeline.Observation.Endpoint("거절될문장", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
                    300 -> OfflineDictationPipeline.Observation.Discard
                    else -> OfflineDictationPipeline.Observation.Endpoint("저장문장", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
                }
            }).use { f ->
            var done = 0
            for (value in listOf(100, 200, 300, 400)) {
                f.sentence(value)
                done++
                f.advanceUntil { f.finals.get() == done }
            }
            val s = f.stats.snapshot()
            assertEquals(1L, s.finals) // 400: decoded and archived
            assertEquals(0L, s.finalsFromLive)
            assertEquals(2L, s.droppedClips) // 100 remark only + 200 refused write: the old total
            assertEquals(1L, s.droppedBracketRemark)
            assertEquals(1L, s.droppedArchiveRefusal)
            assertEquals(s.droppedClips, s.droppedBracketRemark + s.droppedArchiveRefusal)
            assertEquals(1L, s.droppedNoLive) // 300: silent end, additive and outside dropped_clips
            assertEquals(0L, s.fromLiveDecodeNull)
            assertEquals(0L, s.finalLimitHits)
            val c = f.counters()
            assertEquals(1L, c.getLong("finals"))
            assertEquals(2L, c.getLong("dropped_clips"))
            assertEquals(1L, c.getLong("dropped_bracket_remark"))
            assertEquals(1L, c.getLong("dropped_archive_refusal"))
            assertEquals(1L, c.getLong("dropped_no_live"))
            assertEquals(0L, c.getLong("from_live_decode_null"))
            assertEquals(0L, c.getLong("final_limit_hits"))
            val threads = c.getJSONObject("reason_threads")
            assertEquals(1L, threads.getJSONObject("archive").getLong("dropped_bracket_remark"))
            assertEquals(1L, threads.getJSONObject("archive").getLong("dropped_archive_refusal"))
            assertEquals(1L, threads.getJSONObject("final_queue").getLong("dropped_no_live"))
            assertEquals(0L, threads.getJSONObject("final_queue").getLong("from_live_decode_null"))
            assertEquals(0L, threads.getJSONObject("final_queue").getLong("final_limit_hits"))
        }
    }

    @Test fun aDecodeThatReachesItsLimitIsSeparatedFromAnEmptyAnswer() {
        Fixture(words = true, decodeAs = { _, limit ->
            check(limit >= 5_000) // the 1.5x audio limit of a short sentence is the 5 s floor
            Thread.sleep(limit + 60L)
            OfflineDictationPipeline.Observation.Discard
        }).use { f ->
            f.endedWithLiveWords(100)
            assertEquals(listOf("live100"), f.rows.map { it.second })
            val s = f.stats.snapshot()
            assertEquals(1L, s.finalsFromLive) // the live words still became the entry
            assertEquals(1L, s.fromLiveDecodeNull)
            assertEquals(1L, s.finalLimitHits) // this null was the time limit, not an empty answer
            assertEquals(0L, s.droppedClips)
            assertEquals(0L, s.droppedNoLive)
            val c = f.counters()
            assertEquals(1L, c.getLong("final_limit_hits"))
            assertEquals(1L, c.getLong("from_live_decode_null"))
            assertEquals(1L, c.getLong("finals_from_live_words"))
            assertEquals(1L, c.getJSONObject("reason_threads").getJSONObject("final_queue").getLong("final_limit_hits"))
        }
    }

    @Test fun pendingFinalFlagsOnlyANullDecodeThatRanToItsLimit() {
        fun pending(sleepMs: Long, limitMs: Int, result: () -> OfflineDictationPipeline.Observation) =
            OfflineDictationPipeline.Observation.PendingFinal(ShortArray(1_600), null) { _, _ ->
                if (sleepMs > 0) Thread.sleep(sleepMs)
                result()
            }.also { it.limitMs = limitMs }

        val hit = pending(30, 5) { OfflineDictationPipeline.Observation.Discard }
        assertNull(hit.decode()); assertTrue(hit.limitHit)

        val empty = pending(0, 60_000) { OfflineDictationPipeline.Observation.Discard }
        assertNull(empty.decode()); assertFalse(empty.limitHit) // an immediate empty answer is not the limit

        val unlimited = pending(30, 0) { OfflineDictationPipeline.Observation.Discard }
        assertNull(unlimited.decode()); assertFalse(unlimited.limitHit) // 0 = no limit

        val answered = pending(30, 5) { OfflineDictationPipeline.Observation.Endpoint("답", OfflineDictationResults.Evidence.CONFIRMED_CAPTION) }
        assertNotNull(answered.decode()); assertFalse(answered.limitHit) // text exists although it ran past the limit
    }
}

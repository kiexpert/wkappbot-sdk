package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The final decode's time limit, and what a sentence becomes when the decode gives no text. Synthetic frames only. */
class FinalTimeLimitTest {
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
    /** [decodeAs] is the final decode's answer; Discard stands for a native decode that gave no text. */
    private class Fixture(words: Boolean, private val decodeAs: (Short) -> OfflineDictationPipeline.Observation) : AutoCloseable {
        val rows = mutableListOf<Pair<Long, String>>()
        val results = OfflineDictationResults({ _, sequence, _, text, _ ->
            rows.add(sequence to text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        /** (time limit seen by the decode, samples it decodes) for each final decode. */
        val limits = ConcurrentLinkedQueue<Pair<Int, Int>>()
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                limits.add(FinalDecodeLimit.ms() to count)
                val value = audio.take(count).first { it.toInt() != 0 }
                decodeAs(value)
            }, null, liveStream = if (words) Live() else null, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) })
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        /** Advances as the owner's loop does, then returns the on-screen live rows' text. */
        fun screen(): List<String> {
            graph.advance()
            presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
            return (presentation.held().map { it.second } + listOfNotNull(presentation.current()?.row()))
                .map { it.view.stable + it.view.tentative }
        }
        fun screenUntil(done: (List<String>) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!done(screen())) { check(System.nanoTime() < deadline); Thread.sleep(1) }
        }
        fun sentence(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
        }
        /** Ends one sentence and waits until its final has left the queue. */
        fun endedAndFinished(value: Int) {
            sentence(value)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (finals.get() < 1) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        override fun close() { graph.close() }
    }

    @Test fun timeLimitFollowsTheAudioLength() {
        assertEquals(5_000, finalTimeLimitMs(8_000))    // 0.5 s: the 5 s floor
        assertEquals(6_000, finalTimeLimitMs(64_000))   // 4 s: 1.5 times the audio
        assertEquals(27_000, finalTimeLimitMs(288_000)) // 18 s: 1.5 times the audio
    }

    @Test fun sentenceWithLiveWordsGetsTheLimitAndOneWithoutGetsZero() {
        Fixture(words = true, { OfflineDictationPipeline.Observation.Endpoint("final", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }).use { f ->
            repeat(10) { f.source.frames.add(100) }
            f.screenUntil { it == listOf("live100") }
            repeat(32) { f.source.frames.add(0) }
            f.screenUntil { f.finals.get() == 1 }
            val (limit, samples) = f.limits.single()
            assertEquals(finalTimeLimitMs(samples), limit)
            assertTrue(limit >= 5_000)
        }
        Fixture(words = false, { OfflineDictationPipeline.Observation.Endpoint("final", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }).use { f ->
            f.endedAndFinished(100)
            assertEquals(0, f.limits.single().first)
        }
    }

    @Test fun nullDecodeWithLiveWordsSavesTheLiveWordsOnce() {
        Fixture(words = true, { OfflineDictationPipeline.Observation.Discard }).use { f ->
            repeat(10) { f.source.frames.add(100) }
            f.screenUntil { it == listOf("live100") }
            repeat(32) { f.source.frames.add(0) }
            f.screenUntil { f.finals.get() == 1 }
            assertEquals(listOf("live100"), f.rows.map { it.second })
            assertEquals(1, f.finals.get())
        }
    }

    @Test fun nullDecodeWithoutLiveWordsSavesNothingAndReleasesTheRow() {
        Fixture(words = false, { OfflineDictationPipeline.Observation.Discard }).use { f ->
            f.endedAndFinished(100)
            assertTrue(f.rows.isEmpty())
            assertTrue(f.presentation.held().isEmpty())
            assertEquals(1, f.finals.get())
        }
    }

    @Test fun decodeInTimeWinsOverTheLiveWords() {
        Fixture(words = true, { OfflineDictationPipeline.Observation.Endpoint("decoded", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }).use { f ->
            repeat(10) { f.source.frames.add(100) }
            f.screenUntil { it == listOf("live100") }
            repeat(32) { f.source.frames.add(0) }
            f.screenUntil { f.finals.get() == 1 }
            assertEquals(listOf("decoded"), f.rows.map { it.second })
            assertEquals(1, f.finals.get())
        }
    }
}

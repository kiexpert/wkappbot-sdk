package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

/** A sentence whose final decode is slow or hears nothing keeps the live words its row shows at that moment,
 * including the words a whole-clip window read delivers after the sentence ended. Synthetic frames only. */
class LateLiveWordsFinalFallbackTest {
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
    /** Shows one word during speech; the utterance's full words come late, through the finish callback. */
    private class LateStream(private val speak: Boolean) : LiveWordStream {
        private var shown: OfflineDictationPipeline.Observation.Partial? = null
        private var late: ((OfflineDictationPipeline.Observation.Partial) -> Unit)? = null
        private var tailHanded = false
        override fun begin(): Boolean { shown = null; late = null; tailHanded = false; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (!speak || shown != null || pcm[offset].toInt() == 0) return null
            return OfflineDictationPipeline.Observation.Partial("live${pcm[offset]}").also { shown = it }
        }
        override fun finish(): OfflineDictationPipeline.Observation.Partial? = null
        override fun finish(late: (OfflineDictationPipeline.Observation.Partial) -> Unit): OfflineDictationPipeline.Observation.Partial? {
            if (!tailHanded) this.late = late
            return null
        }
        /** Like the window engine: the last read ends after reset() and tells the waiting row its words. */
        fun deliverLate() {
            tailHanded = true
            late?.invoke(OfflineDictationPipeline.Observation.Partial("live100 꼬리",
                listOf(LiveWord("live100", true), LiveWord("꼬리", false))))
        }
        override val failed = false
        override fun reset() {}
    }
    private class Fixture(private val decodeAs: (Short) -> OfflineDictationPipeline.Observation, speak: Boolean = true) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<Pair<Long, String>>()
        val results = OfflineDictationResults({ _, sequence, _, text, _ ->
            rows.add(sequence to text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        /** The final decode returns only when the test lets it go. */
        val release = CountDownLatch(1)
        val started = AtomicInteger()
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val stream = LateStream(speak)
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                val value = audio.take(count).first { it.toInt() != 0 }
                started.incrementAndGet()
                check(release.await(30, TimeUnit.SECONDS))
                decodeAs(value)
            }, null, liveStream = stream, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }, lateWords = presentation::lateWords),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onSubmitted = stats::submitted, liveTextNow = presentation::waitingText)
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
        override fun close() { release.countDown(); graph.close() }
    }

    @Test fun wordsThatArriveLateAreSavedWhenTheSlowFinalGivesNoText() = Fixture({ OfflineDictationPipeline.Observation.Discard }).use { f ->
        f.sentence(100)
        f.screenUntil { f.presentation.held().size == 1 && it == listOf("live100") }
        f.advanceUntil { f.started.get() == 1 } // the slow final is decoding while the late words arrive
        f.stream.deliverLate()
        f.screenUntil { it == listOf("live100 꼬리") }
        assertEquals(1, f.started.get())
        f.release.countDown()
        f.advanceUntil { f.finals.get() == 1 }
        assertEquals(listOf("live100 꼬리"), f.rows.map { it.second })
        assertEquals(1L, f.stats.snapshot().finalsFromLive)
    }

    @Test fun wordsThatArriveLateAreSavedWhenTheFinalIsOnlyARemark() = Fixture({
        OfflineDictationPipeline.Observation.Endpoint("(음악)", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
    }).use { f ->
        f.sentence(100)
        f.screenUntil { f.presentation.held().size == 1 && it == listOf("live100") }
        f.stream.deliverLate()
        f.screenUntil { it == listOf("live100 꼬리") }
        f.release.countDown()
        f.advanceUntil { f.finals.get() == 1 }
        assertEquals(listOf("live100 꼬리"), f.rows.map { it.second })
        assertEquals(1L, f.stats.snapshot().finalsFromLive)
    }

    @Test fun lateWordsAfterAnEmptyHoldStillSaveTheSentence() = Fixture({ OfflineDictationPipeline.Observation.Discard }, speak = false).use { f ->
        f.sentence(100)
        f.advanceUntil { f.started.get() == 1 } // the sentence ended with no live word yet
        f.screenUntil { it.isEmpty() }
        f.stream.deliverLate()
        f.screenUntil { it == listOf("live100 꼬리") }
        f.release.countDown()
        f.advanceUntil { f.finals.get() == 1 }
        assertEquals(listOf("live100 꼬리"), f.rows.map { it.second })
        assertEquals(1L, f.stats.snapshot().finalsFromLive)
    }
}

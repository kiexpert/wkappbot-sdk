package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Test

/** Real pipeline regression, synthetic input and deliberately blocked recognizer. */
class CaptureIngressPipelineTest {
    @Test fun firstAcceptedFramePublishesBeforeDecoderUnblocks() {
        val writes = mutableListOf<String>()
        val results = OfflineDictationResults({ _, _, _, text, _ ->
            writes.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val allowed = AtomicBoolean(true)
        val queue = ConcurrentLinkedQueue<Short>()
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = object : LocalPcmCapture.Source {
            override fun activeDeviceId(): Int = 1
            override fun read(buffer: ShortArray): Int {
                val sample = queue.poll() ?: return 0
                buffer.fill(sample); reads.incrementAndGet(); return buffer.size
            }
            override fun close() { closes.incrementAndGet() }
        }
        val recognizer = object : OfflineDictationPipeline.Recognizer {
            override fun acceptPcm16(pcm: ShortArray, length: Int): OfflineDictationPipeline.Observation {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                return OfflineDictationPipeline.Observation.None
            }
            override fun reset() {}
        }
        val failure = AtomicReference<Throwable?>()
        OfflineDictationPipeline(results, lifecycle, owner, source, allowed::get, recognizer,
            asynchronousCapture = true, capacityFrames = 12).use { graph ->
            queue.add(1400)
            until { graph.backlogged }
            val viewer = thread {
                try {
                    check(entered.await(5, TimeUnit.SECONDS))
                    until { graph.captureLiveProgress()?.shorthand == "▃" }
                    check(reads.get() == 1)
                    check(graph.captureLiveProgress()?.stage == DictationLiveProgress.Stage.UNCLASSIFIED)
                    check(graph.currentPreview() == null && writes.isEmpty())
                    repeat(4) { queue.add(1400) }
                    until { reads.get() == 5 }
                    until { graph.captureLiveProgress()?.shorthand == "▃" }
                    repeat(5) { queue.add(0) }
                    until { reads.get() == 10 }
                    until { graph.captureLiveProgress() == null }
                } catch (t: Throwable) { failure.set(t) } finally { release.countDown() }
            }
            check(graph.advance() == OfflineDictationPipeline.Outcome.QUIET)
            viewer.join(); failure.get()?.let { throw it }
            check(graph.queueSnapshot()?.droppedSamples == 0L)
            graph.requestStop()
            check(graph.captureLiveProgress() == null && writes.isEmpty())
        }
        check(closes.get() == 1)
    }

    private fun until(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate()) { check(System.nanoTime() < deadline); Thread.sleep(1) }
    }
}

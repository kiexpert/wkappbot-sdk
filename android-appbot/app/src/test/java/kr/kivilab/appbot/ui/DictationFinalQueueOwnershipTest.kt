package kr.kivilab.appbot.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

/** Exact queue ownership under a deliberately blocked decoder; synthetic PCM only. */
class DictationFinalQueueOwnershipTest {
    private class Fixture {
        val queue = DictationFinalQueue()
        val route = OfflineDictationResults.Route(OfflineDictationResults.Session())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val arrays = ArrayList<ShortArray>()
        val live = ArrayList<Long>()
        val applied = ArrayList<Long>()
        val calls = AtomicInteger()
        fun submit(i: Int) {
            val audio = ShortArray(160_000) { 1 }
            arrays.add(audio)
            val pending = OfflineDictationPipeline.Observation.PendingFinal(audio, null) { pcm, _ ->
                calls.incrementAndGet()
                if (i == 0) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    check(pcm.all { it.toInt() == 1 }) // never wipe a borrowed native buffer
                }
                OfflineDictationPipeline.Observation.Endpoint("final$i", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            }
            queue.submit(DictationFinalQueue.Final(route, OfflineDictationResults.Utterance(),
                i.toLong(), pending, "live$i"), route::isAuthorized,
                { f, _ -> applied.add(f.order) }, { f -> live.add(f.order) })
            if (i == 0) assertTrue(entered.await(2, TimeUnit.SECONDS))
        }
        fun retainedSamples(): Long = arrays.sumOf { a ->
            if (a.any { it.toInt() != 0 }) a.size.toLong() else 0L
        }
        fun fill() {
            repeat(40) {
                submit(it)
                assertTrue(retainedSamples() <= DictationFinalQueue.BOUND_SAMPLES)
            }
            assertEquals(3_840_000L, retainedSamples() * 2)
            assertEquals((0L until 29L).toList(), live)
            assertEquals(1, calls.get())
        }
    }

    @Test fun fallbackWipesQueuedAudioAndPreservesFinalOrder() {
        val f = Fixture()
        try {
            f.fill()
            f.release.countDown()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!f.queue.idle && System.nanoTime() < end) {
                f.queue.drain { item, _ -> f.applied.add(item.order) }
                Thread.sleep(5)
            }
            assertTrue(f.queue.idle)
            assertEquals((29L until 40L).toList(), f.applied)
            assertEquals(12, f.calls.get())
            assertEquals(0L, f.retainedSamples())
        } finally { f.release.countDown(); f.queue.close() }
    }

    @Test fun stopWipesPendingImmediatelyAndNeverWipesActiveBorrow() {
        val f = Fixture()
        var closer: Thread? = null
        try {
            f.fill()
            f.route.revoke()
            val done = CountDownLatch(1)
            closer = thread { f.queue.close(); done.countDown() }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (f.retainedSamples() > 160_000L && System.nanoTime() < end) Thread.sleep(5)
            assertEquals(160_000L, f.retainedSamples()) // only active native borrow
            assertFalse(done.await(100, TimeUnit.MILLISECONDS))
            assertEquals(1, f.calls.get())
            f.release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(0L, f.retainedSamples())
            assertTrue(f.applied.isEmpty())
        } finally {
            f.release.countDown()
            if (closer == null) f.queue.close() else closer.join(3000)
        }
    }
}

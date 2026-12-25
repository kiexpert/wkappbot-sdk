package kr.kivilab.appbot.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DeferredRecognitionQueueTest {
    private val low = RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.25f, .36f))!!
    private val high = RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.9f, .8f))!!
    private fun key(seq: Long) = DeferredRecognitionQueue.Key("session", seq, seq)
    private fun pcm(size: Int = 1600) = ShortArray(size) { (1000 * sin(it * .2)).toInt().toShort() }
    private fun new(authorized: () -> Boolean = { true }, max: Int = 4000, cap: Int = 3,
                    ttl: Long = 3000, clock: () -> Long = { System.nanoTime() / 1_000_000 }) =
        DeferredRecognitionQueue("session", .55, authorized, clock, max, cap, ttl)

    @Test fun confidenceAndOptIn() {
        assertEquals(.3, low.geometricMean, .000001)
        assertEquals(2, low.tokenCount)
        assertNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf()))
        assertNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(Float.NaN)))
        assertNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(1.1f)))
        assertEquals(0.0, RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(0f))!!.geometricMean, 0.0)
        new().use { q ->
            val data = pcm()
            assertFalse(q.offer(key(0), data, data.size, null, true))
            assertFalse(q.offer(key(0), data, data.size, low, false))
            assertFalse(q.offer(key(0), data, data.size, high, true))
            assertTrue(q.offer(key(0), data, data.size, low, true))
            assertTrue(q.descriptors().single().soundCodes.isNotEmpty())
        }
    }

    @Test fun lexicalDistributionBoundariesAndNoBorrowedArrayRetention() {
        val values = floatArrayOf(0f, .249f, .25f, .499f, .50f, .749f, .75f, 1f)
        val evidence = RetryDecoderEvidence.fromDecoderTokenProbabilities(values)!!
        values.fill(1f)
        assertEquals(8, evidence.tokenCount)
        assertEquals(0.0, evidence.geometricMean, 0.0)
        assertEquals(RetryDecoderEvidence.Distribution(0.0, 2, 2, 2, 2), evidence.distribution)
        val full = RetryDecoderEvidence.fromDecoderTokenProbabilities(FloatArray(2048) { .75f })!!
        assertEquals(2048, full.distribution.atLeastThreeQuarters)
        assertEquals(.75, full.distribution.minimum, 0.0)
        assertNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(FloatArray(2049) { .75f }))
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -.001f, 1.001f))
            assertNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.9f,bad)))
    }

    @Test fun capsAndDedup() {
        new(max = 3200, cap = 2).use { q ->
            val data = pcm()
            assertFalse(q.offer(key(0), pcm(3201), 3201, low, true))
            assertFalse(q.offer(key(0).copy(session = "foreign"), data, data.size, low, true))
            repeat(3) { assertTrue(q.offer(key(it.toLong()), data, data.size, low, true)) }
            assertEquals(listOf(1L, 2L), q.descriptors().map { it.key.sequence })
            assertEquals(3200, q.descriptors().sumOf { it.sampleCount })
            assertFalse(q.offer(key(0), data, data.size, low, true))
            assertFalse(q.offer(key(2), data, data.size, low, true))
        }
    }

    @Test fun idleOneShotCopiesAndWipes() {
        new().use { q ->
            val data = pcm(); val expected = data.copyOf()
            assertTrue(q.offer(key(1), data, data.size, low, true)); data.fill(0)
            var borrowed: ShortArray? = null
            assertNull(q.retryOne(false, {}) { _, _ -> error("busy") })
            val result = q.retryOne(true, {}) { samples, keepGoing ->
                borrowed = samples
                assertTrue(keepGoing()); assertArrayEquals(expected, samples)
                "synthetic review"
            }!!
            assertTrue(q.mayShow(result))
            assertTrue(borrowed!!.all { it == 0.toShort() })
            assertFalse(q.offer(key(1), expected, expected.size, low, true))
            assertNull(q.retryOne(true, {}) { _, _ -> error("duplicate") })
            q.cancel(); assertFalse(q.mayShow(result))
        }
    }

    @Test fun fakeClockExpiry() {
        var now = 100L
        new(ttl = 100, clock = { now }).use { q ->
            val data = pcm()
            assertTrue(q.offer(key(0), data, data.size, low, true))
            now = 200
            assertNull(q.retryOne(true, {}) { _, _ -> error("expired") })
            assertTrue(q.descriptors().isEmpty())
            assertTrue(q.offer(key(1), data, data.size, low, true))
            val result = q.retryOne(true, {}) { _, _ -> "synthetic review" }!!
            now = 300
            assertFalse(q.mayShow(result))
        }
    }

    @Test fun timerAbortsActiveAndWipes() {
        new(ttl = 1000).use { q ->
            val data = pcm(); assertTrue(q.offer(key(0), data, data.size, low, true))
            val abort = CountDownLatch(1)
            var borrowed: ShortArray? = null
            val result = q.retryOne(true, { abort.countDown() }) { samples, keepGoing ->
                borrowed = samples
                assertTrue(abort.await(3, TimeUnit.SECONDS)); assertFalse(keepGoing())
                "late result"
            }
            assertNull(result); assertTrue(borrowed!!.all { it == 0.toShort() })
        }
    }

    @Test fun cancellationRaceAndWorkerExclusive() {
        new().use { q ->
            val data = pcm()
            repeat(2) { assertTrue(q.offer(key(it.toLong()), data, data.size, low, true)) }
            val error = AtomicReference<Throwable?>()
            thread { try { q.descriptors() } catch (e: Throwable) { error.set(e) } }.join()
            assertTrue(error.get() is IllegalStateException)
            val entered = CountDownLatch(1); val aborted = CountDownLatch(1); val done = CountDownLatch(1)
            val cancelling = thread { check(entered.await(2, TimeUnit.SECONDS)); q.cancel(); done.countDown() }
            var borrowed: ShortArray? = null
            val result = q.retryOne(true, { aborted.countDown() }) { samples, keepGoing ->
                borrowed = samples; entered.countDown()
                assertTrue(done.await(2, TimeUnit.SECONDS)); assertTrue(aborted.await(2, TimeUnit.SECONDS))
                assertFalse(keepGoing()); "stale"
            }
            cancelling.join()
            assertNull(result); assertTrue(borrowed!!.all { it == 0.toShort() })
            assertTrue(q.descriptors().isEmpty())
            assertFalse(q.offer(key(2), data, data.size, low, true))
        }
    }

    @Test fun permissionRevocationSuppressesResultAndFutureRetry() {
        val permitted = AtomicBoolean(true)
        new(authorized = { permitted.get() }).use { q ->
            val data = pcm(); repeat(2) { assertTrue(q.offer(key(it.toLong()), data, data.size, low, true)) }
            val result = q.retryOne(true, {}) { _, keepGoing -> permitted.set(false); assertFalse(keepGoing()); "stale" }
            assertNull(result)
            assertNull(q.retryOne(true, {}) { _, _ -> error("revoked") })
            assertTrue(q.descriptors().isEmpty())
        }
    }

    private fun pendingPcm(q: DeferredRecognitionQueue): ShortArray {
        val field = q.javaClass.getDeclaredField("pending").apply { isAccessible = true }
        val entry = (field.get(q) as java.util.ArrayDeque<*>).first
        return entry.javaClass.getDeclaredField("pcm").apply { isAccessible = true }.get(entry) as ShortArray
    }

    @Test fun evictionExpiryCancelActuallyZeroPending() {
        val data = pcm()
        new(max = 1600, cap = 1).use { q ->
            assertTrue(q.offer(key(0), data, data.size, low, true))
            val evicted = pendingPcm(q); assertTrue(evicted.any { it != 0.toShort() })
            assertTrue(q.offer(key(1), data, data.size, low, true))
            assertTrue(evicted.all { it == 0.toShort() })
            val cancelled = pendingPcm(q); q.cancel(); assertTrue(cancelled.all { it == 0.toShort() })
        }
        new(ttl = 500).use { q ->
            assertTrue(q.offer(key(0), data, data.size, low, true))
            val expired = pendingPcm(q); val deadline = System.nanoTime() + 2_000_000_000
            while (expired.any { it != 0.toShort() } && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(expired.all { it == 0.toShort() }); assertTrue(q.descriptors().isEmpty())
        }
    }

    @Test fun staleAbortCannotRaceNextRetry() {
        new(ttl = 600).use { q ->
            val data = pcm(); assertTrue(q.offer(key(0), data, data.size, low, true))
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            try {
                val old = q.retryOne(true, { entered.countDown(); release.await(3, TimeUnit.SECONDS) }) { _, guard ->
                    assertTrue(entered.await(3, TimeUnit.SECONDS)); assertFalse(guard()); null
                }
                assertNull(old)
                assertTrue(q.offer(key(1), data, data.size, low, true))
                assertNull(q.retryOne(true, {}) { _, _ -> error("old abort running") })
                assertEquals(listOf(1L), q.descriptors().map { it.key.sequence })
            } finally { release.countDown() }
        }
    }

    @Test fun boundedSketchAndTiming() {
        val data = pcm(288000); val base = RetrySoundCode.sketch(data, data.size)
        assertTrue(base.size in 1..128); assertTrue(base.all { it in 0..32767 })
        assertEquals(base, RetrySoundCode.sketch(data, data.size))
        assertTrue(RetrySoundCode.sketch(ShortArray(512), 512).isEmpty())
        repeat(3) { RetrySoundCode.sketch(data, data.size) }
        val timings = LongArray(10) {
            val start = System.nanoTime(); RetrySoundCode.sketch(data, data.size); System.nanoTime() - start
        }.sortedArray()
        println("RETRY SOUNDCODE SYNTHETIC HOST 18s p50_ms=${timings[5] / 1e6} p95_ms=${timings.last() / 1e6}; no ASR")
    }
}

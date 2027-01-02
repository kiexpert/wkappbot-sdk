package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sin

/**
 * Span window regression (2027-01-03 audit): the realtime span used to be
 * `[born*16 - 640, born*16 + 2240]` = at most 15 sketch frames, while 70.6% of the learned
 * gallery references are longer (median 19, p95 34, max 128 frames). A span now ends at the
 * next onset (the learned syllable end) and is capped at the 128-frame gallery ceiling.
 */
class WkHushRank15CaptureSpanTest {
    /** 16 kHz tone burst loud enough that every 512-sample frame passes the sketch power gate. */
    private fun tone(samples: Int, amplitude: Double = 8000.0): ShortArray =
        ShortArray(samples) { (amplitude * sin(2.0 * Math.PI * 440.0 * it / 16000.0)).toInt().toShort() }

    /** Sketch frames a window of [length] samples yields: frame 512, hop 160. */
    private fun frames(length: Int): Int = (length - 512) / 160 + 1

    @Test fun spanReachesPastFifteenFramesToTheNextOnset() {
        val born = 100L
        // 30 learned frames: next onset 282 ms later -> window = 4512 + 640 = 5152 samples.
        val pcm = tone(20000)
        val codes = WkHushRank15Capture.extractSpan(pcm, pcm.size, born, born + 282)
        assertEquals(30, codes.size)
        assertTrue("old 140 ms hard cut produced at most 15 codes", codes.size > 15)
    }

    @Test fun spanCoversTheLearnedDistributionTail() {
        // p95 34 frames -> 512 + 33*160 = 5792 samples from at-PRE, i.e. next onset +322 ms.
        val pcm = tone(20000)
        val codes = WkHushRank15Capture.extractSpan(pcm, pcm.size, 100L, 100L + 322)
        assertEquals(34, codes.size)
        // The 128-frame ceiling: without a next onset the span stops at the gallery maximum.
        val long = tone(60000)
        val capped = WkHushRank15Capture.extractSpan(long, long.size, 100L)
        assertEquals(WkHushRank15Capture.MAX_FRAMES, capped.size)
        assertEquals(128, capped.size)
    }

    @Test fun spanEndsAtTheUtteranceEndWhenNoNextOnsetArrives() {
        val born = 100L
        val at = born * 16
        val count = at.toInt() + 5000
        val pcm = tone(count)
        val codes = WkHushRank15Capture.extractSpan(pcm, count, born)
        // Window = [at-640, count) = 5640 samples -> 33 frames, not the old 15-frame cut.
        assertEquals(frames(5640), codes.size)
        assertTrue(codes.size > 15)
    }

    @Test fun nextOnsetShorterThanOldPostStillBoundsTheSpan() {
        val born = 100L
        val pcm = tone(20000)
        // Next onset 150 ms later: window = 2400 + 640 = 3040 samples -> 16 frames.
        val codes = WkHushRank15Capture.extractSpan(pcm, pcm.size, born, born + 150)
        assertEquals(frames(3040), codes.size)
        // A next onset that is not after this one is ignored (the 128-frame ceiling applies).
        val long = tone(60000)
        val ignore = WkHushRank15Capture.extractSpan(long, long.size, born, born)
        assertEquals(WkHushRank15Capture.MAX_FRAMES, ignore.size)
    }

    @Test fun producerSpanUsesTheNextOnsetNotTheOld140msCut() {
        val offered = AtomicReference<IntArray?>(null)
        val samples = AtomicReference(0)
        val latch = CountDownLatch(1)
        val capture = WkHushRank15Capture(object : WkHushRank15Capture.Output {
            override fun offer(routeGeneration: Long, spanOrdinal: Long, codes: IntArray,
                               spanSamples: Int, gainDb: Double) {
                if (spanOrdinal == 1L && offered.compareAndSet(null, codes.copyOf())) {
                    samples.set(spanSamples)
                    latch.countDown()
                }
            }
        })
        try {
            val pcm = tone(24000)
            // Candidate 1 born 100 ms (sample 1600), candidate 2 born 322 ms (sample 5152):
            // the span from onset 1 to onset 2 is 5152 - 960 = 4192 samples = 24 frames.
            val records = LongArray(10)
            var total = 0
            var id = 1L
            val chunk = 320
            while (total < pcm.size && latch.count > 0) {
                val n = minOf(chunk, pcm.size - total)
                val buf = pcm.copyOfRange(total, total + n)
                total += n
                val born = when {
                    total == 1600 -> 100L
                    total == 5440 -> 322L
                    else -> null
                }
                if (born != null) {
                    records[0] = id
                    records[1] = born
                    capture.feed(buf, n, records, 1) { true }
                    id++
                } else {
                    capture.feed(buf, n, records, 0) { true }
                }
            }
            assertTrue("span 1 offered", latch.await(3, TimeUnit.SECONDS))
            val codes = offered.get()!!
            assertEquals(24, codes.size)
            assertEquals(4192, samples.get())
            assertTrue("producer span is not the old <=15 frame cut", codes.size > 15)
        } finally {
            capture.close()
        }
    }
}

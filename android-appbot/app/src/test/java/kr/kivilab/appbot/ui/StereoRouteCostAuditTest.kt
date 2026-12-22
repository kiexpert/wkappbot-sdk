package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

/** Host-only: records counts of the actual Reader and pump callbacks; no Android HAL or estimator. */
class StereoRouteCostAuditTest {
    private val expected = StereoCaptureContract.DirectRoute(11, 12, 13, "mic12", "mic13")
    private class Observer : StereoPcmObserver {
        var frames = 0
        var blocks = 0
        override fun onFrames(interleaved: ShortArray, frames: Int) {
            check(interleaved[0] == 7.toShort())
            this.frames += frames
            blocks++
        }
        override fun onDiscontinuity() {}
    }

    private inner class Source(val observer: Observer) : LocalPcmCapture.Source {
        val reader = StereoCaptureContract.Reader(observer)
        override val capacitySamples = 320_000
        var routeCalls = 0
        var deviceCalls = 0
        var pulls = 0
        var duringPull: () -> Unit = {}
        var directRoute = expected
        var routedDevice: Int? = expected.routedDevice
        override fun read(buffer: ShortArray): Int = reader.read(buffer, expected, {
            routeCalls++
            // Recreate the validation inputs as the Android adapter would, but without HAL.
            val r = directRoute
            StereoCaptureContract.verify(16000, true, 2, r.routedDevice, false, listOf(
                StereoCaptureContract.Mic(r.channel0, r.description0, listOf(StereoCaptureContract.Channel(0, true))),
                StereoCaptureContract.Mic(r.channel1, r.description1, listOf(StereoCaptureContract.Channel(1, true)))))
        }, { true }) { pcm, count ->
            pulls++
            pcm.fill(7)
            duringPull()
            count
        } ?: 0.also { routedDevice = null }
        override fun activeDeviceId(): Int? { deviceCalls++; return routedDevice }
        override fun close() {}
    }

    private fun pump(source: Source, count: (Int) -> Unit): LocalPcmCapture {
        val results = OfflineDictationResults(sink = { _, _, _, _, _ -> OfflineDictationResults.Write.INSERTED })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        return LocalPcmCapture(lifecycle, owner, source, { true }) { _, pcm, n ->
            check(pcm[0] == 7.toShort())
            count(n)
        }
    }

    @Test fun fullTwentySecondCatchUpHasTwoIndependentPrePostChecksEveryBlock() {
        val observer = Observer()
        val source = Source(observer)
        var samples = 0
        pump(source) { samples += it }.use { p ->
            repeat(1000) {
                assertEquals(LocalPcmCapture.Tick.FRAME, p.tick())
                assertTrue(p.backlogged)
            }
        }
        assertEquals(320_000, samples)
        assertEquals(320_000, observer.frames)
        assertEquals(1000, source.pulls)
        assertEquals(2000, source.routeCalls)
        assertEquals(2000, source.deviceCalls)
    }

    @Test fun sameRoutedDeviceMappingChangeDuringReadNeverEmitsThatBlock() {
        val observer = Observer()
        val source = Source(observer)
        var samples = 0
        pump(source) { samples += it }.use { p ->
            assertEquals(LocalPcmCapture.Tick.FRAME, p.tick())
            source.duringPull = { source.directRoute = expected.copy(channel1 = 99) }
            assertEquals(LocalPcmCapture.Tick.WAIT, p.tick())
            assertEquals(320, samples)
            assertEquals(1, observer.blocks)
            assertFalse(p.backlogged)
            assertEquals(4, source.routeCalls)
        }
    }

    @Test fun hostOnlyCallbackCostDistribution() {
        val observer = Observer()
        val source = Source(observer)
        var samples = 0
        pump(source) { samples += it }.use { p ->
            repeat(20_000) { check(p.tick() == LocalPcmCapture.Tick.FRAME) }
            val measurements = LongArray(10_000) {
                val start = System.nanoTime()
                check(p.tick() == LocalPcmCapture.Tick.FRAME)
                System.nanoTime() - start
            }.sortedArray()
            assertEquals(30_000 * 320, samples)
            assertEquals(60_000, source.routeCalls)
            assertEquals(60_000, source.deviceCalls)
            println("STEREO ROUTE HOST ONLY p50_ns=${measurements[5000]} p95_ns=${measurements[9500]} " +
                    "(per-block validation, lifecycle, copies; no Android/HAL/DSP)")
        }
    }
}

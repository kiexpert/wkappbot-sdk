package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class StereoCaptureContractTest {
    private fun mic(id: Int, channel: Int, direct: Boolean = true) =
        StereoCaptureContract.Mic(id, "mic$id", listOf(StereoCaptureContract.Channel(channel, direct)))
    private val expected = StereoCaptureContract.DirectRoute(11, 12, 13, "mic12", "mic13")
    private fun verify(mics: List<StereoCaptureContract.Mic>, channels: Int = 2,
                       pcm: Boolean = true, rate: Int = 16000, silent: Boolean = false) =
        StereoCaptureContract.verify(rate, pcm, channels, 11, silent, mics)

    @Test fun directMappingsOrderLogicallyNotByDeviceList() {
        assertEquals(expected, verify(listOf(mic(13, 1), mic(12, 0))))
        assertNull(verify(listOf(mic(12, 0), mic(12, 1))))
        assertNull(verify(listOf(mic(12, 0), mic(13, 0))))
        assertNull(verify(listOf(mic(12, 0), mic(13, 1, false))))
        assertNull(verify(listOf(mic(12, 0), mic(13, 2))))
        assertNull(verify(listOf(mic(12, 0), mic(13, 1), mic(14, 1))))
        assertNull(verify(listOf(mic(12, 0), mic(13, 1).copy(description = "mic12"))))
        assertNull(verify(listOf(mic(0, 0), mic(13, 1))))
        assertNull(verify(listOf(mic(12, 0).copy(mapping = emptyList()), mic(13, 1))))
        assertNull(verify(listOf(mic(12, 0).copy(mapping = listOf(
            StereoCaptureContract.Channel(0, true), StereoCaptureContract.Channel(1, true))), mic(13, 1))))
    }

    @Test fun channelCountFormatRateAndMuteReject() {
        val good = listOf(mic(12, 0), mic(13, 1))
        assertNull(verify(good, 1))
        assertNull(verify(good, pcm = false))
        assertNull(verify(good, rate = 48000))
        assertNull(verify(good, silent = true))
        assertNull(StereoCaptureContract.verify(16000, true, 2, null, false, good))
    }

    private class Observer : StereoPcmObserver {
        var calls = 0
        var reset = 0
        var borrowed: ShortArray? = null
        var copied = shortArrayOf()
        override fun onFrames(interleaved: ShortArray, frames: Int) {
            calls++
            borrowed = interleaved
            // Synthetic fixture only: real observer must never retain PCM.
            copied = interleaved.copyOf(frames * 2)
        }
        override fun onDiscontinuity() { reset++ }
    }

    @Test fun noObserverNeverProbesStereoAndInvalidStereoIsClosedBeforeMono() {
        val events = mutableListOf<String>()
        fun choose(observer: StereoPcmObserver?, route: StereoCaptureContract.DirectRoute?) =
            StereoCaptureContract.preferStereo(observer, { events += "stereo"; "s" },
                { events += "verify"; route }, { events += "close:$it" }, { events += "mono"; "m" })
        assertEquals("m" to null, choose(null, expected))
        assertEquals(listOf("mono"), events)
        events.clear()
        val observer = Observer()
        assertEquals("m" to null, choose(observer, null))
        assertEquals(listOf("stereo", "verify", "close:s", "mono"), events)
        assertEquals(1, observer.reset)
        events.clear()
        assertEquals("s" to expected, choose(observer, expected))
        assertEquals(listOf("stereo", "verify"), events)
    }

    @Test fun verifiedFrameIsBorrowedWipedAndMonoAsrAvoidsCancellation() {
        val observer = Observer()
        val reader = StereoCaptureContract.Reader(observer)
        val mono = ShortArray(320)
        val frames = reader.read(mono, expected, { expected }, { true }) { pcm, limit ->
            assertEquals(640, limit)
            pcm[0] = 123; pcm[1] = -123; pcm[2] = -32768; pcm[3] = 32767
            4
        }
        assertEquals(2, frames)
        assertEquals(1, observer.calls)
        assertArrayEquals(shortArrayOf(123, -123, -32768, 32767), observer.copied)
        assertEquals(123.toShort(), mono[0])
        assertEquals((-32768).toShort(), mono[1])
        assertTrue(observer.borrowed!!.all { it == 0.toShort() })
    }

    @Test fun routeLossRevocationOddFrameAndObserverFailureDoNotEmitUnverifiedPcm() {
        val observer = Observer()
        val reader = StereoCaptureContract.Reader(observer)
        val mono = ShortArray(320) { 9 }
        var checks = 0
        assertNull(reader.read(mono, expected, { if (checks++ == 0) expected else expected.copy(channel1 = 14) },
            { true }) { pcm, _ -> pcm[0] = 5; pcm[1] = 6; 2 })
        assertEquals(0, observer.calls)
        assertTrue(mono.all { it == 0.toShort() })
        assertNull(reader.read(mono, expected, { expected }, { true }) { _, _ -> 3 })
        assertEquals(0, observer.calls)
        var allowed = true
        assertNull(reader.read(mono, expected, { expected }, { allowed }) { _, _ -> allowed = false; 2 })
        assertEquals(0, observer.calls)
        val broken = object : StereoPcmObserver {
            override fun onFrames(interleaved: ShortArray, frames: Int) { error("synthetic observer") }
            override fun onDiscontinuity() {}
        }
        assertNull(StereoCaptureContract.Reader(broken).read(mono, expected, { expected }, { true }) { _, _ -> 2 })
        assertTrue(mono.all { it == 0.toShort() })
    }

    @Test fun syntheticReaderOverheadMeasuredWithoutAndroidBinderOrEstimator() {
        val reader = StereoCaptureContract.Reader(object : StereoPcmObserver {
            override fun onFrames(interleaved: ShortArray, frames: Int) {}
            override fun onDiscontinuity() {}
        })
        val output = ShortArray(320)
        val pull: (ShortArray, Int) -> Int = { pcm, count -> pcm.fill(7); count }
        fun once() = reader.read(output, expected, { expected }, { true }, pull)
        repeat(1000) { once() }
        val timings = LongArray(5000) {
            val start = System.nanoTime()
            check(once() == 320)
            System.nanoTime() - start
        }.sortedArray()
        println("STEREO SYNTHETIC HOST ONLY p50_ns=${timings[2500]} p95_ns=${timings[4750]} (no Android or estimator)")
    }

    @Test fun fallbackCapacityRetainsHistoricalEstimatedLoss() {
        var now = 0L
        val monitor = DictationBacklogMonitor(320_000) { now }
        monitor.onRead(320)
        now += 25_000_000_000
        assertEquals(DictationBacklogMonitor.Level.LOST, monitor.onRead(320))
        monitor.updateCapacity(16000)
        assertEquals(DictationBacklogMonitor.Level.LOST, monitor.onRead(320))
    }

    @Test fun stereoBacklogCapacityUsesFramesAndExistingMonoSizesStay() {
        assertEquals(listOf(640_000, 1280), DictationRecordBuffer.sizes(1024))
        assertEquals(listOf(1_280_000, 2560), DictationRecordBuffer.sizes(1024, 2))
    }
}

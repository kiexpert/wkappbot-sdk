package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class LocalPcmCaptureTest {
    private class Fake : LocalPcmCapture.Source {
        var device: Int? = 1
        var duringRead: () -> Unit = {}
        var reads = 0
        var releases = 0
        var lent: ShortArray? = null
        override fun read(buffer: ShortArray): Int {
            reads++
            buffer[0] = 1900
            lent = buffer
            duringRead()
            return 1
        }
        override fun activeDeviceId() = device
        override fun close() { releases++ }
    }
    private val results = OfflineDictationResults(sink = { _, _, _, _, _ ->
        OfflineDictationResults.Write.INSERTED
    })
    private val lifecycle = DictationCaptureLifecycle(results)
    private val owner = lifecycle.start(true, true, true, true)!!
    private val source = Fake()
    private val routes = mutableListOf<OfflineDictationResults.Route>()
    private var allowed = true
    private fun capture(mic: Fake = source) = LocalPcmCapture(lifecycle, owner, mic, { allowed }) { route, samples, n ->
        assertEquals(1, n)
        assertEquals(1900, samples[0].toInt())
        routes.add(route)
    }

    @Test fun wipeAfterEveryReadAndRetireRouteWhenDeviceChanges() {
        val pump = capture()
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        assertTrue(source.lent!!.all { it == 0.toShort() })
        val old = results.beginUtterance(routes.single())!!
        source.device = 2
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        assertNotSame(routes[0], routes[1])
        assertFalse(results.partial(old, 0, "옛 음성", true))
    }

    @Test fun muteOrDeviceChangeDuringReadDropsFrame() {
        val pump = capture()
        source.duringRead = { source.device = 2 }
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        source.device = null
        source.duringRead = {}
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertTrue(routes.isEmpty())
        assertTrue(source.lent!!.all { it == 0.toShort() })
    }

    @Test fun revocationDuringReadReleasesOnceAndDropsJustReadAudio() {
        val pump = capture()
        source.duringRead = { allowed = false }
        assertEquals(LocalPcmCapture.Tick.CLOSED, pump.tick())
        pump.close()
        assertEquals(1, source.releases)
        assertTrue(routes.isEmpty())
        assertTrue(source.lent!!.all { it == 0.toShort() })
    }

    @Test fun oldWorkerCannotReadOrCloseReplacementSession() {
        val old = capture()
        val replacement = capture(Fake())
        assertEquals(LocalPcmCapture.Tick.CLOSED, old.tick())
        assertEquals(0, source.reads)
        assertEquals(1, source.releases)
        assertEquals(LocalPcmCapture.Tick.FRAME, replacement.tick())
    }

    /** Like AudioRecord: frames queue up while nobody reads, and are handed out oldest first. */
    private class Queued : LocalPcmCapture.Source {
        val frames = java.util.ArrayDeque<Short>()
        override fun read(buffer: ShortArray): Int {
            val value = frames.pollFirst() ?: return 0
            buffer.fill(value)
            return buffer.size
        }
        override fun activeDeviceId() = 1
        override fun close() {}
    }

    @Test fun framesArrivingDuringASlowDecodeAreAllDeliveredInOrder() {
        val mic = Queued()
        val delivered = mutableListOf<Short>()
        val pump = LocalPcmCapture(lifecycle, owner, mic, { true }) { _, samples, n ->
            assertEquals(320, n)
            delivered.add(samples[0])
            // The first frame triggers a long "decode": 3 s of speech (150 frames) arrives meanwhile.
            if (delivered.size == 1) (2..151).forEach { mic.frames.add(it.toShort()) }
        }
        mic.frames.add(1)
        var pauses = 0
        var ticks = 0
        do {
            pump.tick()
            if (!pump.backlogged) pauses++
        } while (++ticks < 1000 && mic.frames.isNotEmpty())
        assertEquals((1..151).map { it.toShort() }, delivered)
        assertEquals(0, pauses) // no pause while the backlog drains
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertFalse(pump.backlogged)
    }

    /** Replacement has the same routed device ID even when the recorder changed. */
    private class Restarting : LocalPcmCapture.Source {
        var now = 0L
        var nextCapacity: Int? = null
        var openingDelay = 0L
        private var restarted: Long? = null
        override var capacitySamples = 320_000
            private set
        override fun read(buffer: ShortArray): Int {
            val replacement = nextCapacity
            if (replacement != null) {
                restarted = now
                now += openingDelay
                capacitySamples = replacement
                nextCapacity = null
                return 0
            }
            buffer.fill(1)
            return buffer.size
        }
        override fun takeRestartNanos() = restarted.also { restarted = null }
        override fun activeDeviceId() = 1
        override fun close() {}
    }

    private fun verifyRecorderLoss(replacementCapacity: Int) {
        val mic = Restarting()
        val pump = LocalPcmCapture(lifecycle, owner, mic, { true }, { mic.now }) { route, _, _ -> routes.add(route) }
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        val old = results.beginUtterance(routes.single())!!
        mic.now += 2_000_000_000L // 2s unread old-record backlog, not overflow
        mic.nextCapacity = replacementCapacity
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertEquals(DictationBacklogMonitor.Level.LOST, pump.backlogLevel)
        assertFalse(results.partial(old, 0, "옛 음성", true))
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        assertNotSame(routes[0], routes[1])
        assertEquals(DictationBacklogMonitor.Level.LOST, pump.backlogLevel)
    }

    @Test fun sameCapacityRecorderReplacementReportsUnreadLoss() = verifyRecorderLoss(320_000)
    @Test fun changedCapacityRecorderReplacementReportsUnreadLoss() = verifyRecorderLoss(640)

    @Test fun emptyRecorderReplacementDoesNotCountOpeningDelayAsLoss() {
        val mic = Restarting()
        val pump = LocalPcmCapture(lifecycle, owner, mic, { true }, { mic.now }) { _, _, _ -> }
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        mic.openingDelay = 25_000_000_000L
        mic.nextCapacity = 320_000 // no time elapsed from completed read to retirement
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, pump.backlogLevel)
        assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, pump.backlogLevel)
    }

    @Test fun recorderReplacementPreservesPreviouslyReportedLoss() {
        val mic = Restarting()
        val pump = LocalPcmCapture(lifecycle, owner, mic, { true }, { mic.now }) { _, _, _ -> }
        pump.tick()
        mic.now += 25_000_000_000L
        assertEquals(DictationBacklogMonitor.Level.LOST, pump.refreshBacklogEstimate())
        mic.nextCapacity = 640
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertEquals(DictationBacklogMonitor.Level.LOST, pump.backlogLevel)
        pump.tick()
        assertEquals(DictationBacklogMonitor.Level.LOST, pump.backlogLevel)
    }

    @Test fun replacementBeforeFirstReadDoesNotInventQueuedLoss() {
        val mic = Restarting()
        val pump = LocalPcmCapture(lifecycle, owner, mic, { true }, { mic.now }) { _, _, _ -> }
        mic.now = 2_000_000_000L
        mic.nextCapacity = 640
        assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, pump.backlogLevel)
    }

    @Test fun refusedLargeRecordBufferFallsBackToTheSmallOne() {
        val asked = mutableListOf<Int>()
        val opened = DictationRecordBuffer.open(1024) { bytes -> asked.add(bytes); bytes.takeIf { it < 100_000 } }
        assertEquals(listOf(640_000, 1280), asked)
        assertEquals(1280, opened)
        assertEquals(640_000, DictationRecordBuffer.open(1024) { it })
        assertNull(DictationRecordBuffer.open<Int>(1024) { null })
    }
}

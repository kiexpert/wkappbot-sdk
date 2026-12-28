package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class LocalPcmCaptureTest {
    private class Fake : LocalPcmCapture.Source {
        var device: Int? = 1
        var deviceProbe: () -> Int? = { device }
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
        override fun activeDeviceId() = deviceProbe()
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

    @Test fun monoMissingPrimaryAdmitsOnlyCorroboratedSameSessionInput() {
        data class Recording(val session: Int = 7, val muted: Boolean = false)
        var config = Recording()
        var configured: StereoCaptureContract.InputDevice? = StereoCaptureContract.InputDevice(11, true)
        var primary: StereoCaptureContract.InputDevice? = null
        var changeDuringProbe = false
        var queried = 0
        source.device = null // Baseline: primary-only mono route discards the read.
        capture().use { pump ->
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            assertTrue(routes.isEmpty())
            assertTrue(source.lent!!.all { it == 0.toShort() })

            // Exact route corroboration used by AndroidDictationPcmSource,
            // exercised through the production LocalPcmCapture admission path.
            source.deviceProbe = {
                val result = StereoCaptureContract.corroborateDevice(
                    config, { 7 }, { true }, { it.session }, { it.muted },
                    { if (changeDuringProbe && queried++ > 0) StereoCaptureContract.InputDevice(12, true) else primary },
                    { configured }, { config },
                )
                (result as? StereoCaptureContract.DeviceProbe.Ready)?.id
            }
            assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
            assertEquals(1, routes.size)
            val old = routes.single()

            configured = null
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            assertFalse(old.isAuthorized())
            configured = StereoCaptureContract.InputDevice(11, false)
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            configured = StereoCaptureContract.InputDevice(11, true)
            config = Recording(session = 8)
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            config = Recording(muted = true)
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            config = Recording()
            changeDuringProbe = true
            queried = 0
            // First probe sees null primary then conflicting primary; later
            // lookup may see that new primary but the crossing read is dropped.
            assertEquals(LocalPcmCapture.Tick.WAIT, pump.tick())
            assertEquals(1, routes.size)
            assertTrue(source.lent!!.all { it == 0.toShort() })

            changeDuringProbe = false
            primary = StereoCaptureContract.InputDevice(11, true)
            assertEquals(LocalPcmCapture.Tick.FRAME, pump.tick())
            assertEquals(2, routes.size)
            assertNotSame(old, routes.last())
        }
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

    @Test fun refusedLargeRecordBufferFallsBackToTheSmallOne() {
        val asked = mutableListOf<Int>()
        val opened = DictationRecordBuffer.open(1024) { bytes -> asked.add(bytes); bytes.takeIf { it < 100_000 } }
        assertEquals(listOf(640_000, 1280), asked)
        assertEquals(1280, opened)
        assertEquals(640_000, DictationRecordBuffer.open(1024) { it })
        assertNull(DictationRecordBuffer.open<Int>(1024) { null })
    }

    @Test fun fallbackRevokesSameDeviceBeforeReopenAndCreatesNewRoute() {
        var pending=false; var fail=false; var restarts=0; var accepted=0
        val mic=object:LocalPcmCapture.Source {
            override val needsRestart get()=pending
            override fun activeDeviceId()=1
            override fun read(buffer:ShortArray):Int {
                if(fail){pending=true;fail=false;return 0}
                buffer.fill(42);return buffer.size
            }
            override fun restartAfterDiscontinuity():Boolean {
                assertEquals(DictationCaptureLifecycle.State.INTERRUPTED,lifecycle.state)
                assertFalse(routes.single().isAuthorized())
                pending=false;restarts++;return true
            }
            override fun frameAccepted(){accepted++}
            override fun close(){}
        }
        LocalPcmCapture(lifecycle,owner,mic,{allowed}) { route,_,_ -> routes.add(route) }.use { pump ->
            assertEquals(LocalPcmCapture.Tick.FRAME,pump.tick())
            fail=true
            assertEquals(LocalPcmCapture.Tick.WAIT,pump.tick())
            assertFalse(routes.single().isAuthorized())
            assertEquals(0,restarts)
            assertEquals(LocalPcmCapture.Tick.WAIT,pump.tick())
            assertEquals(1,restarts)
            assertEquals(LocalPcmCapture.Tick.FRAME,pump.tick())
            assertNotSame(routes[0],routes[1])
            assertEquals(2,accepted)
            // Route discontinuity is definite; discarded platform audio is only
            // an estimate. Do not invent loss if the old buffer was empty.
            assertEquals(if (pump.estimatedLostSamples > 0) DictationBacklogMonitor.Level.LOST
                else DictationBacklogMonitor.Level.KEEPING_UP, pump.backlogLevel)
        }
    }
}

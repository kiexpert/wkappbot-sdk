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
}

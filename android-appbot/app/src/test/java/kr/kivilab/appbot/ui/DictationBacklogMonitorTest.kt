package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.DictationBacklogMonitor.Level
import org.junit.Assert.*
import org.junit.Test

class DictationBacklogMonitorTest {
    private var now = 0L
    private val monitor = DictationBacklogMonitor(320_000) { now }
    private fun seconds(s: Double) { now += (s * 1_000_000_000).toLong() }

    @Test fun behindThenCaughtUp() {
        assertEquals(Level.KEEPING_UP, monitor.onRead(320))
        seconds(12.0)
        assertEquals(Level.BEHIND, monitor.onRead(320))
        assertEquals(Level.KEEPING_UP, monitor.onRead(16_000 * 11))
    }

    @Test fun overflowIsReportedAndStaysReported() {
        monitor.onRead(320)
        seconds(25.0)
        assertEquals(Level.LOST, monitor.onRead(320))
        assertEquals(Level.LOST, monitor.onRead(320_000))
        assertEquals(Level.KEEPING_UP, monitor.currentPressureLevel)
        seconds(1.0)
        assertEquals(Level.LOST, monitor.onRead(16_000))
    }

    @Test fun silentStartAndSmallBufferJitterAreNotLoss() {
        val small = DictationBacklogMonitor(640) { now }
        seconds(5.0)
        assertEquals(Level.KEEPING_UP, small.onRead(0))
        small.onRead(320)
        seconds(0.3)
        assertEquals(Level.KEEPING_UP, small.onRead(320))
    }

    @Test fun dotprodNeedsEveryCore() {
        val fast = "Features\t: fp asimd asimdhp fphp asimddp"
        assertTrue(DictationNativeLibrary.supportsDotprod("$fast\n$fast"))
        assertFalse(DictationNativeLibrary.supportsDotprod("$fast\nFeatures\t: fp asimd"))
        assertFalse(DictationNativeLibrary.supportsDotprod("processor : 0"))
    }
}

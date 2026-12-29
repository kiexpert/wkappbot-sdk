package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class WkHushCaptureMetricsTest {
    @Test fun preservesRealPeakAcrossRouteResetAndCountsUnavailableFrames() {
        val metrics = WkHushCaptureTracker.Metrics()
        val first = metrics.frame(WkHushCaptureTracker.Counts(2, 5, 8, 1, 5, 1))
        assertEquals(5, first.capturePeak)
        assertEquals(1L, first.fedFrames)
        metrics.resetRoute()
        val next = metrics.frame(WkHushCaptureTracker.Counts(1, 1, 1, 0, 0, 0))
        assertEquals(5, next.capturePeak)
        assertEquals(1, next.counts?.active)
        assertEquals(1L, next.routeResets)
        val failed = metrics.frame(null)
        assertNull(failed.counts)
        assertEquals(2L, failed.fedFrames)
        assertEquals(1L, failed.droppedFrames)
    }
}

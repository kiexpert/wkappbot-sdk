package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationMetricHistoryTest {
    @Test fun samplesOnlyWhenDueAndCapsWithoutFabricatingBackfill() {
        var clock = 0L
        var reads = 0
        val ring = DictationMetricHistory({ clock }, capacity = 2)
        fun sample() = ring.sampleIfDue({ true }) {
            reads++
            DictationMetricHistory.Values(clock, null)
        }
        sample()
        clock = 499; sample()
        assertEquals(1, reads)
        clock = 500; sample()
        val original = ring.snapshot()
        clock = 3500; sample()
        assertEquals(3, reads)
        assertEquals(listOf(500L, 3500L), ring.snapshot().map { it.monotonicMs })
        assertEquals(listOf(0L, 500L), original.map { it.monotonicMs })
    }

    @Test fun missingInvalidBackwardAndRevocationRemainUnknownOrAbsent() {
        var clock = 500L
        var granted = true
        val ring = DictationMetricHistory({ clock })
        ring.sampleIfDue({ true }) { DictationMetricHistory.Values(-1, Float.NaN) }
        assertTrue(ring.snapshot().isEmpty())
        ring.sampleIfDue({ true }) { DictationMetricHistory.Values(null, 0.5f) }
        clock = 499
        ring.sampleIfDue({ true }) { error("backward clock must not read") }
        clock = 1000
        ring.sampleIfDue({ granted }) { granted = false; DictationMetricHistory.Values(10, 1f) }
        assertEquals(listOf(DictationMetricHistory.Point(500L, null, 0.5f)), ring.snapshot())
        ring.close()
        assertTrue(ring.snapshot().isEmpty())
        ring.sampleIfDue({ true }) { error("closed history never reads") }
        assertTrue(ring.snapshot().isEmpty())
    }
}

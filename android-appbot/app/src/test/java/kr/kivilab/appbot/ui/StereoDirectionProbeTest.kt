package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class StereoDirectionProbeTest {
    @Test fun capabilityOnlyAfterFramesAndClearsOnDiscontinuity() {
        val probe = StereoDirectionProbe()
        assertFalse(probe.snapshot().verifiedStereo)
        probe.onFrames(ShortArray(640), 0)
        assertFalse(probe.snapshot().verifiedStereo)
        probe.onFrames(ShortArray(640), 320)
        assertTrue(probe.snapshot().verifiedStereo)
        assertFalse(probe.snapshot().directionCandidate)
        probe.onDiscontinuity()
        assertFalse(probe.snapshot().verifiedStereo)
        assertFalse(probe.snapshot().directionCandidate)
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class StereoStartupMemoryTest {
    private val phone = StereoStartupMemory.deviceKey(listOf(2 to 15, 1 to 15))
    private val headset = StereoStartupMemory.deviceKey(listOf(1 to 15, 2 to 15, 7 to 22))
    private val figures = StereoStartupMemory.Sample(StereoCaptureContract.Signal(8000, 1, 2, 100, 90), "mic")

    @Test fun theExtraSampleIsTakenOncePerProcessEvenAcrossDeviceChanges() {
        val memory = StereoStartupMemory()
        memory.observeDevices(phone)
        assertTrue(memory.claimSample())
        assertFalse(memory.claimSample())
        memory.observeDevices(headset)
        assertFalse(memory.claimSample())
    }

    @Test fun aMappingRejectionShortensTheWaitUntilTheInputDevicesChange() {
        val memory = StereoStartupMemory()
        memory.observeDevices(phone)
        assertEquals(StereoCaptureContract.STARTUP_PROBES, memory.startupProbes())
        memory.mappingRejected()
        memory.keep(figures)
        memory.observeDevices(StereoStartupMemory.deviceKey(listOf(1 to 15, 2 to 15))) // same set, other order
        assertEquals(StereoStartupMemory.SHORT_PROBES, memory.startupProbes())
        assertEquals(figures, memory.kept())
        memory.observeDevices(headset)
        assertEquals(StereoCaptureContract.STARTUP_PROBES, memory.startupProbes())
        assertNull(memory.kept())
    }

    @Test fun anUnlistableDeviceSetNeverShortensTheWait() {
        val memory = StereoStartupMemory()
        memory.observeDevices(null)
        memory.mappingRejected()
        assertEquals(StereoCaptureContract.STARTUP_PROBES, memory.startupProbes())
        memory.observeDevices(phone)
        memory.mappingRejected()
        memory.observeDevices(null)
        assertEquals(StereoCaptureContract.STARTUP_PROBES, memory.startupProbes())
    }

    /** A route that stays missing: fifty probes the first time, five once the mapping is known to be rejected. */
    @Test fun theShortBudgetIsTheOneTheStartupWaitUses() {
        val missing = StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
        val memory = StereoStartupMemory()
        memory.observeDevices(phone)
        fun pauses(): Int {
            var pauses = 0
            StereoCaptureContract.awaitStartup({ true }, { missing }, { pauses++ }, memory.startupProbes())
            return pauses
        }
        assertEquals(49, pauses())
        memory.mappingRejected()
        assertEquals(4, pauses())
    }
}

package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoreVersionOrderTest {
    private data class Bundle(val version: String, val marker: String, val loadable: Boolean = true)

    private fun boot(installed: Bundle?, bundled: Bundle?) =
        firstUsableCore(installed, bundled, { it.version }) { bundle -> bundle.marker.takeIf { bundle.loadable } }

    @Test fun apkUpgradeSupersedesOlderInstalledRuntime() {
        assertEquals("bundled", boot(Bundle("1.0.9", "installed"), Bundle("1.0.10", "bundled")))
    }

    @Test fun newestInstalledRuntimeStillWins() {
        assertEquals("installed", boot(Bundle("1.1.0", "installed"), Bundle("1.0.10", "bundled")))
    }

    @Test fun equalVersionsKeepVerifiedInstalledPrecedence() {
        assertEquals("installed", boot(Bundle("1.1", "installed"), Bundle("1.1.0", "bundled")))
    }

    @Test fun unusableNewerBundleFallsBackToOlderVerifiedOne() {
        assertEquals("installed", boot(Bundle("1.0.0", "installed"), Bundle("2.0.0", "bundled", false)))
        assertEquals("bundled", boot(Bundle("2.0.0", "installed", false), Bundle("1.0.0", "bundled")))
    }

    @Test fun absentOrUnusableCandidatesFailClosed() {
        assertEquals("bundled", boot(null, Bundle("1.0.0", "bundled")))
        assertNull(boot(Bundle("1.0.0", "installed", false), null))
        assertNull(boot(null, null))
    }
}

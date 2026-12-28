package kr.kivilab.appbot

import kr.kivilab.appbot.guard.LiteShellGate
import org.junit.Assert.*
import org.junit.Test

class HarnessTimeoutVerdictTest {
    @Test fun exit124IsANamedRetryableRefusalNotABareCode() {
        for (code in listOf(124, 137)) {
            val v = LiteShellGate.verdictFor(code, "")!!
            assertTrue(v.contains("harness_timeout")); assertTrue(v.contains("requestId")); assertFalse(v.contains("종료 코드"))
        }
    }
    @Test fun allowRefuseAndOtherErrorsKeepTheirMeaning() {
        assertNull(LiteShellGate.verdictFor(0, ""))
        assertEquals("no", LiteShellGate.verdictFor(2, "no"))
        assertTrue(LiteShellGate.verdictFor(1, "")!!.contains("종료 코드 1"))
        assertNotNull(LiteShellGate.verdictFor(0, "stray output"))
    }
}

package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class SensitivePageTest {
    @Test fun aPageWithoutASensitiveFieldMayBeCaptured() {
        assertNull(SensitivePage.refusal("false"))
    }
    @Test fun aSensitiveFieldRefusesAndNamesBrowserNeedHuman() {
        val msg = SensitivePage.refusal("true")
        assertNotNull(msg)
        assertTrue(msg!!.contains("browser_need_human"))
        assertEquals(SensitivePage.REFUSAL_SENSITIVE, msg)
    }
    @Test fun anUnknownAnswerRefusesAndNamesBrowserNeedHuman() {
        for (answer in listOf(null, "", "null", "undefined", "\"true\"", "1", "yes")) {
            val msg = SensitivePage.refusal(answer)
            assertEquals("answer=$answer", SensitivePage.REFUSAL_UNKNOWN, msg)
            assertTrue(msg!!.contains("browser_need_human"))
        }
    }
    @Test fun surroundingWhitespaceOfTheAnswerIsIgnored() {
        assertNull(SensitivePage.refusal(" false\n"))
        assertEquals(SensitivePage.REFUSAL_SENSITIVE, SensitivePage.refusal("true "))
    }
    @Test fun theProbeIsOneExpressionThatNeverReadsAFieldValue() {
        assertTrue(SensitivePage.PROBE.trimStart().startsWith("(function () {"))
        assertTrue(SensitivePage.PROBE.trimEnd().endsWith("})()"))
        assertFalse(SensitivePage.PROBE.contains(".value"))
    }
}

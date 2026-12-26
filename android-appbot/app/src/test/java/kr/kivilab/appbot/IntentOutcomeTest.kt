package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class IntentOutcomeTest {
    private val delete = "android.intent.action.DELETE"

    @Test fun noNewWindowIsNotOk() {
        var looks = 0
        val reply = IntentOutcome.of(delete, setOf("1:a:A"), { looks++; setOf("1:a:A") }, {})
        assertFalse(reply.getBoolean("ok"))
        assertEquals("activity_not_observed", reply.getString("error"))
        assertTrue(reply.getString("detail").contains("a11y_windows"))
        assertTrue(looks > 1)
    }

    @Test fun aNewWindowIsOk() {
        var looks = 0
        val reply = IntentOutcome.of(delete, setOf("1:a:A"),
            { if (looks++ < 2) setOf("1:a:A") else setOf("1:a:A", "7:installer:Uninstall") }, {})
        assertTrue(reply.getBoolean("ok"))
        assertTrue(reply.getBoolean("verified"))
        assertEquals("7:installer:Uninstall", reply.getString("window"))
    }

    @Test fun withoutAWindowListTheAnswerSaysItIsUnverified() {
        val reply = IntentOutcome.of(delete, null, { null }, {})
        assertTrue(reply.getBoolean("ok"))
        assertFalse(reply.getBoolean("verified"))
    }
}

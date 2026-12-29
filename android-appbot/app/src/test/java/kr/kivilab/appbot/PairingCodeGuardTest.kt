package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeGuardTest {
    private val code = "0a1b2c3d4e5f60718293a4b5"
    private var made = 0
    private fun gate(prompt: LockPrompt = LockPrompt()) = PairingCodeGate(prompt) { made++; code }

    @Test fun aTapAloneMakesNoCodeAndTheScreenLockDoes() {
        val g = gate()
        assertTrue(g.tap())
        assertEquals(0, made)
        assertFalse(g.tap()) // the prompt is already open
        assertNull(g.closed(false))
        assertNull(g.closed(true)) // nothing was asked any more
        assertEquals(0, made)
        g.tap()
        assertEquals(code, gate(LockPrompt(g.prompt.askedFor)).closed(true)) // after the activity was recreated
        assertEquals(1, made)
    }

    @Test fun theCodeNodeReadsAsHiddenSoNoPieceOfTheCodeCanBeFound() {
        for (id in listOf("chatgpt_pairing_code", "kr.kivilab.appbot:id/chatgpt_pairing_code")) {
            assertEquals(ScreenSecret.HIDDEN, ScreenSecret.nodeText(id, code))
            assertFalse(ScreenSecret.nodeText(id, code).contains(code.take(3)))
        }
        assertEquals(code, ScreenSecret.nodeText("some_other_row", code))
        assertEquals("", ScreenSecret.nodeText("chatgpt_pairing_code", ""))
    }

    @Test fun aReplyThatHoldsTheLiveCodeByAnyRoadIsScrubbed() {
        val reply = JSONObject().put("result", JSONObject().put("content", "tree: $code and ${code.uppercase()}"))
        val out = ScreenSecret.scrub(reply, code).toString()
        assertFalse(out.contains(code, true))
        assertTrue(out.contains(ScreenSecret.HIDDEN))
        assertTrue(ScreenSecret.scrub(reply, null) === reply)
        val clean = JSONObject().put("ok", true)
        assertTrue(ScreenSecret.scrub(clean, code) === clean)
    }

    @Test fun aToolClickOnCopyIsRefused() {
        var now = 1_000_000L
        val tools = ToolActivity { now }
        assertFalse(tools.during { tools.ownerMayEnable() })
        assertFalse(tools.ownerMayEnable()) // the click a tool queued runs after its call returned
        now += WindowCapturePolicy.OWNER_QUIET_MS
        assertTrue(tools.ownerMayEnable())
    }
}

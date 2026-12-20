package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpGateStageTest {
    private val gate = McpActionGate()
    private fun before(s: String?, tool: String, args: JSONObject = JSONObject(), debuggable: Boolean = true, bypassed: Boolean = false, refusals: MutableList<String> = mutableListOf()) =
        McpGateStage.before(gate, s, tool, args, bypassed, debuggable) { refusals += it.getJSONArray("content").getJSONObject(0).getString("text") }

    @Test fun anActionWithNoSessionIsRefusedAndCounted() {
        val seen = mutableListOf<String>()
        val o = before(null, "a11y_click", refusals = seen) as McpGateStage.Outcome.Answer
        assertTrue(o.refused); assertTrue(o.result.getJSONArray("content").getJSONObject(0).getString("text").startsWith("REFUSED[no-session-lock]")); assertEquals(1, seen.size)
    }

    @Test fun theGateProbeIsAnsweredWithoutRunningTheToolOnlyOnDebuggableBuilds() {
        gate.check("s1", "wkappbot_cli", JSONObject().put("args", org.json.JSONArray(listOf("skill", "search", "a", "b", "c"))))
        gate.markOnloadServed("s1")
        val probe = JSONObject().put("__gate_probe", true)
        val a = before("s1", "a11y_click", probe) as McpGateStage.Outcome.Answer
        assertFalse(a.refused); assertEquals("gate_probe: allowed (tool not run)", a.result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertSame(McpGateStage.Outcome.Proceed, before("s1", "a11y_click", probe, debuggable = false))
    }

    @Test fun aDebugTransportFlagCannotOverrideAnExplicitlyEnforcingGate() {
        gate.listRequired = true
        val o = before("s1", "a11y_tree", bypassed = true) as McpGateStage.Outcome.Answer
        assertTrue(o.refused)
    }

    @Test fun theBypassSkipsTheLocksAndTheBriefingIsAppendedOnceAfterTheToolsOwnResult() {
        assertSame(McpGateStage.Outcome.Proceed, before("s2", "a11y_click", bypassed = true))
        val r = McpGateStage.textResult("{\"ok\":true}", false)
        McpGateStage.appendBriefing(gate, "s2", r)
        assertEquals(2, r.getJSONArray("content").length()); assertEquals("{\"ok\":true}", r.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(McpActionGate.BRIEFING, r.getJSONArray("content").getJSONObject(1).getString("text"))
        val again = McpGateStage.textResult("x", false); McpGateStage.appendBriefing(gate, "s2", again); McpGateStage.appendBriefing(gate, null, again)
        assertEquals(1, again.getJSONArray("content").length())
    }
}

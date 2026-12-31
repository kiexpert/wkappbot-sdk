package kr.kivilab.appbot

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** The exact Agent.cmd call a ChatGPT client sends through wkappbot_cli. */
class AgentDispatchDotFormTest {
    private val brief = "wkappbot skill read agent-on-load\nwkappbot skill read agy-root-reflection\n" +
        "wkappbot skill read android-appbot-a11y-mcp-app-howto\nRead-only: count the wkappbot_cli entries."
    private val argv = listOf("exec", "Agent.cmd", "--model", "agy", "--brief", brief)

    @Test fun theArrayFormParsesWithTheBriefWhole() {
        assertTrue(AgentDispatch.matches(argv))
        val p = AgentDispatch.parse(argv) { null } as AgentDispatch.Parsed.Ok
        assertEquals("agy", p.request.model)
        assertEquals(brief, p.request.brief)
    }

    @Test fun threeSkillReadsPassTheGuardAndTwoAreRefused() {
        assertNull(AgentDispatch.guard("agy", brief))
        assertNotNull(AgentDispatch.guard("agy", "wkappbot skill read agent-on-load\nwkappbot skill read agy-root-reflection\nno third read"))
        assertNotNull(AgentDispatch.guard("agy", "wkappbot skill read agent-on-load\nwkappbot skill read haiku-reflection\nwkappbot skill read android-appbot-a11y-mcp-app-howto\nno agy reflection"))
        val missing = AgentDispatch.guard("agy", "wkappbot skill read agent-on-load\nwkappbot skill read haiku-reflection\nwkappbot skill read android-appbot-a11y-mcp-app-howto\nno agy reflection")!!
        assertTrue(missing.startsWith("REFUSED[reflection-lock]:"))
        assertTrue(missing.contains("wkappbot skill read agy-root-reflection"))
    }

    @Test fun onlyASectorCallSentAsOneStringIsRefused() {
        assertTrue(AgentDispatch.sentAsString("exec Agent.cmd --model agy --brief hello there"))
        assertFalse(AgentDispatch.sentAsString(JSONArray(argv)))
        assertFalse(AgentDispatch.sentAsString("a11y tree"))
        assertFalse(AgentDispatch.sentAsString(null))
    }
}

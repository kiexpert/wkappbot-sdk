package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkillLockRemedyTest {
    /** A first read with the default budget is cut and never counts: the refusal must name the call that opens the lock. */
    @Test fun theSkillsRefusalNamesAnUncutReadCall() {
        val gate = McpActionGate().apply { setRequired(RequiredSkills("v1", mapOf("on-load" to "h"))); listRequired = true }
        val refusal = gate.check("s1", "a11y_click", JSONObject()) as McpActionGate.Decision.Refuse
        val call = Regex("\\{\"args\".*?\\}").find(refusal.text)?.value
        assertNotNull(refusal.text, call)
        val args = JSONObject(call!!)
        assertEquals(JSONArray(listOf("skill", "read", "on-load")).toString(), args.getJSONArray("args").toString())
        assertTrue(args.getInt("budget") >= 100_000)
    }
}

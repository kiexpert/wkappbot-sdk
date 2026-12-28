package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's road to the public skill catalogue (/skills/mcp) for a session that never meets the gateway. */
class SkillCatalogueTest {
    private fun reply(text: String, isError: Boolean = false) = JSONObject().put("jsonrpc", "2.0").put("id", 1)
        .put("result", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", isError)).toString()

    @Test
    fun aSkillReadAsksThePublicCatalogueAndReturnsTheWholeBody() {
        var sent: JSONObject? = null
        val body = "# on-load (wkappbot-workflow)\n1. read me"
        val got = SkillCatalogue.answer(listOf("skill", "read", "on-load")) { req ->
            sent = JSONObject(req)
            200 to reply(SkillCatalogue.PUBLIC_NOTICE + body)
        }!!
        assertEquals(body, got.first)
        assertFalse(got.second)
        val params = sent!!.getJSONObject("params")
        assertEquals("wkappbot_cli", params.getString("name"))
        val args = params.getJSONObject("arguments").getJSONArray("args")
        assertEquals(listOf("skill", "read", "on-load"), (0 until args.length()).map { args.getString(it) })
        // The dispatcher's output stage bounds the answer; a budget asked here would hide a cut read from it.
        assertFalse(params.getJSONObject("arguments").has("budget"))
    }

    @Test
    fun aCatalogueErrorOrFailureIsAnErrorAnswerNeverAGrant() {
        assertNull(SkillCatalogue.answer(listOf("git", "read", "file", "{}")) { 200 to reply("x") })
        assertEquals("skill catalogue HTTP 503" to true,
            SkillCatalogue.answer(listOf("skill", "search", "a", "b", "c")) { 503 to "down" })
        assertEquals("skill catalogue unreachable: IOException" to true,
            SkillCatalogue.answer(listOf("skill", "read", "on-load")) { throw java.io.IOException("offline") })
        assertEquals("skill catalogue gave no answer" to true,
            SkillCatalogue.answer(listOf("skill", "read", "on-load")) { 200 to "not json" })
        assertEquals("skill catalogue gave no answer" to true,
            SkillCatalogue.answer(listOf("skill", "read", "on-load")) { 200 to JSONObject().put("error", JSONObject().put("code", -32601)).toString() })
        assertEquals("skill not found: nope (try: skill search nope)" to true,
            SkillCatalogue.answer(listOf("skill", "read", "nope")) { 200 to reply("skill not found: nope (try: skill search nope)", true) })
    }

    @Test
    fun aSearchAnswerIsReturnedAsTheCatalogueGaveIt() {
        val got = SkillCatalogue.answer(listOf("skill", "search", "rank15", "observation", "archive")) { 200 to reply("no matching skills") }!!
        assertEquals("no matching skills", got.first)
        assertFalse(got.second)
        assertTrue(SkillCatalogue.owns(listOf("reflex", "push", "branch")))
        assertFalse(SkillCatalogue.owns(listOf("version")))
    }
}

package kr.kivilab.appbot

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class OAuthClientRulesTest {
    @Before fun clean() = OAuthClientRules.clearForTest()

    @Test fun onlyTheKnownReturnAddressesRegister() {
        for (ok in listOf("https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback",
                "https://chatgpt.com/connector_platform_oauth_redirect", "https://chatgpt.com/connector/oauth/abcdefgh1234"))
            assertTrue(ok, OAuthClientRules.redirectAllowed(ok))
        for (no in listOf("https://claude.ai.evil.example/api/mcp/auth_callback", "https://evil.example/steal", "http://claude.ai/api/mcp/auth_callback",
                "https://chatgpt.com/connector/oauth/abcdefgh1234?x=1", ""))
            assertFalse(no, OAuthClientRules.redirectAllowed(no))
    }

    @Test fun aKnownServiceKeepsItsOwnNameWhateverItClaims() {
        assertEquals("Claude", OAuthClientRules.label("https://claude.ai/api/mcp/auth_callback", "ChatGPT"))
        assertEquals("ChatGPT", OAuthClientRules.label("https://chatgpt.com/connector/oauth/abcdefgh1234", "Claude"))
    }

    @Test fun anotherServiceIsNotShownAsChatGpt() {
        assertEquals("Pickle", OAuthClientRules.label("https://ai.example/cb", " Pickle\n"))
        assertEquals("ai.example", OAuthClientRules.label("https://ai.example/cb", ""))
        assertEquals("AI", OAuthClientRules.label("not an address", ""))
    }

    @Test fun aRefusalKeepsTheHostAndDropsPathAndQuery() {
        OAuthClientRules.noteRefused(JSONArray().put("https://ai.example/cb/secret-path?token=abc"), "Pickle", 7L)
        val row = OAuthClientRules.refusedReport().getJSONObject(0)
        assertEquals("Pickle", row.getString("name")); assertEquals("ai.example", row.getJSONArray("hosts").getString(0))
        assertEquals(7L, row.getLong("at")); assertFalse(row.toString().contains("secret")); assertFalse(row.toString().contains("abc"))
    }

    @Test fun repeatsAreOneRowAndOnlyTheLastFiveStay() {
        repeat(3) { OAuthClientRules.noteRefused(JSONArray().put("https://ai.example/cb"), "Same", it.toLong()) }
        assertEquals(1, OAuthClientRules.refusedReport().length())
        assertEquals(2L, OAuthClientRules.refusedReport().getJSONObject(0).getLong("at"))
        for (i in 0 until 9) OAuthClientRules.noteRefused(JSONArray().put("https://h$i.example/cb"), "n$i", i.toLong())
        assertEquals(5, OAuthClientRules.refusedReport().length())
        assertEquals("n8", OAuthClientRules.refusedReport().getJSONObject(4).getString("name"))
    }
}

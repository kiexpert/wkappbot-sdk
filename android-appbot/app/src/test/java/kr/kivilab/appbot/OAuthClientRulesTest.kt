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

    @Test fun aLocalCliLoopbackReturnAddressIsAllowed() {
        for (ok in listOf("http://127.0.0.1:1024/callback", "http://127.0.0.1:53682/callback",
                "http://127.0.0.1:65535/callback", "http://localhost:53682/callback",
                "http://127.0.0.1:39053/callback/BKj9umzr4ef_", "http://localhost:8080/callback/sqXrK_ZgopWE"))
            assertTrue(ok, OAuthClientRules.redirectAllowed(ok))
    }

    @Test fun loopbackLookAlikesAndOddFormsAreRefused() {
        for (no in listOf(
                "https://127.0.0.1:53682/callback",
                "https://example.invalid/callback",
                "http://127.0.0.1.evil.com:53682/callback",
                "http://localhost.evil.com:53682/callback",
                "http://127.0.0.1@evil.com:53682/callback",
                "http://user@127.0.0.1:53682/callback",
                "http://evil.com@127.0.0.1:53682/callback",
                "http://127.0.0.1:80/callback",
                "http://127.0.0.1:443/callback",
                "http://127.0.0.1:1023/callback",
                "http://127.0.0.1/callback",
                "http://127.0.0.1:/callback",
                "http://127.0.0.1:0/callback",
                "http://127.0.0.1:65536/callback",
                "http://127.0.0.1:08080/callback",
                "http://127.0.0.1:+53682/callback",
                "http://127.0.0.1:53682/callback?x=1",
                "http://127.0.0.1:53682/callback#frag",
                "http://127.0.0.1:53682/evil",
                "http://127.0.0.1:53682/callback/",
                "http://127.0.0.1:53682/callback/abc",
                "http://127.0.0.1:53682/callback/../evil",
                "http://127.0.0.1:53682/callback/%2e%2e",
                "http://127.0.0.1:53682/callback/a/b",
                "http://127.0.0.1:53682//callback",
                "http://127.0.0.2:53682/callback",
                "http://0.0.0.0:53682/callback",
                "http://127.1:53682/callback",
                "http://2130706433:53682/callback",
                "http://[::1]:53682/callback",
                "http://[::ffff:127.0.0.1]:53682/callback",
                "HTTP://127.0.0.1:53682/callback",
                "http://LOCALHOST:53682/callback",
                "http://127.0.0.1:53682/callback\r\n",
                "http://127.0.0.1:53682/callback ",
                "http://127.0.0.1:53682\\@evil.com/callback",
                "javascript://127.0.0.1:53682/callback",
                "http://127.0.0.1:53682/callback/" + "a".repeat(65)))
            assertFalse(no, OAuthClientRules.redirectAllowed(no))
    }

    @Test fun aLoopbackClientIsMarkedLocalAndNeverTakesAKnownServiceName() {
        assertEquals("Codex (local)", OAuthClientRules.label("http://127.0.0.1:53682/callback/BKj9umzr4ef_", "Codex"))
        assertEquals("Codex (local)", OAuthClientRules.label("http://localhost:53682/callback", " Codex\n"))
        assertEquals("Claude (local)", OAuthClientRules.label("http://127.0.0.1:53682/callback", "Claude"))
        assertEquals("ChatGPT (local)", OAuthClientRules.label("http://127.0.0.1:53682/callback", "ChatGPT"))
        assertEquals("Local CLI", OAuthClientRules.label("http://127.0.0.1:53682/callback", ""))
        assertEquals("Local CLI", OAuthClientRules.label("http://127.0.0.1:53682/callback", "  "))
        // The known cloud return addresses keep their own names unchanged.
        assertEquals("Claude", OAuthClientRules.label("https://claude.ai/api/mcp/auth_callback", "Codex"))
        assertEquals("ChatGPT", OAuthClientRules.label("https://chatgpt.com/connector_platform_oauth_redirect", "Codex"))
    }

    @Test fun aRefusedLoopbackKeepsOnlyTheHostAndNoPortOrPath() {
        OAuthClientRules.noteRefused(JSONArray().put("http://127.0.0.1:53682/callback/BKj9umzr4ef_?token=secret")
            .put("http://127.0.0.1@evil.example/cb"), "Codex", 9L)
        val row = OAuthClientRules.refusedReport().getJSONObject(0)
        assertEquals("Codex", row.getString("name"))
        val hosts = row.getJSONArray("hosts")
        assertEquals(listOf("127.0.0.1", "evil.example"), (0 until hosts.length()).map { hosts.getString(it) })
        assertFalse(row.toString().contains("53682")); assertFalse(row.toString().contains("secret"))
        assertFalse(row.toString().contains("BKj9"))
    }
}

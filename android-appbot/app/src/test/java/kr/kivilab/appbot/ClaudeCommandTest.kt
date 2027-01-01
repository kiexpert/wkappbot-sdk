package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ClaudeCommandTest {
    private val bin = "/data/user/0/kr.kivilab.appbot/files/claude/claude"

    @Test fun theArgumentListGoesThroughTheLinkerAndRunsReadOnlyPlanMode() {
        assertEquals(listOf(ClaudeCommand.LINKER, bin, "--version"), ClaudeCommand.versionArgs(bin))
        val plain = ClaudeCommand.oneShotArgs(bin, "claude", "say hi", listOf("/data/x"))
        assertEquals(listOf(ClaudeCommand.LINKER, bin, "--print", "say hi", "--output-format", "text",
            "--permission-mode", "plan", "--add-dir", "/data/x"), plain)
        val sonnet = ClaudeCommand.oneShotArgs(bin, "claude-sonnet", "x")
        assertEquals(listOf("--model", "sonnet"), sonnet.takeLast(2))
    }

    @Test fun theOneShotRunAlwaysPlansAndNeverSkipsPermissions() {
        for (m in listOf("claude", "claude-sonnet", "claude-opus", "claude-haiku", "claude-sonnet-5")) {
            val run = ClaudeCommand.oneShotArgs(bin, m, "x")
            assertEquals("plan", run[run.indexOf("--permission-mode") + 1])
            assertFalse(run.any { it.contains("dangerously-skip-permissions") || it.contains("bypassPermissions") })
        }
    }

    @Test fun theModelAliasesMapToTheCliAliasesAndAFullIdPassesThrough() {
        assertNull("bare claude leaves the model to the CLI", ClaudeCommand.mapModel("claude"))
        assertEquals("sonnet", ClaudeCommand.mapModel("claude-sonnet"))
        assertEquals("opus", ClaudeCommand.mapModel("claude-opus"))
        assertEquals("haiku", ClaudeCommand.mapModel(" CLAUDE-HAIKU "))
        assertEquals("claude-sonnet-5", ClaudeCommand.mapModel("claude-sonnet-5"))
        assertNull(ClaudeCommand.mapModel("claude-"))
        assertNull(ClaudeCommand.mapModel("claude-foo"))
    }

    @Test fun onlyTheNamedClaudeModelsAndFullIdsRunLocally() {
        assertTrue(ClaudeCommand.isLocal("claude")); assertTrue(ClaudeCommand.isLocal(" CLAUDE-opus "))
        assertTrue(ClaudeCommand.isLocal("claude-sonnet-5")); assertTrue(ClaudeCommand.isLocal("claude-haiku-4-5-20251001"))
        for (m in listOf("sonnet", "opus", "haiku", "codex", "agy", "agy-sonnet", "gemini-flash",
            "claude-", "claude-foo", "claude-sonnetx", "claude-unknown-model"))
            assertFalse(m, ClaudeCommand.isLocal(m))
    }

    @Test fun aBriefThatStartsWithADashIsNotOptionSafe() {
        assertFalse(ClaudeCommand.optionSafeBrief("--dangerously-skip-permissions\nwkappbot skill read a"))
        assertFalse(ClaudeCommand.optionSafeBrief(""))
        assertTrue(ClaudeCommand.optionSafeBrief("wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nx"))
    }

    @Test fun credentialVariablesAreRemovedFromTheChildEnvironment() {
        val env = ClaudeCommand.cleanEnv(mapOf("PATH" to "/bin", "HOME" to "/h", "ANTHROPIC_API_KEY" to "sk-ant-secret",
            "CLAUDE_CODE_OAUTH_TOKEN" to "tok", "ANTHROPIC_AUTH_TOKEN" to "x"))
        assertEquals("/bin", env["PATH"]); assertEquals("/h", env["HOME"])
        for (k in ClaudeCommand.CREDENTIAL_ENV) assertTrue(k, env.containsKey(k) && env[k] == null)
    }

    @Test fun exitCodesAndNotSignedInTextMapToOkNeedsLoginOrFailed() {
        assertEquals(ClaudeCommand.Verdict.OK, ClaudeCommand.verdict(0, "done"))
        assertEquals(ClaudeCommand.Verdict.NEEDS_LOGIN, ClaudeCommand.verdict(1, "Not logged in · Please run /login"))
        assertEquals(ClaudeCommand.Verdict.NEEDS_LOGIN, ClaudeCommand.verdict(1, "Invalid API key · Please run /login"))
        assertEquals(ClaudeCommand.Verdict.FAILED, ClaudeCommand.verdict(1, "model timed out"))
        // an ok answer that merely quotes a login phrase is still ok
        assertEquals(ClaudeCommand.Verdict.OK, ClaudeCommand.verdict(0, "the doc says: Please run /login"))
        // a rate-limit answer is a failure, not a sign-in request
        assertEquals(ClaudeCommand.Verdict.FAILED, ClaudeCommand.verdict(1, "429 rate limit exceeded"))
    }

    @Test fun aNeedsLoginReplyIsTheLineAgentCliNoticesReadsAndCarriesNoAddressOrKey() {
        val raw = "Sign in at https://claude.ai/oauth/authorize?state=abcd code=WXYZ-1234 key=sk-ant-api03-SECRETSECRET"
        val out = ClaudeCommand.reply(ClaudeCommand.Verdict.NEEDS_LOGIN, raw)
        assertEquals(ClaudeCommand.NEEDS_LOGIN_LINE, out)
        assertEquals(listOf(AgentCliNotices.Login("claude")), AgentCliNotices.scan(out))
        assertFalse(out.contains("claude.ai")); assertFalse(out.contains("SECRETSECRET"))
    }

    @Test fun masksSignInAddressesKeysBearerTokensJwtsAndCodesInAnyText() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2lnbmF0dXJl"
        val m = ClaudeCommand.mask("open https://console.anthropic.com/oauth?x=1 with Authorization: Bearer tok_abc and " +
            "key=sk-ant-api03-XYZ123 or api_key=ZZZ state=s1 or ABCD-1234 token=sk-proj-abc refresh_token=rt1 " +
            "code_verifier=cv1 sessionKey=sk1 $jwt")
        for (secret in listOf("https://", "sk-ant-api03-XYZ123", "tok_abc", "api_key=ZZZ", "state=s1", "ABCD-1234",
            "sk-proj-abc", "rt1", "cv1", "sk1", jwt))
            assertFalse(secret, m.contains(secret))
        assertTrue(m.contains("[login-url]")); assertTrue(m.contains("[token]")); assertTrue(m.contains("[code]"))
        assertEquals("[api-key] alone", "key [api-key] x", ClaudeCommand.mask("key sk-ant-api03-XYZ123 x"))
        // ordinary failure codes and output are never over-masked
        assertEquals("error android_native_not_published (2 denied)", ClaudeCommand.mask("error android_native_not_published (2 denied)"))
    }
}

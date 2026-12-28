package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AgyCommandTest {
    private val bin = "/data/user/0/kr.kivilab.appbot/files/agy/antigravity"

    @Test fun theArgumentListsGoThroughTheLinkerAndUseTheMeasuredFlags() {
        assertEquals(listOf(AgyCommand.LINKER, bin, "--version"), AgyCommand.versionArgs(bin))
        assertEquals(listOf(AgyCommand.LINKER, bin, "login", "--status"), AgyCommand.statusArgs(bin))
        assertEquals(listOf(AgyCommand.LINKER, bin, "login", "--no-browser"), AgyCommand.signInArgs(bin))
        val run = AgyCommand.oneShotArgs(bin, "agy-pro", "say hi", listOf("/data/x"))
        assertEquals(listOf("-p", "say hi", "--model", "Gemini 3.8 Flash (High)", "--output-format", "text", "--mode", "plan", "--add-dir", "/data/x"), run.drop(2))
    }

    @Test fun theOneShotRunAlwaysPlansAndNeverSkipsPermissions() {
        for (m in listOf("agy", "agy-sonnet", "unknown-model")) {
            val run = AgyCommand.oneShotArgs(bin, m, "x")
            assertEquals("plan", run[run.indexOf("--mode") + 1])
            assertFalse(run.any { it.contains("dangerously-skip-permissions") })
        }
    }

    @Test fun theModelAliasesMapLikeTheNodeBackendAndAnUnknownNamePassesThrough() {
        assertEquals("Gemini 3.8 Flash (High)", AgyCommand.mapModel("pro"))
        assertEquals("Gemini 3.8 Flash (Medium)", AgyCommand.mapModel(" AGY "))
        assertEquals("Gemini 3.8 Flash (Low)", AgyCommand.mapModel("mini"))
        assertEquals("GPT-OSS 120B (Medium)", AgyCommand.mapModel("agy-gpt"))
        assertEquals("Claude Opus 4.6 (Thinking)", AgyCommand.mapModel("agy-opus"))
        assertEquals("some-new-model", AgyCommand.mapModel("some-new-model"))
    }

    @Test fun aRefusedModelNameIsReplacedFromTheListAgyPrints() {
        val out = "error: invalid model selection (--model \"x\"): not recognized\nAvailable models:\n  Gemini Neon (High)\n" +
            "  Gemini Neon (Medium)\n  Gemini Neon (Low)\n  Claude Opus 5.5 (Low)\n  Claude Sonnet 5.5 (Low)\n\nGemini tail\n"
        assertEquals("Gemini Neon (Medium)", AgyCommand.replacement("agy", out))
        assertEquals("Gemini Neon (Low)", AgyCommand.replacement("agy-mini", out))
        assertEquals("Claude Sonnet 5.5 (Low)", AgyCommand.replacement("agy-sonnet", out))
        assertNull("another family is never put in its place", AgyCommand.replacement("agy-gpt", out))
        assertNull(AgyCommand.replacement("agy", "error: quota reached"))
    }

    @Test fun onlyTheAgyPrefixRunsTheLocalCliAndTheBareAliasesStayOnThePairedPath() {
        assertTrue(AgyCommand.isLocal("agy")); assertTrue(AgyCommand.isLocal(" AGY-sonnet "))
        for (m in listOf("pro", "flash", "mini", "codex", "gemini-flash", "claude")) assertFalse(m, AgyCommand.isLocal(m))
    }

    @Test fun statusExitCodesMapToOkOrNeedsLogin() {
        assertEquals(AgyCommand.Verdict.OK, AgyCommand.verdict(AgyCommand.Kind.STATUS, 0, ""))
        assertEquals(AgyCommand.Verdict.NEEDS_LOGIN, AgyCommand.verdict(AgyCommand.Kind.STATUS, 1, ""))
        assertEquals(AgyCommand.Verdict.FAILED, AgyCommand.verdict(AgyCommand.Kind.STATUS, 2, ""))
    }

    @Test fun aRunThatFailsWithoutALoginTextIsFailedNotNeedsLogin() {
        assertEquals(AgyCommand.Verdict.OK, AgyCommand.verdict(AgyCommand.Kind.ONE_SHOT, 0, "done"))
        assertEquals(AgyCommand.Verdict.NEEDS_LOGIN, AgyCommand.verdict(AgyCommand.Kind.ONE_SHOT, 1, "Error: not signed in"))
        assertEquals(AgyCommand.Verdict.FAILED, AgyCommand.verdict(AgyCommand.Kind.ONE_SHOT, 1, "model timed out"))
    }

    @Test fun aNeedsLoginReplyIsTheLineAgentCliNoticesReadsAndCarriesNoAddressOrCode() {
        val raw = "Sign in at https://accounts.example.test/device?c=12345678 then enter code ABCD-1234"
        val out = AgyCommand.reply(AgyCommand.Verdict.NEEDS_LOGIN, raw)
        assertEquals(AgyCommand.NEEDS_LOGIN_LINE, out)
        assertEquals(listOf(AgentCliNotices.Login("agy")), AgentCliNotices.scan(out))
        assertFalse(out.contains("example.test")); assertFalse(out.contains("ABCD-1234"))
    }

    @Test fun theGoogleInitLineIsDroppedAndTheRestKept() {
        val out = AgyCommand.reply(AgyCommand.Verdict.OK, "ERROR: logging before google.Init\n1.6.4")
        assertEquals("1.6.4", out)
    }

    @Test fun masksASignInAddressAndACodeInAnyText() {
        val m = AgyCommand.mask("open https://accounts.google.com/o?x=1 and type code=ZZZZ-9999 or ABCD-1234")
        assertFalse(m.contains("https")); assertFalse(m.contains("ZZZZ-9999")); assertFalse(m.contains("ABCD-1234"))
        assertTrue(m.contains("[login-url]")); assertTrue(m.contains("[code]"))
    }
}

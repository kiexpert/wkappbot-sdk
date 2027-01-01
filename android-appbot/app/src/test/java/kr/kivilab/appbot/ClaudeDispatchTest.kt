package kr.kivilab.appbot

import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ClaudeDispatchTest {
    @Before fun noSectorIsLeftRunningFromAnEarlierTest() = ClaudeDispatch.resetSectorCountForTests()
    private val tmp = File(System.getProperty("java.io.tmpdir"), "claude-test-${System.nanoTime()}").apply { mkdirs() }
    private val brief = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo the thing."

    private class Fakes {
        val runs = mutableListOf<List<String>>()
        val delivered = mutableListOf<String>()
        var result = ClaudeRun(0, "the answer", false)
        var threw: Exception? = null
    }

    private fun dispatch(f: Fakes, play: Boolean = false, programExists: Boolean = true, queue: MutableList<() -> Unit>? = null,
                         alternate: File? = null,
                         hooks: () -> FamilyHookResult = { FamilyHookResult.Ready }): ClaudeDispatch {
        val program = File(tmp, "claude-${System.nanoTime()}").also { if (programExists) it.writeText("bin") }
        return ClaudeDispatch(
            play = play,
            program = program,
            workRoot = File(tmp, "work"),
            home = File(tmp, "home"),
            run = { argv, _, _, _ -> f.runs += argv; f.threw?.let { throw it } ?: f.result },
            deliver = { f.delivered += it },
            newSector = { "abc123def456" },
            background = { task -> if (queue != null) queue += { task() } else task() },
            alternate = alternate,
            hooks = hooks,
        )
    }

    private fun start(d: ClaudeDispatch, model: String = "claude", text: String = brief): List<ClaudeDispatch.Reply> {
        val out = mutableListOf<ClaudeDispatch.Reply>()
        d.start(model, text) { out += it }
        return out
    }

    @Test fun otherModelsNeverReachTheLocalCli() {
        val f = Fakes()
        assertEquals("not_local_model", (start(dispatch(f), model = "codex").single() as ClaudeDispatch.Reply.Refused).code)
        assertEquals("not_local_model", (start(dispatch(f), model = "sonnet").single() as ClaudeDispatch.Reply.Refused).code)
        assertTrue(f.runs.isEmpty()); assertTrue(f.delivered.isEmpty())
    }

    @Test fun aStoreBuildRefusesAndNeverRuns() {
        val f = Fakes()
        assertEquals("not_available_in_this_build", (start(dispatch(f, play = true, programExists = false)).single() as ClaudeDispatch.Reply.Refused).code)
        assertTrue(f.runs.isEmpty())
    }

    @Test fun theDefaultDispatchRefusesWhileTheHookIsNotWiredAndNothingRuns() {
        val f = Fakes()
        val program = File(tmp, "claude-${System.nanoTime()}").apply { writeText("bin") }
        val d = ClaudeDispatch(play = false, program = program, workRoot = File(tmp, "work"), home = File(tmp, "home"),
            run = { argv, _, _, _ -> f.runs += argv; f.result }, deliver = { f.delivered += it }, newSector = { "abc123def456" },
            background = { it() })
        val r = start(d).single() as ClaudeDispatch.Reply.Refused
        assertEquals("hooks_not_ready", r.code)
        assertTrue(f.runs.isEmpty()); assertTrue(f.delivered.isEmpty())
    }

    @Test fun aBriefThatStartsWithADashIsRefusedBeforeAnythingRuns() {
        val f = Fakes()
        val r = start(dispatch(f), text = "--dangerously-skip-permissions\nwkappbot skill read a").single() as ClaudeDispatch.Reply.Refused
        assertEquals("invalid_brief", r.code)
        assertTrue(f.runs.isEmpty()); assertTrue(f.delivered.isEmpty())
    }

    @Test fun aMissingProgramIsRefusedWithTheOptInHintAndNothingIsStarted() {
        val f = Fakes()
        val r = start(dispatch(f, programExists = false)).single() as ClaudeDispatch.Reply.Refused
        assertEquals("claude_not_installed", r.code)
        assertTrue(r.message.contains("--install")); assertTrue(r.message.contains("no sector was started"))
        assertTrue(f.runs.isEmpty()); assertTrue(f.delivered.isEmpty())
        assertFalse("a sector call never downloads", r.message.contains("http"))
    }

    @Test fun aProgramInTheHomeFolderIsUsedAsItIs() {
        val f = Fakes()
        val alt = File(tmp, "home-${System.nanoTime()}/claude/claude").apply { parentFile!!.mkdirs(); writeText("bin") }
        assertTrue(start(dispatch(f, programExists = false, alternate = alt)).single() is ClaudeDispatch.Reply.Started)
        assertEquals(alt.path, f.runs.single()[1])
    }

    @Test fun aGoodRunAnswersWithTheSectorIdAndDeliversTheAnswerUnderIt() {
        val f = Fakes()
        assertEquals("abc123def456", (start(dispatch(f)).single() as ClaudeDispatch.Reply.Started).sector)
        assertEquals(listOf("[sector abc123def456] the answer"), f.delivered)
        val one = f.runs.single()
        assertEquals(ClaudeCommand.LINKER, one[0])
        assertEquals("--print", one[2]); assertEquals(brief, one[3])
        assertEquals("plan", one[one.indexOf("--permission-mode") + 1])
        assertFalse(one.any { it.contains("dangerously") })
    }

    @Test fun aNeedsLoginAnswerIsTheSafeLineAndCarriesNoKeyOrAddress() {
        val f = Fakes().apply { result = ClaudeRun(1, "Not logged in at https://claude.ai/oauth key=sk-ant-api03-SECRET", false) }
        start(dispatch(f))
        val text = f.delivered.single()
        assertEquals("[sector abc123def456] " + ClaudeCommand.NEEDS_LOGIN_LINE, text)
        assertFalse(text.contains("SECRET")); assertFalse(text.contains("https://"))
    }

    @Test fun failureTextIsMaskedBeforeItIsDelivered() {
        val f = Fakes().apply { result = ClaudeRun(1, "boom at https://console.anthropic.com/x key=sk-ant-api03-SECRET code=ABCD-EFGH", false) }
        start(dispatch(f))
        val text = f.delivered.single()
        assertTrue(text.startsWith("[sector abc123def456] "))
        assertFalse(text.contains("SECRET")); assertFalse(text.contains("https://")); assertFalse(text.contains("ABCD-EFGH"))
    }

    @Test fun aTimeoutSaysSo() {
        val f = Fakes().apply { result = ClaudeRun(-1, "partial", true) }
        start(dispatch(f))
        assertTrue(f.delivered.single().contains("timed out after 20 minutes"))
    }

    @Test fun anExceptionIsReportedByClassNameAlone() {
        val f = Fakes().apply { threw = IllegalStateException("detail with sk-ant-api03-SECRET") }
        start(dispatch(f))
        assertEquals("[sector abc123def456] IllegalStateException", f.delivered.single())
    }

    @Test fun aThirdSectorIsRefusedWhileTwoRunAndTheLimitIsShared() {
        val f = Fakes()
        val queue = mutableListOf<() -> Unit>()
        assertTrue(start(dispatch(f, queue = queue))[0] is ClaudeDispatch.Reply.Started)
        assertTrue(start(dispatch(f, queue = queue))[0] is ClaudeDispatch.Reply.Started)
        assertEquals("claude_busy", (start(dispatch(f, queue = queue))[0] as ClaudeDispatch.Reply.Refused).code)
        queue.removeAt(0)() // one finishes and frees its slot, whichever object started it
        assertTrue(start(dispatch(f, queue = queue))[0] is ClaudeDispatch.Reply.Started)
        while (queue.isNotEmpty()) queue.removeAt(0)()
        assertEquals(0, ClaudeDispatch.activeSectors())
        assertFalse(ClaudeDispatch.processBusy())
    }
}

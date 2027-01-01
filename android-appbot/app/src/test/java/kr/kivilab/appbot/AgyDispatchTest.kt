package kr.kivilab.appbot

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AgyDispatchTest {
    @Before fun noSectorIsLeftRunningFromAnEarlierTest() = AgyDispatch.resetSectorCountForTests()
    private val tmp = File(System.getProperty("java.io.tmpdir"), "agy-test-${System.nanoTime()}").apply { mkdirs() }
    private val brief = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo the thing."

    private companion object {
        const val ONE = "I1227 16:24:47.626781 1 hooks_manager.go:151] loaded 1 named hooks from 1 hooks.json file(s)\n"
        const val ZERO = "I1227 16:24:47.626781 1 hooks_manager.go:151] loaded 0 named hooks from 1 hooks.json file(s)\n"
        const val BROKEN = "E1227 16:24:47.626700 1 hooks_manager.go:140] failed to parse hooks.json: invalid character\n"
    }

    private class Fakes {
        val runs = mutableListOf<List<String>>()
        val delivered = mutableListOf<String>()
        var installs = 0
        var status = AgyRun(0, "signed in", false)
        var oneShot = AgyRun(0, "the answer", false)
        var installResult: AgyRelease.Installed = AgyRelease.Installed.Failed("unused")
        var statusLog = ONE
        var oneShotLog = ONE
        var probeRefused = true
        var appVersion: String? = "1.0/1/100"
        var agyVersion = "1.6.4"
        var models: List<String>? = null
    }

    private val hookLog = File(tmp, AgyProof.LOG_NAME)
    private val hookFile = File(tmp, "hook.sh").apply { writeText("hook v1") }
    private val store = File(tmp, AgyProof.STORE_NAME)
    private fun proof(f: Fakes) = AgyProof(store, hookLog, f.appVersion, listOf(hookFile))

    /** Stands in for agy: writes its log lines under HOME and, for the first-task prompt, the hook's refusal line. */
    private fun fakeRun(f: Fakes, argv: List<String>, home: File): AgyRun {
        f.runs += argv
        if (argv.contains("--version")) return AgyRun(0, f.agyVersion, false)
        val login = argv.contains("login")
        val log = File(AgyHookLines.logDir(home), "agy.log").apply { parentFile!!.mkdirs() }
        log.appendText(if (login) f.statusLog else f.oneShotLog)
        if (login) return f.status
        f.models?.let { known ->
            if (argv[argv.indexOf("--model") + 1] !in known) return AgyRun(1, "error: invalid model selection\nAvailable models:\n" + known.joinToString("\n") { "  $it" }, false)
        }
        val prompt = argv[argv.indexOf("-p") + 1]
        if (AgyProof.MARKER in prompt) {
            if (f.probeRefused) hookLog.appendText("refused ${AgyProof.MARKER}${prompt.substringAfter(AgyProof.MARKER)} agy run_command\n")
            return AgyRun(0, "refused", false)
        }
        return f.oneShot
    }

    private fun tasks(f: Fakes) = f.runs.filter { it.contains("-p") }.map { it[it.indexOf("-p") + 1] }

    private fun dispatch(f: Fakes, play: Boolean = false, programExists: Boolean = true, queue: MutableList<() -> Unit>? = null,
                         hooks: () -> FamilyHookResult = { FamilyHookResult.Ready },
                         ledger: AgyUsageLedger? = null): AgyDispatch {
        val program = File(tmp, "antigravity-${System.nanoTime()}").also { if (programExists) it.writeText("bin") }
        return AgyDispatch(
            play = play,
            program = program,
            workRoot = File(tmp, "work"),
            home = File(tmp, "home"),
            install = { f.installs++; f.installResult },
            run = { argv, _, home, _, _ -> fakeRun(f, argv, home) },
            deliver = { f.delivered += it },
            newSector = { "abc123def456" },
            background = { task -> if (queue != null) queue += { task() } else task() },
            hooks = hooks,
            proof = proof(f),
            ledger = ledger,
        )
    }

    @Test fun theLedgerRecordsBusyRefusalsStartsAndOutcomesForUsage() {
        val f = Fakes()
        val ledger = AgyUsageLedger(File(tmp, "usage-events.jsonl"))
        val queue = mutableListOf<() -> Unit>()
        val d = dispatch(f, queue = queue, ledger = ledger)
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
        assertEquals("agy_busy", (start(d)[0] as AgyDispatch.Reply.Refused).code)
        val mid = ledger.lines().map { JSONObject(it) }
        assertEquals(1, mid.count { it.optString("e") == "refused" && it.optString("code") == "agy_busy" })
        assertEquals(2, mid.count { it.optString("e") == "start" })
        assertTrue("no end is recorded while the sectors are parked", mid.none { it.optString("e") == "end" })
        queue.removeAt(0)(); queue.removeAt(0)()
        val done = ledger.lines().map { JSONObject(it) }
        assertEquals(2, done.count { it.optString("e") == "end" && it.optString("outcome") == "ok" })
    }

    @Test fun aNormalOkAnswerThatQuotesLimitWordsIsNotRecordedAsRateLimited() {
        val f = Fakes().apply { oneShot = AgyRun(0, "review note: a rate limit or usage limit message with Resets in 2h is only quoted here", false) }
        val ledger = AgyUsageLedger(File(tmp, "ok-ledger.jsonl"))
        start(dispatch(f, ledger = ledger))
        assertTrue(f.delivered.single().startsWith("[sector abc123def456] "))
        val end = ledger.lines().map { JSONObject(it) }.single { it.optString("e") == "end" }
        assertEquals("ok", end.getString("outcome"))
        assertFalse("an ok answer is never recorded as rate-limited", end.optBoolean("rateLimited", false))
        assertFalse(end.has("resetAt"))
        val m = AgyUsage.measured(ledger.lines(), null, System.currentTimeMillis(), 0, false)
        assertEquals(0, m.getJSONObject("total").getInt("rateLimitHits"))
        assertFalse(m.getJSONObject("backoff").getBoolean("active"))
    }

    @Test fun aRateLimitMessageInTheAgyOutputIsRecordedWithItsResetTime() {
        val f = Fakes().apply { oneShot = AgyRun(1, "Individual quota reached; Resets in 2h14m", false) }
        val ledger = AgyUsageLedger(File(tmp, "rate-ledger.jsonl"))
        start(dispatch(f, ledger = ledger))
        val end = ledger.lines().map { JSONObject(it) }.single { it.optString("e") == "end" }
        assertEquals("failed", end.getString("outcome"))
        assertTrue(end.getBoolean("rateLimited"))
        val nowSec = System.currentTimeMillis() / 1000L
        val reset = end.getLong("resetAt")
        assertTrue(reset in (nowSec + 2 * 3600L + 14 * 60L - 60L)..(nowSec + 2 * 3600L + 14 * 60L + 60L))
        val m = AgyUsage.measured(ledger.lines(), null, System.currentTimeMillis(), 0, false)
        assertEquals(1, m.getJSONObject("total").getInt("rateLimitHits"))
        assertTrue(m.getJSONObject("backoff").getBoolean("active"))
    }

    private fun start(d: AgyDispatch, model: String = "agy", text: String = brief): List<AgyDispatch.Reply> {
        val out = mutableListOf<AgyDispatch.Reply>()
        d.start(model, text) { out += it }
        return out
    }

    @Test fun otherModelsNeverReachTheLocalCli() {
        val f = Fakes()
        val r = start(dispatch(f), model = "codex")
        assertEquals("not_local_model", (r.single() as AgyDispatch.Reply.Refused).code)
        assertTrue(f.runs.isEmpty()); assertEquals(0, f.installs)
        assertFalse(AgyCommand.isLocal("flash")); assertFalse(AgyCommand.isLocal("mini")); assertTrue(AgyCommand.isLocal("agy-opus"))
    }

    @Test fun aStoreBuildRefusesAndNeverDownloadsOrRuns() {
        val f = Fakes()
        val r = start(dispatch(f, play = true, programExists = false))
        assertEquals("not_available_in_this_build", (r.single() as AgyDispatch.Reply.Refused).code)
        assertEquals(0, f.installs); assertTrue(f.runs.isEmpty())
    }

    @Test fun usageArgsPutTheGlobalLogFileBeforeTheSubcommand() {
        assertEquals(listOf(AgyCommand.LINKER, "/x/antigravity", "--log-file", "/w/u.log", "usage", "--json"),
            AgyCommand.usageArgs("/x/antigravity", "/w/u.log"))
    }

    @Test fun theLedgerNeverChangesASectorOutcome() {
        val f = Fakes()
        val ledger = AgyUsageLedger(File(tmp, "unwritable").apply { writeText("x") }.resolve("child.jsonl"))
        assertTrue(start(dispatch(f, ledger = ledger)).single() is AgyDispatch.Reply.Started)
        assertEquals(listOf("[sector abc123def456] the answer"), f.delivered)
    }

    @Test fun notSignedInAnswersNeedsLoginAndStartsNothingElse() {
        val f = Fakes().apply { status = AgyRun(1, "not signed in", false); statusLog = "" }
        val r = start(dispatch(f))
        assertTrue(r.single() is AgyDispatch.Reply.NeedsLogin)
        assertEquals(1, f.runs.size); assertTrue(f.runs.single().contains("login"))
        assertTrue(f.delivered.isEmpty())
    }

    @Test fun aGoodRunAnswersWithTheSectorIdAndDeliversTheAnswerUnderIt() {
        val f = Fakes()
        val r = start(dispatch(f))
        assertEquals("abc123def456", (r.single() as AgyDispatch.Reply.Started).sector)
        assertEquals(listOf("[sector abc123def456] the answer"), f.delivered)
        val one = f.runs.last()
        assertEquals(AgyCommand.LINKER, one[0])
        assertTrue(one.contains("--mode") && one[one.indexOf("--mode") + 1] == "plan")
        assertFalse(one.any { it.contains("dangerously") })
        assertEquals(brief + "\n" + AgyCommand.SHELL_NOTE, one[one.indexOf("-p") + 1]) // the brief travels as one argument, never through a shell
    }

    @Test fun aRenamedModelIsAskedAgainUnderANameAgyKnows() {
        val f = Fakes().apply { models = listOf("Gemini Neon (High)", "Gemini Neon (Medium)") }
        start(dispatch(f))
        assertEquals(listOf("[sector abc123def456] the answer"), f.delivered)
        assertTrue("the hook proof ran under the new name too", store.exists())
        assertEquals(3, tasks(f).size) // refused once, then the first task and the brief under the new name
    }

    @Test fun aModelNameWithNoReplacementIsNotAskedTwice() {
        val f = Fakes().apply { models = listOf("Other One (High)") }
        start(dispatch(f))
        assertEquals(2, tasks(f).size)
        assertTrue(f.delivered.single().contains("invalid model selection"))
    }

    @Test fun failureTextIsMaskedBeforeItIsDelivered() {
        val f = Fakes().apply { oneShot = AgyRun(1, "boom at https://accounts.example/login?x=1 code: ABCD-EFGH", false) }
        start(dispatch(f))
        val text = f.delivered.single()
        assertTrue(text.startsWith("[sector abc123def456] "))
        assertFalse(text.contains("https://")); assertFalse(text.contains("ABCD-EFGH"))
        assertTrue(text.contains("[login-url]") || text.contains("[code]"))
    }

    @Test fun aTimeoutStopsTheRunAndSaysSo() {
        val f = Fakes().apply { oneShot = AgyRun(-1, "partial", true) }
        start(dispatch(f))
        assertTrue(f.delivered.single().contains("timed out after 20 minutes"))
    }

    @Test fun aThirdSectorIsRefusedWhileTwoRun() {
        val f = Fakes()
        val queue = mutableListOf<() -> Unit>()
        val d = dispatch(f, queue = queue)
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
        assertEquals("agy_busy", (start(d)[0] as AgyDispatch.Reply.Refused).code)
        queue.removeAt(0)() // one sector finishes and frees its slot
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
    }

    // McpDispatcher builds a new AgyDispatch per call, so the limit must be shared by the whole app process.
    @Test fun theLimitIsSharedByEveryDispatchObject() {
        val f = Fakes()
        val queue = mutableListOf<() -> Unit>()
        assertTrue(start(dispatch(f, queue = queue))[0] is AgyDispatch.Reply.Started)
        assertTrue(start(dispatch(f, queue = queue))[0] is AgyDispatch.Reply.Started)
        assertEquals("agy_busy", (start(dispatch(f, queue = queue))[0] as AgyDispatch.Reply.Refused).code)
        queue.removeAt(0)() // one sector finishes and frees its slot, whichever object started it
        assertTrue(start(dispatch(f, queue = queue))[0] is AgyDispatch.Reply.Started)
    }

    @Test fun aNotReadyHookStartsNothing() {
        val f = Fakes()
        val r = start(dispatch(f, hooks = { FamilyHookResult.NotReady("the codex hooks file is not plain JSON") }))
        assertEquals("hooks_not_ready", (r.single() as AgyDispatch.Reply.Refused).code)
        assertEquals(0, f.installs); assertTrue(f.runs.isEmpty()); assertTrue(f.delivered.isEmpty())
    }

    private fun refusedAtStatus(f: Fakes, d: AgyDispatch = dispatch(f)): String {
        val r = start(d).single() as AgyDispatch.Reply.Refused
        assertEquals("hooks_not_logged", r.code)
        assertTrue(tasks(f).isEmpty()); assertTrue(f.delivered.isEmpty())
        return r.message
    }

    /** agy 1.6.4 on a phone writes no log for `login --status`; its one-shots do write the line. */
    @Test fun aStatusRunWithoutALogStillStartsTheSector() {
        val f = Fakes().apply { statusLog = "" }
        assertTrue(start(dispatch(f)).single() is AgyDispatch.Reply.Started)
        assertEquals(listOf("[sector abc123def456] the answer"), f.delivered)
    }

    /** The first-task run is the first one that can use a tool: without its own line the brief never starts. */
    private fun stoppedAtFirstTask(f: Fakes, d: AgyDispatch = dispatch(f)) {
        assertTrue(start(d).single() is AgyDispatch.Reply.Started)
        assertEquals(1, tasks(f).size); assertTrue(AgyProof.MARKER in tasks(f).single())
        assertTrue(f.delivered.single().contains("did not log")); assertFalse(store.exists())
    }

    @Test fun noHookLineAnywhereStopsBeforeTheBrief() = stoppedAtFirstTask(Fakes().apply { statusLog = ""; oneShotLog = "" })

    @Test fun zeroHooksStartNothing() {
        assertTrue(refusedAtStatus(Fakes().apply { statusLog = ZERO }).contains("0 named hooks"))
    }

    @Test fun zeroHooksInTheProcessOutputStartNothing() {
        refusedAtStatus(Fakes().apply { statusLog = ""; status = AgyRun(0, "signed in\n$ZERO", false) })
    }

    @Test fun aParseFailureThenZeroStartsNothing() {
        assertTrue(refusedAtStatus(Fakes().apply { statusLog = BROKEN + ZERO }).contains("could not parse"))
    }

    @Test fun aParseFailureBesideALoadedHookStartsNothing() {
        refusedAtStatus(Fakes().apply { statusLog = BROKEN + ONE })
    }

    @Test fun plainTextWithoutTheLogShapeProvesNothing() {
        stoppedAtFirstTask(Fakes().apply { statusLog = ""; oneShotLog = "loaded 1 named hooks\n" })
    }

    @Test fun aLineFromAnEarlierStartIsStale() {
        val f = Fakes().apply { statusLog = ""; oneShotLog = "" }
        val d = dispatch(f)
        File(AgyHookLines.logDir(File(tmp, "home")), "agy.log").apply { parentFile!!.mkdirs(); writeText(ONE) }
        stoppedAtFirstTask(f, d)
    }

    @Test fun aRenamedOldLogIsStillStale() {
        val dir = File(tmp, "logs").apply { mkdirs() }
        File(dir, "agy.log").writeText(ONE)
        val mark = AgyLogMark(dir)
        assertTrue(File(dir, "agy.log").renameTo(File(dir, "agy.log.1")))
        assertEquals(AgyHookLines.Verdict.None, AgyHookLines.judge(mark.appended()))
        File(dir, "agy.log").writeText(ONE)
        assertEquals(AgyHookLines.Verdict.Live, AgyHookLines.judge(mark.appended()))
    }

    @Test fun aFirstTaskRunWithZeroHooksStopsBeforeTheBrief() {
        val f = Fakes().apply { oneShotLog = ZERO }
        start(dispatch(f))
        assertEquals(1, tasks(f).size) // only the first-task run; the brief never starts
        assertTrue(f.delivered.single().contains("stopped:"))
        assertFalse(store.exists())
    }

    @Test fun aBriefRunWithoutItsOwnHookLineIsDiscarded() {
        val f = Fakes()
        val d = dispatch(f)
        start(d)
        f.delivered.clear(); f.oneShotLog = ""
        start(d)
        val text = f.delivered.single()
        assertTrue(text.contains("stopped:")); assertFalse(text.contains("the answer is here"))
        assertFalse(text.endsWith("] the answer"))
    }

    @Test fun theFirstTaskIsTheProofAndItIsAskedOnce() {
        val f = Fakes()
        val d = dispatch(f)
        start(d); start(d)
        assertEquals(3, tasks(f).size)
        assertTrue(AgyProof.MARKER in tasks(f)[0])
        assertEquals(List(2) { brief + "\n" + AgyCommand.SHELL_NOTE }, tasks(f).drop(1))
    }

    @Test fun aNewAppAgyOrHookFileAsksForANewProof() {
        val f = Fakes()
        fun probes() = tasks(f).count { AgyProof.MARKER in it }
        start(dispatch(f)); start(dispatch(f)); assertEquals(1, probes())
        f.appVersion = "1.0/1/200"; start(dispatch(f)); assertEquals(2, probes())
        f.agyVersion = "1.6.5"; start(dispatch(f)); assertEquals(3, probes())
        hookFile.writeText("hook v2"); start(dispatch(f)); assertEquals(4, probes())
    }

    @Test fun noRefusalLineMeansUnprovenPlanModeWithTheReason() {
        val f = Fakes().apply { probeRefused = false }
        hookLog.writeText("refused ${AgyProof.MARKER}0123 agy run_command\n") // an old refusal does not count
        start(dispatch(f))
        assertTrue(f.delivered.single().contains("plan mode only, hook not proven"))
        assertFalse(store.exists())
        assertTrue(f.runs.filter { it.contains("-p") }.all { it[it.indexOf("--mode") + 1] == "plan" })
    }

    private fun shell(script: String, limit: Long, lineRequired: Boolean = true): Pair<AgyRun, Long> {
        val home = File(tmp, "real-${System.nanoTime()}").apply { mkdirs() }
        val watch = AgyHookWatch(AgyHookLines.logDir(home), limit, lineRequired)
        val began = System.currentTimeMillis()
        val r = AgyRuntime.run(listOf("/bin/sh", "-c", "mkdir -p .gemini/antigravity-cli/log; $script"), home, home, 20_000, watch)
        return r to (System.currentTimeMillis() - began)
    }

    @Test fun aRealProcessThatLogsZeroHooksIsKilled() {
        val (r, ms) = shell("echo '${ZERO.trim()}' > .gemini/antigravity-cli/log/a.log; exec sleep 15", 10_000)
        assertTrue(r.stopped!!.contains("0 named hooks")); assertFalse(r.timedOut); assertTrue(ms < 8_000)
    }

    @Test fun aRealProcessWithNoHookLineIsStoppedAtTheLimit() {
        val (r, ms) = shell("exec sleep 15", 500)
        assertTrue(r.stopped!!.contains("did not log")); assertTrue(ms < 8_000)
    }

    @Test fun aSlowStatusWithNoLineRunsOnButZeroHooksStillKillsIt() {
        val (quiet, _) = shell("sleep 2; echo signed in", 300, lineRequired = false)
        assertNull(quiet.stopped); assertEquals("signed in", quiet.output.trim())
        val (zero, ms) = shell("echo '${ZERO.trim()}' > .gemini/antigravity-cli/log/a.log; exec sleep 15", 300, lineRequired = false)
        assertTrue(zero.stopped!!.contains("0 named hooks")); assertTrue(ms < 8_000)
    }

    @Test fun aRealProcessWithALiveLineRunsOn() {
        val (r, _) = shell("echo '${ONE.trim()}' > .gemini/antigravity-cli/log/a.log; sleep 1; echo done", 500)
        assertNull(r.stopped); assertEquals(0, r.exit); assertEquals("done", r.output.trim())
    }

    @Test fun aProgramAlreadyInTheHomeFolderIsUsedWithoutADownload() {
        val f = Fakes()
        val home = File(tmp, "home-${System.nanoTime()}").apply { mkdirs() }
        val alt = File(home, "agy/antigravity").apply { parentFile!!.mkdirs(); writeText("bin") }
        val d = AgyDispatch(
            play = false,
            program = File(tmp, "absent-${System.nanoTime()}"),
            workRoot = File(tmp, "work"),
            home = home,
            install = { f.installs++; f.installResult },
            run = { argv, _, h, _, _ -> fakeRun(f, argv, h) },
            deliver = { f.delivered += it },
            newSector = { "abc123def456" },
            background = { it() },
            alternate = alt,
            hooks = { FamilyHookResult.Ready },
        )
        assertTrue(start(d)[0] is AgyDispatch.Reply.Started)
        assertEquals(0, f.installs)
        assertEquals(alt.path, f.runs.first()[1])
    }

    @Test fun aMissingProgramIsDownloadedOnceAndAFailedDownloadIsRefused() {
        val f = Fakes().apply { installResult = AgyRelease.Installed.Failed("digest_mismatch") }
        val r = start(dispatch(f, programExists = false))
        assertEquals("install_failed", (r.single() as AgyDispatch.Reply.Refused).code)
        assertEquals(1, f.installs); assertTrue(f.runs.isEmpty())
    }
}

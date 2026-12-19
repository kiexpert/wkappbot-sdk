package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The pre-call gate host: it only routes. The core reads the trajectory through read-only trail.* ops and keeps its own judge state. */
class HarnessReviewTest {
    private lateinit var root: File
    private var t = 1_800_000_000_000L
    private val caller = Caller("claude-ai", "1.0", "com.anthropic.claude", 10234, "sess-1", SessionLog.ownerKey("token-r"))
    @Before fun setUp() { root = Files.createTempDirectory("review").toFile() }
    private fun log(max: Long = 5L * 1024 * 1024) = SessionLog(File(root, "sessions"), "0.1.0", max, clock = { t += 1000; t })
    private fun bash(l: SessionLog, id: String, cmd: String) = l.recordToolUse(caller, "s1", id, "wkappbot_cli", JSONObject().put("args", JSONArray().put("exec").put("bash").put("-c").put(cmd)))
    private fun scope(l: SessionLog) = TrailScope(listOf(l.reviewSource(caller, "s1")), l.reviewState(caller, "s1"))
    private fun op(s: TrailScope, op: String, a: JSONObject = JSONObject()) = s.op(op, a)

    @Test fun precheckQueriesHistoryExactlyOnceBeforeDecidingAndPreservesFailurePolicy() {
        var calls = 0
        fun history(block: Boolean) = ReviewOutcome(1, "pending fixture action", JSONArray(), if (block) "block" else "warn", block)
        val alreadyBlocked = HarnessPrecheck.check(HarnessVerdict("block", "immediate")) { calls++; history(true) }
        assertEquals("immediate", alreadyBlocked.block)
        assertEquals(0, calls)
        val queued = HarnessPrecheck.check(HarnessVerdict("allow")) { calls++; history(true) }
        assertEquals("pending fixture action", queued.block)
        assertEquals(1, calls)
        val advisory = HarnessPrecheck.check(HarnessVerdict("allow")) { calls++; history(false) }
        assertNull(advisory.block)
        assertEquals("pending fixture action", advisory.review?.text)
        assertEquals(2, calls)
        assertNull(HarnessPrecheck.check(HarnessVerdict("allow")) { error("missing judge") }.block)
        assertNull(HarnessPrecheck.check(null) { calls++; history(true) }.block)
        assertEquals(2, calls)
    }

    @Test fun trailOpsReadOnlyNewRowsAfterACursorAndKeepTheJudgeState() {
        val l = log(); val s = scope(l)
        bash(l, "1", "cd /x && ls"); bash(l, "2", "ls")
        assertEquals("[\"appbot-session\"]", op(s, "trail.streams").first)
        val r1 = JSONObject(op(s, "trail.read", JSONObject().put("stream", "appbot-session")).first)
        assertEquals(2, r1.getJSONArray("rows").length())
        bash(l, "3", "pwd")
        val r2 = JSONObject(op(s, "trail.read", JSONObject().put("stream", "appbot-session").put("cursor", r1.getJSONObject("cursor"))).first)
        assertEquals(1, r2.getJSONArray("rows").length())
        assertEquals("null", op(s, "trail.state.get").first)
        assertFalse(op(s, "trail.state.put", JSONObject().put("state", JSONObject().put("v", 3).put("cursors", JSONObject()))).second)
        assertEquals(3, JSONObject(scope(log()).op("trail.state.get", JSONObject()).first).getInt("v")) // survives a restart: fresh objects, same file
        assertTrue(File(root, "sessions/com.anthropic.claude/s1.review.json").isFile)
    }

    @Test fun trailOpsRefuseWhatTheyDoNotHave() {
        val s = scope(log())
        assertTrue(op(s, "trail.read", JSONObject().put("stream", "elsewhere")).second)
        assertTrue(op(s, "trail.state.put").second)
        assertTrue(op(s, "trail.append", JSONObject().put("lines", JSONArray().put("x"))).second) // no write op for records: the core keeps no copy
    }

    @Test fun anotherVerifiedSessionCannotReadTheFirstSessionsRowsOrJudgeState() {
        val l = log()
        bash(l, "1", "test marker")
        val written = JSONObject().put("state", JSONObject().put("v", 3))
        assertFalse(scope(l).op("trail.state.put", written).second)
        val other = TrailScope(listOf(l.reviewSource(caller, "s2")), l.reviewState(caller, "s2"))
        assertEquals("null", op(other, "trail.state.get").first)
        val r = op(other, "trail.read", JSONObject().put("stream", "appbot-session"))
        assertEquals(0, JSONObject(r.first).getJSONArray("rows").length())
    }

    @Test fun postReviewSuppliesNoCurrentCallAndPreservesCompletedResult() {
        val outcome = HarnessReview.run(null, "block", emptyList(), "") { input ->
            assertFalse(input.has("current"))
            JSONObject().put("mode", "block").put("evaluated", 1).put("block", true).put("text", "next call only")
        }
        assertNotNull(outcome) // The caller, not this adapter, leaves the completed tool response intact.
    }

    @Test fun runPassesTheIncomingCallThroughAndTakesTheCoresAnswer() {
        var seen: JSONObject? = null
        val call = GateCall("appbot-session", "7", "wkappbot_cli", JSONObject().put("args", JSONArray().put("ls")), recorded = true, claudeToolUseId = "toolu_7")
        val warn = HarnessReview.run(call, "warn", listOf("## harness:warn x"), "2026-12-14T10:00:00Z") { i ->
            seen = i
            JSONObject().put("mode", "warn").put("block", true).put("evaluated", 2).put("text", "[harness:review] x").put("warnings", JSONArray())
                .put("measure", JSONObject().put("turns", JSONArray()))
        }!!
        val cur = seen!!.getJSONObject("current")
        assertEquals(listOf("appbot-session", "7", "toolu_7"), listOf(cur.getString("stream"), cur.getString("id"), cur.getString("claudeToolUseId")))
        assertTrue(cur.getBoolean("recorded")); assertEquals("warn", seen!!.getString("mode")); assertEquals("2026-12-14T10:00:00Z", seen!!.getString("now"))
        assertFalse(seen!!.has("rows")) // the host sends no records: the core reads them itself
        assertFalse(warn.block) // warn mode never refuses, whatever an answer says
        assertEquals(2, warn.evaluated); assertNotNull(warn.measure)
        val block = HarnessReview.run(call, "block", emptyList(), "") { JSONObject().put("mode", "block").put("block", true).put("text", "refused") }!!
        assertTrue(block.block)
    }

    @Test fun noCoreOrAFailedOpenCoreMeansNoWarningAndNoRefusal() {
        val call = GateCall("appbot-session", "1", "Bash", JSONObject())
        assertNull(HarnessReview.run(call, "block", emptyList(), "") { null })
        assertNull(HarnessReview.run(call, "block", emptyList(), "") { JSONObject() })
        assertNull(HarnessReview.run(call, "block", emptyList(), "") { throw IllegalStateException("x") })
    }

    @Test fun theModeIsTheDevicesOwnSetting() {
        val f = File(root, "review.json")
        assertEquals("warn", HarnessReview.mode(f))
        f.writeText("{\"mode\":\"block\"}"); assertEquals("block", HarnessReview.mode(f))
        f.writeText("{\"mode\":\"BLOCK\"}"); assertEquals("warn", HarnessReview.mode(f))
    }

    @Test fun theCursorStaysValidAcrossARotation() {
        val l = log(max = 700)
        bash(l, "1", "echo one"); bash(l, "2", "echo two")
        val src = l.reviewSource(caller, "s1")
        val (first, c) = src.readSince(null, HarnessReview.MAX_BYTES_PER_CALL)
        for (i in 3..9) bash(l, "$i", "echo $i") // forces rotations: <id>.1.jsonl, <id>.2.jsonl, ...
        assertTrue(File(root, "sessions/com.anthropic.claude/s1.1.jsonl").isFile)
        val ids = ArrayList<String>(); var cur: ReviewCursor? = c
        (first).forEach { ids.add(toolId(it)) }
        var guard = 0
        while (guard++ < 20) { val (r, n) = src.readSince(cur, 600); if (r.isEmpty() && n == cur) break; r.forEach { ids.add(toolId(it)) }; cur = n }
        assertEquals((1..9).map { "$it" }, ids.filter { it.isNotEmpty() })
    }
    private fun toolId(row: JSONObject): String = row.optJSONObject("message")?.optJSONArray("content")?.optJSONObject(0)?.takeIf { it.optString("type") == "tool_use" }?.optString("id") ?: ""

    @Test fun aPartialLastLineIsLeftForTheNextCall() {
        val dir = File(root, "d").apply { mkdirs() }; val f = File(dir, "x.jsonl")
        f.writeText("""{"a":1}""" + "\n" + """{"a":2""")
        val src = SegmentedJsonlSource("x", dir, "x")
        val (rows, c) = src.readSince(null, 1024)
        assertEquals(1, rows.size); assertEquals(ReviewCursor(1, 8), c)
        f.appendText("}\n")
        val (rows2, c2) = src.readSince(c, 1024)
        assertEquals(2, rows2.single().getInt("a")); assertEquals(ReviewCursor(1, f.length()), c2)
    }

    @Test fun advisoryPreservesPrimaryJsonPayloadAndLeavesRpcErrorAlone() {
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", 3).put("result", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "{\"value\":\"done\"}"))).put("isError", false))
        val out = HarnessReview.attach(reply, "[harness:review] 1 call")!!
        val c = out.getJSONObject("result").getJSONArray("content")
        assertEquals(2, c.length())
        assertEquals("done", JSONObject(c.getJSONObject(0).getString("text")).getString("value"))
        assertEquals("[harness:review] 1 call", c.getJSONObject(1).getString("text"))
        assertFalse(out.getJSONObject("result").getBoolean("isError")) // warn only: the call's own outcome is unchanged
        val err = JSONObject().put("jsonrpc", "2.0").put("id", 4).put("error", JSONObject().put("code", -32601))
        assertEquals(err.toString(), HarnessReview.attach(JSONObject(err.toString()), "x").toString())
        assertSame(reply, HarnessReview.attach(reply, ""))
    }

    @Test fun aReviewIsRecordedAsAHarnessReviewRow() {
        val l = log()
        l.recordReview(caller, "s1", "5", "post", ReviewOutcome(3, "[harness:review] refused", JSONArray().put(JSONObject().put("type", "block")), "block", true))
        val row = JSONObject(File(root, "sessions/com.anthropic.claude/s1.jsonl").readLines().last())
        assertEquals("harness_review", row.getString("subtype")); assertEquals("block", row.getString("verdict")); assertEquals("block", row.getString("mode"))
        assertEquals(1, row.getInt("matched")); assertEquals("5", row.getString("toolUseId")); assertEquals("post", row.getString("phase")); assertFalse(row.has("text"))
    }

    @Test fun deviceRuleFilesAreReadInNameOrder() {
        val d = File(root, "rules").apply { mkdirs() }
        File(d, "b.md").writeText("## harness:block (?i)b\n"); File(d, "a.md").writeText("## harness:warn (?i)a\n"); File(d, "c.txt").writeText("ignored")
        assertEquals(listOf("## harness:warn (?i)a\n", "## harness:block (?i)b\n"), HarnessReview.ruleTexts(d))
        assertTrue(HarnessReview.ruleTexts(File(root, "missing")).isEmpty())
    }

    /** ONE source: the judge inside the signed core must be exactly services/wksig/src/harness-{review,trail}.js (run scripts/sync-harness-core.py after editing). */
    @Test fun coreJsEmbedsTheJudgeSourcesExactly() {
        val core = File("src/main/assets/core/core.js").readText()
        for ((stem, v, fn, ver) in listOf(listOf("harness-trail", "harnessTrail", "gate", "HARNESS_TRAIL_VERSION"))) {
            val src = File("../../services/wksig/src/$stem.js").readText().replace(Regex("(?m)^export "), "").trimEnd('\n')
            val block = core.substringAfter("var $v = (function () {\n").substringBefore("\nreturn { $fn: $fn, version: $ver };")
            assertEquals(stem, src, block)
        }
        assertTrue(core.contains("harnessTrail.gate(io, JSON.parse(inputJson), harnessReview.review)"))
    }
}

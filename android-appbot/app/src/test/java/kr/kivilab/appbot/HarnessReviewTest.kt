package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The past-call review host: offsets per record stream, only new rows reach the core, nothing is evaluated twice, the warning rides on the answer. */
class HarnessReviewTest {
    private lateinit var root: File
    private var t = 1_800_000_000_000L
    private val caller = Caller("claude-ai", "1.0", "com.anthropic.claude", 10234, null, SessionLog.ownerKey("token-r"))
    @Before fun setUp() { root = Files.createTempDirectory("review").toFile() }
    private fun log(max: Long = 5L * 1024 * 1024) = SessionLog(root, "0.1.0", max, clock = { t += 1000; t })
    private fun bash(l: SessionLog, id: String, cmd: String) = l.recordToolUse(caller, "s1", id, "wkappbot_cli", JSONObject().put("args", JSONArray().put("exec").put("bash").put("-c").put(cmd)))
    private fun result(l: SessionLog, id: String) = l.recordToolResult(caller, "s1", id, JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ok"))))

    /** A stand-in for core.review: names every judged tool_use id, warns when a command chains a cd. */
    private class FakeCore {
        val seen = ArrayList<String>()
        var answer = true
        fun evaluate(input: JSONObject): JSONObject? {
            if (!answer) return null
            val rows = input.getJSONArray("rows"); var bad = 0
            for (i in 0 until rows.length()) {
                val c = rows.getJSONObject(i).getJSONObject("message").getJSONArray("content")
                for (j in 0 until c.length()) {
                    val b = c.getJSONObject(j); if (b.optString("type") != "tool_use") continue
                    seen.add(b.getString("id"))
                    if (b.getJSONObject("input").toString().contains("cd ")) bad++
                }
            }
            return JSONObject().put("evaluated", seen.size).put("text", if (bad > 0) "[harness:review] $bad earlier tool call matched" else "")
                .put("warnings", JSONArray().also { a -> repeat(bad) { a.put(JSONObject().put("type", "block")) } })
        }
    }
    private fun review(l: SessionLog, core: FakeCore, max: Long = HarnessReview.MAX_BYTES_PER_CALL) =
        HarnessReview.run(listOf(l.reviewSource(caller, "s1")), l.reviewOffsets(caller, "s1"), emptyList(), max, core::evaluate)

    @Test fun onlyRowsAfterTheSavedOffsetAreEvaluatedAndTheOffsetSurvivesARestart() {
        val l = log(); val core = FakeCore()
        bash(l, "1", "cd /x && ls"); result(l, "1"); bash(l, "2", "ls")
        val first = review(l, core)!!
        assertEquals(listOf("1", "2"), core.seen)
        assertTrue(first.text.startsWith("[harness:review] 1 earlier"))
        assertNull(review(l, core)) // nothing new: the core is not even asked
        assertEquals(listOf("1", "2"), core.seen)
        // a restart: a fresh SessionLog and fresh objects read the same saved offset from disk
        val l2 = log(); bash(l2, "3", "pwd")
        val second = review(l2, core)!!
        assertEquals(listOf("1", "2", "3"), core.seen) // only the new call, never 1 or 2 again
        assertEquals("", second.text) // no warning repeats for the old cd
        assertTrue(File(root, "com.anthropic.claude/s1.review.json").isFile)
    }

    @Test fun withNoCoreTheOffsetStaysSoTheRowsAreReviewedLater() {
        val l = log(); val core = FakeCore().apply { answer = false }
        bash(l, "1", "cd a && b")
        assertNull(review(l, core))
        assertFalse(File(root, "com.anthropic.claude/s1.review.json").exists())
        core.answer = true
        assertNotNull(review(l, core))
        assertEquals(listOf("1"), core.seen)
    }

    @Test fun rowsWithNoToolCallMoveTheOffsetWithoutAskingTheCore() {
        val l = log(); val core = FakeCore()
        l.recordInit(caller, "s1", "2025-11-25", JSONObject().put("name", "claude-ai"))
        assertNull(review(l, core))
        assertTrue(core.seen.isEmpty())
        assertTrue(File(root, "com.anthropic.claude/s1.review.json").isFile)
    }

    @Test fun aSmallBudgetReviewsEveryCallExactlyOnceOverSeveralCalls() {
        val l = log(); val core = FakeCore()
        for (i in 1..12) bash(l, "$i", "echo $i")
        var guard = 0
        while (review(l, core, max = 600) != null && guard++ < 50) Unit
        assertEquals((1..12).map { "$it" }, core.seen)
    }

    @Test fun theCursorStaysValidAcrossARotation() {
        val l = log(max = 700); val core = FakeCore()
        bash(l, "1", "echo one"); bash(l, "2", "echo two")
        review(l, core)
        for (i in 3..9) bash(l, "$i", "echo $i") // forces rotations: <id>.1.jsonl, <id>.2.jsonl, ...
        assertTrue(File(root, "com.anthropic.claude/s1.1.jsonl").isFile)
        var guard = 0
        while (review(l, core) != null && guard++ < 20) Unit
        assertEquals((1..9).map { "$it" }, core.seen)
    }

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

    @Test fun offsetsAreKeptPerStream() {
        val o = ReviewOffsets(File(root, "o.review.json"))
        o.save(mapOf("appbot-session" to ReviewCursor(2, 40), "duet-export" to ReviewCursor(1, 7)))
        assertEquals(mapOf("appbot-session" to ReviewCursor(2, 40), "duet-export" to ReviewCursor(1, 7)), ReviewOffsets(File(root, "o.review.json")).load())
        File(root, "bad.review.json").writeText("not json")
        assertTrue(ReviewOffsets(File(root, "bad.review.json")).load().isEmpty())
    }

    @Test fun theWarningIsAppendedAsOneMoreTextBlockAndAnErrorReplyIsLeftAlone() {
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", 3).put("result", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "done"))).put("isError", false))
        val out = HarnessReview.attach(reply, "[harness:review] 1 earlier tool call")!!
        val c = out.getJSONObject("result").getJSONArray("content")
        assertEquals(2, c.length()); assertEquals("done", c.getJSONObject(0).getString("text"))
        assertEquals("[harness:review] 1 earlier tool call", c.getJSONObject(1).getString("text"))
        assertFalse(out.getJSONObject("result").getBoolean("isError")) // warn only: the call's own outcome is unchanged
        val err = JSONObject().put("jsonrpc", "2.0").put("id", 4).put("error", JSONObject().put("code", -32601))
        assertEquals(err.toString(), HarnessReview.attach(JSONObject(err.toString()), "x").toString())
        assertSame(reply, HarnessReview.attach(reply, ""))
    }

    @Test fun aReviewIsRecordedAsAHarnessReviewRow() {
        val l = log()
        l.recordReview(caller, "s1", "5", ReviewOutcome(3, "[harness:review] 1 earlier", JSONArray().put(JSONObject().put("type", "block").put("call", "Bash(cd a && b)"))))
        val row = JSONObject(File(root, "com.anthropic.claude/s1.jsonl").readLines().last())
        assertEquals("harness_review", row.getString("subtype")); assertEquals("warn", row.getString("verdict"))
        assertEquals(1, row.getInt("matched")); assertEquals("5", row.getString("toolUseId"))
    }

    @Test fun deviceRuleFilesAreReadInNameOrder() {
        val d = File(root, "rules").apply { mkdirs() }
        File(d, "b.md").writeText("## harness:block (?i)b\n"); File(d, "a.md").writeText("## harness:warn (?i)a\n"); File(d, "c.txt").writeText("ignored")
        assertEquals(listOf("## harness:warn (?i)a\n", "## harness:block (?i)b\n"), HarnessReview.ruleTexts(d))
        assertTrue(HarnessReview.ruleTexts(File(root, "missing")).isEmpty())
    }

    /** ONE source: the review block inside the signed core must be exactly services/wksig/src/harness-review.js (run scripts/sync-harness-core.py after editing). */
    @Test fun coreJsEmbedsTheReviewSourceExactly() {
        val src = File("../../services/wksig/src/harness-review.js").readText().replace(Regex("(?m)^export "), "").trimEnd('\n')
        val core = File("src/main/assets/core/core.js").readText()
        val block = core.substringAfter("var harnessReview = (function () {\n").substringBefore("\nreturn { review: review, version: HARNESS_REVIEW_VERSION };")
        assertEquals(src, block)
        assertTrue(core.contains("review: function (inputJson)"))
    }
}

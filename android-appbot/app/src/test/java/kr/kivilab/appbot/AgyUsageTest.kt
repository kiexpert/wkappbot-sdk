package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

/** Read-only `agent usage` agy section: the CLI's own `usage --json` percentages, the local ledger counters, and honest `unmeasured` gaps. */
class AgyUsageTest {
    /** The real `antigravity usage --json` output measured on the phone (agy 1.6.4), merged with its google.Init line. */
    private val realCli = """
ERROR: logging before google.Init: I0101 15:48:23.022082       1 server_zerog.go:64] Initialized Android local timezone to Asia/Seoul
{"conversation_id":"","status":"SUCCESS","response":"Gemini Models\tWeekly Limit Remaining\t82%\t2027-01-03T07:18:42Z\nGemini Models\tFive Hour Limit Remaining\t85%\t2027-01-01T07:02:52Z\nClaude and GPT models\tWeekly Limit Remaining\t100%\t\nClaude and GPT models\tFive Hour Limit Remaining\t100%\t\n","duration_seconds":0,"num_turns":0,"usage":{"input_tokens":0,"output_tokens":0,"thinking_tokens":0,"cache_read_tokens":0,"total_tokens":0},"command":{"name":"usage","data":{"description":"Within each group, models share a weekly limit and a 5-hour limit.","groups":[{"name":"Gemini Models","description":"Models within this group: Gemini Neon, Gemini Carbon, Gemini Helium, Gemini Hydrogen, Orchestrator (Neon), Orchestrator (Carbon)","buckets":[{"id":"gemini-weekly","name":"Weekly Limit Remaining","description":"You have used some of your weekly limit, it will fully refresh in 2 days.","window":"weekly","remaining_fraction":0.8244755268096924,"reset_time":"2027-01-03T07:18:42Z"},{"id":"gemini-5h","name":"Five Hour Limit Remaining","description":"You have used some of your 5-hour limit, it will fully refresh in 14 minutes.","window":"5h","remaining_fraction":0.8460295796394348,"reset_time":"2027-01-01T07:02:52Z"}]},{"name":"Claude and GPT models","description":"Models within this group: Claude Opus 5.5, Claude Sonnet 5.5","buckets":[{"id":"3p-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":1},{"id":"3p-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":1}]}]}}}
""".trim()

    private fun usageJson(groups: JSONArray, status: String = "SUCCESS"): String = JSONObject().put("status", status)
        .put("command", JSONObject().put("name", "usage").put("data", JSONObject().put("groups", groups))).toString()

    private fun group(name: String, vararg buckets: JSONObject): JSONObject =
        JSONObject().put("name", name).put("buckets", JSONArray(buckets.toList()))

    private fun bucket(window: String, fraction: Any, reset: String? = null): JSONObject {
        val o = JSONObject().put("window", window).put("remaining_fraction", fraction)
        if (reset != null) o.put("reset_time", reset)
        return o
    }

    @Test
    fun theRealCliAnswerIsParsedIntoGroupsWithTheClisOwnRemainingPercentages() {
        val answer = AgyUsage.fromCliOutput("agy", 0, false, realCli, nowMillis = 1_000_000L)
        assertEquals("verified", answer.getString("status"))
        assertEquals("agy-cli-usage", answer.getString("source"))
        assertEquals("agy", answer.getString("model"))
        val groups = answer.getJSONArray("groups")
        assertEquals(2, groups.length())
        val gemini = groups.getJSONObject(0)
        assertEquals("Gemini Models", gemini.getString("name"))
        val weekly = gemini.getJSONObject("weekly")
        assertEquals(82.45, weekly.getDouble("remainingPct"), 0.0001)
        assertEquals(17.55, weekly.getDouble("usedPct"), 0.0001)
        assertEquals("weekly", weekly.getString("kind"))
        assertEquals(10080, weekly.getInt("windowMinutes"))
        assertEquals("Gemini Models", weekly.getString("group"))
        assertEquals("gemini-weekly", weekly.getString("bucketId"))
        assertEquals(Instant.parse("2027-01-03T07:18:42Z").epochSecond, weekly.getLong("resetsAt"))
        assertEquals("2027-01-03T07:18:42Z", weekly.getString("resetAt"))
        val five = gemini.getJSONObject("fiveHour")
        assertEquals(84.6, five.getDouble("remainingPct"), 0.0001)
        assertEquals(15.4, five.getDouble("usedPct"), 0.0001)
        assertEquals(300, five.getInt("windowMinutes"))
        assertEquals("2027-01-01T07:02:52Z", five.getString("resetAt"))
        val other = groups.getJSONObject(1)
        assertEquals("Claude and GPT models", other.getString("name"))
        assertEquals(100.0, other.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(0.0, other.getJSONObject("weekly").getDouble("usedPct"), 0.0001)
        assertFalse("a bucket without a reset time carries none", other.getJSONObject("weekly").has("resetsAt"))
        assertFalse(other.getJSONObject("fiveHour").has("resetAt"))
        assertEquals("the top-level weekly is the first group's (Gemini) weekly window", gemini.getJSONObject("weekly").toString(), answer.getJSONObject("weekly").toString())
        assertEquals(4, answer.getJSONArray("windows").length())
        val kinds = (0 until 4).map { answer.getJSONArray("windows").getJSONObject(it).getString("kind") }
        assertEquals(listOf("weekly", "fiveHour", "weekly", "fiveHour"), kinds)
        assertEquals("Claude and GPT models", answer.getJSONArray("windows").getJSONObject(2).getString("group"))
        val msg = answer.getString("message")
        assertTrue(msg, msg.contains("agy: Gemini Models weekly 82.45% left (resets 2027-01-03T07:18:42Z)"))
        assertTrue(msg, msg.contains("5h 84.6% left"))
        assertTrue(msg, msg.contains("Claude and GPT models weekly 100.0% left"))
        assertFalse("the free-text CLI description/response is not echoed", answer.toString().contains("Within each group"))
        assertFalse("timezone noise from the CLI log is not echoed", answer.toString().contains("Asia/Seoul"))
    }

    @Test
    fun aFractionOutsideZeroToOneIsDroppedAndNeverClampedOrTurnedIntoAPercent() {
        val bad = JSONArray().put(group("Gemini Models",
            bucket("weekly", 1.4), bucket("5h", -0.1), bucket("weekly", "NaN"), bucket("5h", "Infinity")))
        val answer = AgyUsage.fromCliOutput("agy", 0, false, usageJson(bad))
        assertEquals("unverified", answer.getString("status"))
        assertEquals("no_usage_in_response", answer.getString("reason"))
        assertTrue(answer.isNull("weekly") && answer.isNull("fiveHour"))
        assertEquals(0, answer.getJSONArray("groups").length())
        assertFalse("no percentage appears when nothing valid was returned", answer.toString().contains("%"))
        assertFalse(answer.toString().contains("remainingPct"))
        val mixed = JSONArray().put(group("Gemini Models", bucket("weekly", 0.5), bucket("5h", 2.0)))
        val ok = AgyUsage.fromCliOutput("agy", 0, false, usageJson(mixed))
        assertEquals("verified", ok.getString("status"))
        assertEquals(50.0, ok.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertTrue("the invalid 5h bucket is dropped", ok.isNull("fiveHour"))
        assertEquals(1, ok.getJSONArray("windows").length())
    }

    @Test
    fun anUnknownWindowNameKeepsItsKindAsWindowWithNoGuessedLength() {
        val g = JSONArray().put(group("Gemini Models", bucket("daily", 0.4), bucket("Weekly", 0.9)))
        val answer = AgyUsage.fromCliOutput("agy", 0, false, usageJson(g))
        assertEquals("verified", answer.getString("status"))
        val windows = answer.getJSONArray("windows")
        assertEquals(2, windows.length())
        assertEquals("window", windows.getJSONObject(0).getString("kind"))
        assertFalse(windows.getJSONObject(0).has("windowMinutes"))
        assertEquals("weekly", windows.getJSONObject(1).getString("kind"))
        assertEquals(10080, windows.getJSONObject(1).getInt("windowMinutes"))
        assertEquals(90.0, windows.getJSONObject(1).getDouble("remainingPct"), 0.0001)
    }

    @Test
    fun badResetTimesAreDroppedAndNeverCrashOnInstant() {
        val g = JSONArray().put(group("Gemini Models", bucket("weekly", 0.7, "2027-01-03T07:18:42Z"),
            bucket("5h", 0.8, "9999-12-31T23:59:59Z"), bucket("5h", 0.9, "not-a-date")))
        val answer = AgyUsage.fromCliOutput("agy", 0, false, usageJson(g))
        assertEquals("verified", answer.getString("status"))
        val first = answer.getJSONArray("windows").getJSONObject(0)
        assertTrue(first.has("resetsAt"))
        val windows = answer.getJSONArray("windows")
        assertFalse("a reset time past 2100 is dropped", windows.getJSONObject(1).has("resetsAt"))
        assertFalse(windows.getJSONObject(2).has("resetsAt"))
    }

    @Test
    fun failuresAnswerUnverifiedWithAReasonAndEchoNoCliText() {
        val notSignedIn = AgyUsage.fromCliOutput("agy", 1, false,
            "open https://example.invalid/login?code=ABCD-1234 to sign in: not signed in")
        assertEquals("unverified", notSignedIn.getString("status"))
        assertEquals("not_signed_in", notSignedIn.getString("reason"))
        assertFalse(notSignedIn.toString().contains("http") || notSignedIn.toString().contains("ABCD-1234"))
        assertEquals("usage_command_exit_2", AgyUsage.fromCliOutput("agy", 2, false, "boom").getString("reason"))
        assertEquals("usage_command_timeout", AgyUsage.fromCliOutput("agy", -1, true, "").getString("reason"))
        assertEquals("invalid_usage_response", AgyUsage.fromCliOutput("agy", 0, false, "not json at all").getString("reason"))
        val statusError = JSONObject().put("status", "ERROR").put("response", "secret-url https://x.invalid").toString()
        val bad = AgyUsage.fromCliOutput("agy", 0, false, statusError)
        assertEquals("usage_command_status_ERROR", bad.getString("reason"))
        assertFalse(bad.toString().contains("x.invalid"))
        val empty = AgyUsage.fromCliOutput("agy", 0, false, usageJson(JSONArray()))
        assertEquals("no_usage_in_response", empty.getString("reason"))
        assertTrue(empty.isNull("weekly") && empty.isNull("fiveHour"))
        assertFalse(empty.toString().contains("%"))
    }

    @Test
    fun jsonNullFieldsAreAbsentAndStringNumbersWork() {
        val g = JSONArray().put(JSONObject().put("name", "Gemini Models").put("buckets", JSONArray()
            .put(JSONObject().put("window", "weekly").put("remaining_fraction", "0.25").put("reset_time", JSONObject.NULL))
            .put(JSONObject().put("window", "5h").put("remaining_fraction", JSONObject.NULL))))
        val answer = AgyUsage.fromCliOutput("agy", 0, false, usageJson(g))
        assertEquals("verified", answer.getString("status"))
        val weekly = answer.getJSONObject("weekly")
        assertEquals(25.0, weekly.getDouble("remainingPct"), 0.0001)
        assertFalse(weekly.has("resetAt"))
        assertFalse(answer.toString().contains("\"null\""))
        val nullGroup = AgyUsage.fromCliOutput("agy", 0, false, JSONObject().put("status", "SUCCESS")
            .put("command", JSONObject().put("data", JSONObject().put("groups", JSONArray().put(JSONObject().put("name", JSONObject.NULL))))).toString())
        assertEquals("no_usage_in_response", nullGroup.getString("reason"))
    }

    @Test
    fun attachingTheAgySectionKeepsEveryCodexFieldUnchanged() {
        val codex = JSONObject().put("ok", true).put("model", "codex").put("status", "verified")
            .put("source", "chatgpt-wham-usage").put("planType", "plus")
            .put("weekly", JSONObject().put("remainingPct", 78.0))
            .put("fiveHour", JSONObject().put("remainingPct", 95.0))
            .put("windows", JSONArray().put(JSONObject().put("kind", "weekly"))).put("message", "codex: ...")
        val before = codex.toString()
        val agy = AgyUsage.fromCliOutput("agy", 0, false, realCli)
        val merged = AgyUsage.attach(codex, agy)
        assertEquals("the original codex answer is not mutated", before, codex.toString())
        for (key in listOf("ok", "model", "status", "source", "planType", "weekly", "fiveHour", "windows", "message")) {
            assertEquals("codex field $key", codex.get(key).toString(), merged.get(key).toString())
        }
        assertEquals("agy", merged.getJSONObject("agy").getString("model"))
        assertEquals("verified", merged.getJSONObject("agy").getString("status"))
    }

    @Test
    fun detectRateLimitReadsTheKnownQuotaWordingAndNeverFlagsABareNumber() {
        val now = Instant.parse("2027-01-01T06:00:00Z").toEpochMilli()
        val hit = AgyUsage.detectRateLimit("Individual quota reached for agy; Resets in 2h14m", now)
        assertNotNull(hit)
        assertEquals(now / 1000L + 2 * 3600L + 14 * 60L, hit!!.resetAt)
        val throttled = AgyUsage.detectRateLimit("HTTP 429 Too Many Requests", now)
        assertNotNull(throttled)
        assertNull("a 429 without a stated reset time has no guessed reset", throttled!!.resetAt)
        assertNotNull(AgyUsage.detectRateLimit("RESOURCE_EXHAUSTED: quota exceeded", now))
        assertNull("a line number 429 is not a rate limit", AgyUsage.detectRateLimit("the answer has 429 lines of text", now))
        assertNull(AgyUsage.detectRateLimit("the usual answer", now))
        val outOfRange = AgyUsage.detectRateLimit("RESOURCE_EXHAUSTED Resets in 999999h0m", now)
        assertNotNull("the rate-limit hit is still recorded", outOfRange)
        assertNull("an out-of-range reset time is not kept", outOfRange!!.resetAt)
    }

    @Test
    fun theLedgerRecordsEventsAndSkipsMalformedOrUnwritableLines() {
        val dir = Files.createTempDirectory("agy-ledger").toFile()
        val file = File(dir, "usage-events.jsonl")
        val ledger = AgyUsageLedger(file)
        ledger.record("refused", 1000L) { put("code", "agy_busy") }
        ledger.record("start", 2000L) { put("sector", "s1") }
        ledger.record("end", 3000L) { put("outcome", "ok") }
        assertEquals(3, ledger.lines().size)
        val lines = ledger.lines() + "not json" + "{}"
        val m = AgyUsage.measured(lines, null, 3000L, 0, false)
        assertEquals(1, m.getJSONObject("total").getInt("busyRefusals"))
        assertEquals(1, m.getJSONObject("total").getInt("starts"))
        assertEquals(1, m.getJSONObject("total").getInt("ok"))
        val unwritable = AgyUsageLedger(File(dir, "file-as-dir").apply { writeText("x") }.resolve("child.jsonl"))
        unwritable.record("start") { put("sector", "s") }
        assertTrue(unwritable.lines().isEmpty())
    }

    @Test
    fun aLedgerPastItsByteCapIsTrimmedToItsNewestEntries() {
        val dir = Files.createTempDirectory("agy-ledger-big").toFile()
        val file = File(dir, "usage-events.jsonl")
        val one = JSONObject().put("ts", 1L).put("e", "start").put("sector", "x".repeat(200)).toString()
        file.writeText((1..3000).joinToString("") { one + "\n" })
        assertTrue(file.length() > AgyUsageLedger.MAX_BYTES)
        val ledger = AgyUsageLedger(file)
        ledger.record("start", 2L) { put("sector", "newest") }
        val lines = ledger.lines()
        assertTrue(lines.size <= AgyUsageLedger.MAX_KEEP + 1)
        assertTrue(lines.last().contains("newest"))
    }

    @Test
    fun measuredCountsTodayAndTotalAndBuildsTheBackoffReleaseTime() {
        val now = Instant.parse("2027-01-01T12:00:00Z").toEpochMilli()
        val nowSec = now / 1000L
        val today = Instant.parse("2027-01-01T09:00:00Z").toEpochMilli()
        val yesterday = Instant.parse("2026-12-31T09:00:00Z").toEpochMilli()
        val resetAt = nowSec + 3600L
        fun ev(ts: Long, e: String, f: JSONObject.() -> Unit = {}): String = JSONObject().put("ts", ts).put("e", e).apply(f).toString()
        val lines = listOf(
            ev(yesterday, "start") { put("sector", "old") },
            ev(yesterday, "end") { put("outcome", "ok") },
            ev(today, "refused") { put("code", "agy_busy") },
            ev(today, "refused") { put("code", "needs_login") },
            ev(today, "start") { put("sector", "s1") },
            ev(today, "end") { put("outcome", "failed"); put("rateLimited", true); put("resetAt", resetAt) },
            ev(today, "start") { put("sector", "s2") },
            ev(today, "end") { put("outcome", "timeout") })
        val m = AgyUsage.measured(lines, null, now, runningSectors = 1, processRunning = true)
        val todayObj = m.getJSONObject("today")
        assertEquals(2, todayObj.getInt("starts"))
        assertEquals(1, todayObj.getInt("failed"))
        assertEquals(1, todayObj.getInt("timeout"))
        assertEquals(1, todayObj.getInt("busyRefusals"))
        assertEquals(1, todayObj.getInt("needsLogin"))
        assertEquals(1, todayObj.getInt("rateLimitHits"))
        val total = m.getJSONObject("total")
        assertEquals(3, total.getInt("starts"))
        assertEquals(1, total.getInt("ok"))
        assertEquals(1, total.getInt("failed"))
        assertEquals(1, total.getInt("timeout"))
        assertEquals(1, total.getInt("busyRefusals"))
        assertEquals("the first event starts the ledger coverage", Instant.ofEpochMilli(yesterday).toString(), m.getString("since"))
        val backoff = m.getJSONObject("backoff")
        assertTrue(backoff.getBoolean("available"))
        assertEquals("measured", backoff.getString("status"))
        assertTrue(backoff.getBoolean("active"))
        assertEquals(Instant.ofEpochSecond(resetAt).toString(), backoff.getString("until"))
        assertEquals(1, m.getJSONObject("now").getInt("runningSectors"))
        assertTrue(m.getJSONObject("now").getBoolean("processRunning"))
        assertFalse(m.getJSONObject("agyCliLogs").getBoolean("available"))
        assertEquals("unmeasured", m.getJSONObject("agyCliLogs").getString("status"))
    }

    @Test
    fun aRateLimitWithoutAResetTimeOrAPassedOneIsReportedHonestly() {
        val now = Instant.parse("2027-01-01T12:00:00Z").toEpochMilli()
        val ms = { e: String, f: JSONObject.() -> Unit -> JSONObject().put("ts", now).put("e", e).apply(f).toString() }
        val noReset = AgyUsage.measured(listOf(ms("end") { put("outcome", "failed"); put("rateLimited", true) }), null, now, 0, false)
        val b1 = noReset.getJSONObject("backoff")
        assertFalse(b1.getBoolean("available"))
        assertEquals("unmeasured", b1.getString("status"))
        assertEquals("reset_time_not_reported_by_agy", b1.getString("reason"))
        assertTrue(b1.isNull("until"))
        val expired = AgyUsage.measured(listOf(ms("end") { put("outcome", "failed"); put("rateLimited", true); put("resetAt", now / 1000L - 60L) }),
            null, now, 0, false).getJSONObject("backoff")
        assertTrue(expired.getBoolean("available"))
        assertFalse(expired.getBoolean("active"))
        assertTrue(expired.isNull("until"))
        val none = AgyUsage.measured(emptyList(), null, now, 0, false).getJSONObject("backoff")
        assertTrue(none.getBoolean("available"))
        assertFalse(none.getBoolean("active"))
    }

    @Test
    fun theClisOwnLogFolderIsCountedWithoutInventingMissingFiles() {
        val dir = Files.createTempDirectory("agy-logs").toFile()
        val now = Instant.parse("2027-01-01T12:00:00Z").toEpochMilli()
        File(dir, "cli-20270101_090000.log").apply { writeText("x"); setLastModified(Instant.parse("2027-01-01T09:00:00Z").toEpochMilli()) }
        File(dir, "cli-20261231_090000.log").apply { writeText("x"); setLastModified(Instant.parse("2026-12-31T09:00:00Z").toEpochMilli()) }
        File(dir, "other.log").apply { writeText("x"); setLastModified(Instant.parse("2027-01-01T09:00:00Z").toEpochMilli()) }
        val logs = AgyUsage.measured(emptyList(), dir, now, 0, false).getJSONObject("agyCliLogs")
        assertTrue(logs.getBoolean("available"))
        assertEquals(2, logs.getInt("total"))
        assertEquals(1, logs.getInt("today"))
        assertEquals("2027-01-01T09:00:00Z", logs.getString("latestAt"))
        val missing = AgyUsage.measured(emptyList(), File(dir, "nope"), now, 0, false).getJSONObject("agyCliLogs")
        assertFalse(missing.getBoolean("available"))
        assertEquals("agy_log_dir_missing", missing.getString("reason"))
    }

    @Test
    fun withLocalAddsMeasuredAndMarksEveryUnavailableItemUnmeasured() {
        val now = Instant.parse("2027-01-01T12:00:00Z").toEpochMilli()
        val dir = Files.createTempDirectory("agy-local").toFile()
        val verified = AgyUsage.fromCliOutput("agy", 0, false, realCli)
        val withOk = AgyUsage.withLocal(verified, emptyList(), dir, now, 0, false)
        assertTrue(withOk.getBoolean("available"))
        assertEquals("verified", withOk.getString("status"))
        assertTrue(withOk.has("measured"))
        val unOk = withOk.getJSONObject("unmeasured")
        assertFalse("verified quota is not listed as unmeasured", unOk.has("quota"))
        assertEquals("unmeasured", unOk.getJSONObject("historyBeforeLedger").getString("status"))
        assertFalse(unOk.getJSONObject("historyBeforeLedger").getBoolean("available"))
        assertEquals("agy_cli_reports_quota_per_model_group_only", unOk.getJSONObject("perModelQuota").getString("reason"))
        assertFalse(unOk.getJSONObject("perModelQuota").getBoolean("available"))
        assertEquals("agy_usage_command_reports_no_token_count", unOk.getJSONObject("tokenUsage").getString("reason"))
        assertEquals("unmeasured", unOk.getJSONObject("tokenUsage").getString("status"))
        val failed = AgyUsage.withLocal(AgyUsage.fromCliOutput("agy", 2, false, "x"), emptyList(), dir, now, 0, false)
        assertFalse(failed.getBoolean("available"))
        assertEquals("unverified", failed.getString("status"))
        val quota = failed.getJSONObject("unmeasured").getJSONObject("quota")
        assertFalse(quota.getBoolean("available"))
        assertEquals("unmeasured", quota.getString("status"))
        assertEquals("usage_command_exit_2", quota.getString("reason"))
        val noLogs = AgyUsage.withLocal(AgyUsage.fromCliOutput("agy", 0, false, realCli), emptyList(), File(dir, "none"), now, 0, false)
        assertTrue(noLogs.getJSONObject("unmeasured").has("agyCliLogs"))
        // a verified answer keeps the CLI percentages, the other answers carry no percentage at all
        assertTrue(noLogs.toString().contains("82.45%"))
        assertFalse(failed.toString().contains("remainingPct") || failed.toString().contains("%"))
    }
}

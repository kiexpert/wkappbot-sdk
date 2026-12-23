package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpActionGateTest {
    private var now = 1_800_000_000_000L
    private fun gate() = McpActionGate { now }
    private fun cli(vararg a: String) = JSONObject().put("args", JSONArray(a.toList()))
    private fun refused(d: McpActionGate.Decision, lock: String) {
        assertTrue("expected refusal, got $d", d is McpActionGate.Decision.Refuse)
        assertEquals(lock, (d as McpActionGate.Decision.Refuse).lock)
    }
    private fun allowed(d: McpActionGate.Decision) = assertSame(McpActionGate.Decision.Allow, d)
    private val tap = JSONObject()

    @Test fun firstActionCallIsRefusedWithBriefingAndSecondPassesAfterSearch() {
        val g = gate()
        val d = g.check("s1", "a11y_tap", tap)
        refused(d, "on-load")
        val text = g.refusalResult(d as McpActionGate.Decision.Refuse).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text.contains("AppBot on-load briefing")); assertTrue(text.contains("did NOT run"))
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "open", "kakao", "room")))
        allowed(g.check("s1", "a11y_tap", tap)) // briefing already served, intent stated
    }

    @Test fun actionBeforeAnySkillSearchIsRefusedPassesAfterThreeWordsAndRefusedAfterIdle() {
        val g = gate()
        g.markOnloadServed("s1") // briefing already delivered on a read-only first call
        refused(g.check("s1", "ai_send", tap), "intent")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "two", "words"))) // search runs, but 2 words do not unlock
        refused(g.check("s1", "ai_send", tap), "intent")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "send", "a", "message")))
        allowed(g.check("s1", "ai_send", tap))
        now += McpActionGate.INTENT_IDLE_MS - 1; allowed(g.check("s1", "ai_send", tap))
        now += 2; refused(g.check("s1", "ai_send", tap), "intent")
        allowed(g.check("s1", "wkappbot_cli", JSONObject().put("args", "skill search one two three")))
        allowed(g.check("s1", "ai_send", tap))
    }

    private fun intentParity(): List<Pair<Int, String>> =
        checkNotNull(javaClass.getResourceAsStream("/intent-search-parity.tsv")).bufferedReader().useLines { lines ->
            lines.map { line -> line.substringBefore('\t').toInt() to line.substringAfter('\t') }.toList()
        }

    @Test fun canonicalFourChainCountMatchesSharedGatewayFixtures() {
        for ((words, query) in intentParity()) {
            assertEquals(query, words, McpActionGate.skillSearchWords(listOf("skill", "search", query)))
        }
    }

    @Test fun keepValueIsDroppedWhetherQuotedOrInsideOneItem() {
        fun count(vararg terms: String) = McpActionGate.skillSearchWords(listOf("skill", "search") + terms)
        assertEquals(2, count("open", "settings", "--keep", "a quoted value"))
        assertEquals(2, count("open settings --keep", "layout"))
        assertEquals(2, count("open settings", "--keep layout"))
    }

    @Test fun presentationKeepValueDoesNotBecomeIntentEvidence() {
        val (words, token) = intentParity().first()
        assertEquals(words, McpActionGate.skillSearchWords(listOf("skill", "search", token, "--keep", "layout")))
        assertEquals(2, McpActionGate.skillSearchWords(listOf("skill", "search", "open", "settings", "--keep", "layout")))
    }

    @Test fun canonicalFourChainPreservesTheRequiredReadAndSessionGates() {
        val g = gate(); g.markOnloadServed("a"); g.markOnloadServed("b")
        val version = "fixture-version"
        val hash = "1".repeat(64)
        g.setRequired(RequiredSkills(version, mapOf("on-load" to hash)))
        allowed(g.check("a", "wkappbot_cli", cli("skill", "search", intentParity().first().second)))
        refused(g.check("a", "a11y_tap", tap), "skills")
        assertTrue(g.recordRead("a", "on-load", hash, version))
        assertTrue(g.recordRead("b", "on-load", hash, version))
        allowed(g.check("a", "a11y_tap", tap))
        for ((words, malformed) in intentParity()) if (words < McpActionGate.MIN_SEARCH_WORDS) {
            allowed(g.check("b", "wkappbot_cli", cli("skill", "search", malformed)))
            refused(g.check("b", "a11y_tap", tap), "intent")
        }
    }

    @Test fun searchInOneSessionDoesNotUnlockAnother() {
        val g = gate(); g.markOnloadServed("a"); g.markOnloadServed("b")
        allowed(g.check("a", "wkappbot_cli", cli("skill", "search", "x", "y", "z")))
        allowed(g.check("a", "a11y_type", tap)); refused(g.check("b", "a11y_type", tap), "intent")
    }

    @Test fun readOnlyToolsAlwaysRun() {
        val g = gate()
        for (t in McpActionGate.READ_ONLY_TOOLS) allowed(g.check("s1", t, JSONObject()))
        allowed(g.check(null, "a11y_tree", JSONObject()))
        for (sub in listOf("read", "list")) allowed(g.check("s1", "wkappbot_cli", cli("skill", sub, "x")))
    }

    @Test fun everyActionToolIsRefusedBeforeIntent() {
        val g = gate(); g.markOnloadServed("s1")
        val actions = listOf("ai_send", "ai_ack", "a11y_tap", "a11y_click", "a11y_type", "a11y_scroll", "a11y_swipe", "a11y_long_press",
            "a11y_paste", "a11y_cut", "a11y_select", "global_action", "app_launch", "app_focus", "intent", "browser_open", "browser_click",
            "kakao_open", "saf_write", "saf_grant", "saf_revoke", "app_settings_set", "speak", "apk_update_request")
        for (t in actions) refused(g.check("s1", t, JSONObject()), "intent")
        refused(g.check("s1", "wkappbot_cli", cli("a11y", "click", "OK")), "intent")
        refused(g.check("s1", "wkappbot_cli", cli("skill", "contribute", "x")), "intent")
    }

    @Test fun nullSessionIsLockedForActionsAndNeverUnlocks() {
        val g = gate()
        refused(g.check(null, "a11y_tap", tap), "no-session")
        allowed(g.check(null, "wkappbot_cli", cli("skill", "search", "a", "b", "c")))
        refused(g.check(null, "a11y_tap", tap), "no-session")
        assertEquals(2, g.refusalCount(null))
    }

    @Test fun refusalsAreCountedPerSession() {
        val g = gate()
        g.check("s1", "a11y_tap", tap); g.check("s1", "a11y_tap", tap); g.check("s2", "a11y_tap", tap)
        assertEquals(2, g.refusalCount("s1")); assertEquals(1, g.refusalCount("s2")); assertEquals(0, g.refusalCount("s3"))
    }

    @Test fun refusalResultIsAnErrorAndSuccessKeepsToolJsonUntouched() {
        val g = gate()
        val r = g.refusalResult(g.check("s1", "a11y_tap", tap) as McpActionGate.Decision.Refuse)
        assertTrue(r.getBoolean("isError")); assertTrue(r.getJSONArray("content").getJSONObject(0).getString("text").startsWith("REFUSED[on-load-lock]"))
        // On allow the gate returns Allow and never builds a result: the tool's own JSON stays content[0].
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "a", "b", "c")))
        allowed(g.check("s1", "a11y_tap", tap))
    }

    // Owner's three tests (wksig PR 76 question 2): completion is owned by this gate, keyed by the verified MCP session id.
    @Test fun aPartialSkillSearchKeepsActionToolsBlockedAndChangesNothing() {
        val g = gate(); g.markOnloadServed("s1")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "only", "two")))
        refused(g.check("s1", "a11y_tap", tap), "intent")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "read", "some-skill"))) // a bare read is not intent either
        refused(g.check("s1", "a11y_tap", tap), "intent")
    }
    @Test fun theFullSkillSearchUnlocksThatSession() {
        val g = gate(); g.markOnloadServed("s1")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "open", "chatgpt", "app")))
        allowed(g.check("s1", "a11y_tap", tap))
    }
    @Test fun anotherSessionStaysLockedAfterTheFullSearch() {
        val g = gate(); g.markOnloadServed("s1"); g.markOnloadServed("s2")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "open", "chatgpt", "app")))
        allowed(g.check("s1", "a11y_tap", tap)); refused(g.check("s2", "a11y_tap", tap), "intent")
    }

    // Item 13 acceptance: the six calls of the recorded device sessions, each on a fresh MCP session. An action tool's first call is refused.
    @Test fun replayOfTheSixRecordedDeviceCallsGivesSixOfSix() {
        val g = gate()
        data class Row(val session: String, val tool: String, val refusedFirst: Boolean)
        val rows = listOf(Row("52ef78cd", "a11y_windows", false), Row("52ef78cd", "app_launch", true), Row("8345c050", "core_status", false),
            Row("8345c050", "ai_list", false), Row("1ca3ac13", "speak", true), Row("67e7c566", "intent", true))
        var pass = 0
        for (r in rows) {
            val fresh = "fresh-" + r.session + "-" + r.tool
            val d = g.check(fresh, r.tool, JSONObject())
            val ok = (d is McpActionGate.Decision.Refuse) == r.refusedFirst &&
                (d !is McpActionGate.Decision.Refuse || g.refusalResult(d).let { it.getBoolean("isError") && Regex("on-load|intent|skill search").containsMatchIn(it.getJSONArray("content").getJSONObject(0).getString("text")) })
            // after a 3-word skill search the same action is allowed
            val after = if (r.refusedFirst) { g.check(fresh, "wkappbot_cli", cli("skill", "search", "any", "three", "words")); g.check(fresh, r.tool, JSONObject()) } else McpActionGate.Decision.Allow
            if (ok && after === McpActionGate.Decision.Allow) pass++ else System.out.println("REPLAY FAIL ${r.tool}")
        }
        System.out.println("RESULT $pass/6")
        assertEquals(6, pass)
    }
}

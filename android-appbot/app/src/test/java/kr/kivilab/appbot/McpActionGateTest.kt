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

    // ---- screen reading on the explicit continuation: AppBot's own window only (OwnWindowPolicy) ----

    private val own = OwnWindowPolicy.PACKAGE
    private fun box(l: Int, t: Int, r: Int, b: Int) = OwnWindowPolicy.Box(l, t, r, b)
    private fun app(id: Int = 7, pkg: String? = own, layer: Int = 1, at: OwnWindowPolicy.Box = box(0, 0, 1000, 2000)) =
        OwnWindowPolicy.Win(id, pkg, true, layer, at)
    private fun bar(at: OwnWindowPolicy.Box, pkg: String? = "com.android.systemui") = OwnWindowPolicy.Win(90, pkg, false, 5, at)

    @Test fun ownWindowOtherPackageAndNonApplicationAreRefused() {
        assertEquals(box(0, 0, 1000, 2000), OwnWindowPolicy.crop(listOf(app()), 7))
        for (pkg in listOf("com.example.other", "kr.kivilab.appbot.other", null)) assertNull(OwnWindowPolicy.crop(listOf(app(pkg = pkg)), 7))
        assertNull(OwnWindowPolicy.crop(listOf(OwnWindowPolicy.Win(7, own, false, 1, box(0, 0, 100, 100))), 7))
        assertNull(OwnWindowPolicy.crop(listOf(app()), 8))
        assertNull(OwnWindowPolicy.crop(emptyList(), 7))
    }

    @Test fun ownWindowEdgeBarsAreCutOffAndAnythingElseOnTopIsRefused() {
        val bars = listOf(app(), bar(box(0, 0, 1000, 80)), OwnWindowPolicy.Win(91, null, false, 6, box(0, 1900, 1000, 2000)))
        assertEquals(box(0, 80, 1000, 1900), OwnWindowPolicy.crop(bars, 7))
        val dialog = app(id = 8, pkg = "com.example.other", layer = 3, at = box(100, 500, 900, 900))
        assertNull(OwnWindowPolicy.crop(listOf(app(), dialog), 7))
        assertNull(OwnWindowPolicy.crop(listOf(app(), bar(box(960, 800, 1000, 900))), 7)) // side handle
        assertNull(OwnWindowPolicy.crop(listOf(app(), bar(box(0, 0, 1000, 2000))), 7)) // full shade
        assertNull(OwnWindowPolicy.crop(listOf(app(), bar(box(0, 900, 1000, 1100))), 7)) // band across the middle
    }

    @Test fun ownWindowIgnoresWindowsBelowBesideOrItsOwn() {
        val windows = listOf(app(), app(id = 8, pkg = "com.example.other", layer = 0),
            app(id = 9, pkg = "com.example.other", layer = 3, at = box(1000, 0, 2000, 2000)), bar(box(100, 100, 200, 200), pkg = own))
        assertEquals(box(0, 0, 1000, 2000), OwnWindowPolicy.crop(windows, 7))
    }

    /** The bare Guide page, reported as the screens report it, two quiet seconds ago. */
    private fun guidePage(change: (OwnPage) -> Unit = {}): OwnPage {
        now = 0
        val page = OwnPage { now }
        page.secure = { false }
        page.report(OwnPage.RESUMED, true); page.report(OwnPage.SCREEN, "HOME"); page.report(OwnPage.GUIDE_TAB, true)
        page.report(OwnPage.ADVANCED, false); page.report(OwnPage.CHAT_LINES, 0); page.report(OwnPage.CHAT_DRAFT, false)
        change(page)
        now = 2_000
        return page
    }

    @Test fun guidePagePasses() {
        assertNotNull(guidePage().capturable())
        assertNotNull(guidePage { it.report(OwnPage.TRANSCRIPT_ROWS, 0) }.capturable())
        println("PASS guidePagePasses")
    }

    @Test fun everyPageThatCanShowATokenCodeOrFreeTextIsRefused() {
        val pages = mapOf<String, (OwnPage) -> Unit>(
            "settings: pairing code and new token" to { p -> p.report(OwnPage.ADVANCED, true) },
            "SDK and web tabs" to { p -> p.report(OwnPage.GUIDE_TAB, false) },
            "sign-in code, consent and browser activities cover MainActivity" to { p -> p.report(OwnPage.RESUMED, false) },
            "AI notifications" to { p -> p.report(OwnPage.SCREEN, "AI_NOTIFICATIONS") },
            "dictation records" to { p -> p.report(OwnPage.SCREEN, "DICTATION_RECORDS") },
            "chat lines" to { p -> p.report(OwnPage.CHAT_LINES, 1) },
            "chat input" to { p -> p.report(OwnPage.CHAT_DRAFT, true) },
            "transcripts on the Guide page" to { p -> p.report(OwnPage.TRANSCRIPT_ROWS, 2) },
            "transcripts still loading" to { p -> p.report(OwnPage.TRANSCRIPT_ROWS, -1) },
            "FLAG_SECURE" to { p -> p.secure = { true } },
            "FLAG_SECURE unknown" to { p -> p.secure = { null } },
        )
        for ((name, change) in pages) { assertNull(name, guidePage(change).capturable()); println("PASS refused: $name") }
        println("PASS everyPageThatCanShowATokenCodeOrFreeTextIsRefused ${pages.size}/${pages.size}")
    }

    @Test fun unknownOrJustChangedPageIsRefused() {
        now = 5_000
        assertNull(OwnPage { now }.capturable())
        assertNull(guidePage { it.report(OwnPage.SCREEN, "SOMETHING_NEW") }.capturable())
        val partial = OwnPage { now }.apply { secure = { false }; report(OwnPage.RESUMED, true); report(OwnPage.SCREEN, "HOME") }
        now = 9_000
        assertNull(partial.capturable())
        val page = guidePage()
        val before = page.capturable()!!
        page.report(OwnPage.ADVANCED, true); page.report(OwnPage.ADVANCED, false)
        assertNull(page.capturable()) // pixels of the previous page may still be on screen
        now += OwnPage.QUIET_MS
        assertNotEquals(before, page.capturable())
        println("PASS unknownOrJustChangedPageIsRefused")
    }

    @Test fun aDialogOrSecondAppBotScreenIsRefused() {
        assertTrue(OwnWindowPolicy.onlyOwnScreen(listOf(app(), app(id = 8, pkg = "com.example.other"), bar(box(0, 0, 9, 9), pkg = own))))
        assertFalse(OwnWindowPolicy.onlyOwnScreen(listOf(app(), app(id = 8, layer = 3))))
        assertFalse(OwnWindowPolicy.onlyOwnScreen(listOf(app(pkg = "com.example.other"))))
        println("PASS aDialogOrSecondAppBotScreenIsRefused")
    }

    @Test fun ownWindowListKeepsNoOtherPackage() {
        fun w(pkg: Any, id: Int) = JSONObject().put("packageName", pkg).put("windowId", id)
        val inventory = JSONObject().put("windows", JSONArray().put(w(own, 7)).put(w("com.example.other", 8)).put(w(JSONObject.NULL, 9)))
            .put("displaySummary", JSONArray().put(JSONObject().put("osApplicationWindows", 3))).put("truncated", false)
        val out = OwnWindowPolicy.ownWindows(inventory)
        assertEquals(1, out.getJSONArray("windows").length())
        assertEquals(7, out.getJSONArray("windows").getJSONObject(0).getInt("windowId"))
        assertFalse(out.has("displaySummary"))
        assertFalse(out.toString().contains("com.example.other"))
        assertTrue(OwnWindowPolicy.ownWindows(JSONObject().put("error", "accessibility_unavailable")).has("error"))
    }

    @Test fun aChangedSkillListVersionLocksBothScreenReadsAgain() {
        val g = gate().apply { listRequired = true }
        fun list(version: String) = RequiredSkills(version, mapOf("on-load" to "h"))
        g.setRequired(list("v1"))
        assertTrue(g.recordRead("s1", "on-load", null, null))
        assertTrue(g.recordSearch("s1", 3))
        val shot = JSONObject().put("windowId", 7)
        allowed(g.check("s1", "a11y_screenshot", shot)); allowed(g.check("s1", "a11y_windows", JSONObject()))
        g.setRequired(list("v2"))
        refused(g.check("s1", "a11y_screenshot", shot), "skills"); refused(g.check("s1", "a11y_windows", JSONObject()), "skills")
    }

    @Test fun aiInboxIsOpenBeforeSubscribeAndNeverCountsAsTheSubscribeCall() {
        // legacy mode (no required list): a read-only call runs before the on-load briefing, like ai_list/ai_recv
        val legacy = gate()
        allowed(legacy.check("s0", "ai_inbox", JSONObject()))

        // skill-list mode: ai_inbox waits for the skill read and intent search like every other read-only tool,
        // then stays open before the subscribe step, without subscribing the session
        val g = gate().apply { listRequired = true }
        g.setRequired(RequiredSkills("v1", mapOf("on-load" to "h")))
        refused(g.check("s1", "ai_inbox", JSONObject()), "skills")
        assertTrue(g.recordRead("s1", "on-load", null, null))
        refused(g.check("s1", "ai_inbox", JSONObject(), phoneNotices = true), "intent")
        allowed(g.check("s1", "wkappbot_cli", cli("skill", "search", "ai", "inbox", "read")))
        assertTrue(g.recordSearch("s1", 3))
        allowed(g.check("s1", "ai_inbox", JSONObject(), phoneNotices = true))
        allowed(g.check("s1", "wkappbot_cli", cli("ai", "inbox", "0"), phoneNotices = true))
        assertFalse("ai_inbox never marks the session subscribed", g.subscribed("s1"))
        refused(g.check("s1", "a11y_tap", tap, phoneNotices = true), "subscribe")
        // only the real subscribe call satisfies the step
        allowed(g.check("s1", "ai_recv", JSONObject(), phoneNotices = true))
        assertTrue(g.subscribed("s1"))
        allowed(g.check("s1", "a11y_tap", tap, phoneNotices = true))
        // the CLI form is open before the subscribe step of another session too, and subscribes nothing
        assertTrue(g.recordRead("s2", "on-load", null, null))
        allowed(g.check("s2", "wkappbot_cli", cli("skill", "search", "ai", "inbox", "gate")))
        assertTrue(g.recordSearch("s2", 3))
        allowed(g.check("s2", "wkappbot_cli", cli("ai", "inbox", "0"), phoneNotices = true))
        assertFalse(g.subscribed("s2"))
        refused(g.check("s2", "a11y_tap", tap, phoneNotices = true), "subscribe")
    }
}

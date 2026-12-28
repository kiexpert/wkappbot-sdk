package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RequiredSkillsGateTest {
    private var now = 1_800_000_000_000L
    private val h1 = "a".repeat(64); private val h2 = "b".repeat(64)
    private val sA = "1".repeat(32); private val sB = "2".repeat(32)
    private fun gate(version: String = "v1", vararg ids: Pair<String, String>) = McpActionGate { now }.also { it.setRequired(RequiredSkills(version, mapOf(*ids))) }
    private fun cli(vararg a: String) = JSONObject().put("args", JSONArray(a.toList()))
    private val tap = JSONObject()
    private fun text(g: McpActionGate, d: McpActionGate.Decision) = g.refusalResult(d as McpActionGate.Decision.Refuse).getJSONArray("content").getJSONObject(0).getString("text")
    /** Serve the briefing once (the on-load lock refuses the first action) so the next refusal is the one under test. */
    private fun pastOnload(g: McpActionGate, s: String) { g.check(s, "a11y_tap", tap) }

    @Test fun theRefusalNamesTheMissingIdsAndTheListVersion() {
        val g = gate("v7", "on-load" to h1, "wkappbot-rules" to h2)
        pastOnload(g, sA)
        val d = g.check(sA, "a11y_tap", tap)
        assertEquals("skills", (d as McpActionGate.Decision.Refuse).lock)
        val t = text(g, d)
        println("refusal sample: $t")
        assertTrue("v7" in t); assertTrue("on-load" in t); assertTrue("wkappbot-rules" in t); assertTrue("did NOT run" in t)
    }

    @Test fun aGatewayReceiptForTheCurrentVersionAndHashCountsOnlyForItsOwnSession() {
        val g = gate("v7", "on-load" to h1)
        pastOnload(g, sA); pastOnload(g, sB)
        assertTrue(g.recordRead(sA, "on-load", h1, "v7"))
        assertTrue(g.recordSearch(sA, 3))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "wkappbot_cli", cli("ai", "recv")))
        val other = g.check(sB, "wkappbot_cli", cli("ai", "recv"))
        assertEquals("skills", (other as McpActionGate.Decision.Refuse).lock) // another session is still blocked
    }

    @Test fun aStaleVersionAWrongHashOrAnUnlistedIdIsRefusedAndTheLockNamesTheCurrentVersion() {
        val g = gate("v8", "on-load" to h1)
        pastOnload(g, sA)
        assertFalse(g.recordRead(sA, "on-load", h1, "v7"))      // stale list version
        assertFalse(g.recordRead(sA, "on-load", h2, "v8"))      // content the list does not hold
        assertFalse(g.recordRead(sA, "not-listed", h1, "v8"))
        assertFalse(g.recordSearch(sA, 2))                       // too few words
        val d = g.check(sA, "a11y_tap", tap)
        assertTrue("v8" in text(g, d))
    }

    @Test fun aSkillTheSessionReadThroughThePhoneCountsAndANewListVersionMakesItReadAgain() {
        val g = gate("v1", "on-load" to h1)
        pastOnload(g, sA)
        assertTrue(g.recordRead(sA, "on-load", null, null))      // the phone served it itself
        g.recordSearch(sA, 3)
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tap", tap))
        g.setRequired(RequiredSkills("v2", mapOf("on-load" to h2)))
        assertEquals("skills", (g.check(sA, "a11y_tap", tap) as McpActionGate.Decision.Refuse).lock)
    }

    @Test fun withNoListTheOldLocksApplyUnchanged() {
        val g = McpActionGate { now }
        pastOnload(g, sA)
        assertEquals("intent", (g.check(sA, "a11y_tap", tap) as McpActionGate.Decision.Refuse).lock)
    }

    @Test fun receiptFramesAreParsedStrictly() {
        val g = gate("v7", "on-load" to h1)
        pastOnload(g, sA)
        fun frame(vararg kv: Pair<String, Any>) = JSONObject().also { o -> kv.forEach { (k, v) -> o.put(k, v) } }
        assertFalse(GateReceipts.apply(g, frame("type" to "http_request")))
        assertFalse(GateReceipts.apply(g, frame("type" to "gate_receipt", "session" to "short", "kind" to "read", "skill" to "on-load", "hash" to h1, "list_version" to "v7")))
        assertFalse(GateReceipts.apply(g, frame("type" to "gate_receipt", "session" to sA, "kind" to "delete")))
        assertTrue(GateReceipts.apply(g, frame("type" to "gate_receipt", "session" to sA, "kind" to "read", "skill" to "on-load", "hash" to h1, "list_version" to "v7")))
        assertTrue(GateReceipts.apply(g, frame("type" to "gate_receipt", "session" to sA, "kind" to "search", "words" to 4)))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tap", tap))
    }

    @Test fun theListParsesStrictlyAndRoundTrips() {
        val l = RequiredSkills.parse(RequiredSkills("v7", mapOf("on-load" to h1)).toJson().toString())!!
        assertEquals("v7", l.version); assertEquals(mapOf("on-load" to h1), l.skills)
        assertNull(RequiredSkills.parse("{\"version\":\"v7\",\"skills\":[{\"id\":\"on-load\",\"hash\":\"short\"}]}"))
        assertNull(RequiredSkills.parse("{\"version\":\"bad version\",\"skills\":[]}"))
        assertNull(RequiredSkills.parse("not json"))
    }

    // ---- the list was not received (owner: "못 받으면 못 받았다고 알려주고, 받은 것은 통과") ----
    private fun closedGate() = McpActionGate { now }.also { it.listRequired = true }

    @Test fun withNoListANonReadOnlyCallIsRefusedPlainlyAndAsksForAFetch() {
        val g = closedGate(); var asked = 0; g.onListMissing = { asked++ }
        g.setNotReceived("fetch failed: HTTP 503")
        val d = g.check(sA, "a11y_tap", tap)
        assertEquals("skills", (d as McpActionGate.Decision.Refuse).lock)
        val t = text(g, d)
        assertTrue(t, "required skill list not received (fetch failed: HTTP 503); retrying on next call" in t)
        assertEquals(1, asked)
    }

    @Test fun onlySkillBootstrapStaysOpenWhileTheListIsMissing() {
        val g = closedGate()
        assertEquals("skills", (g.check(sA, "a11y_tree", tap) as McpActionGate.Decision.Refuse).lock)
        assertEquals("skills", (g.check(sA, "ai_recv", tap) as McpActionGate.Decision.Refuse).lock)
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "wkappbot_cli", cli("skill", "list")))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "wkappbot_cli", cli("skill", "read", "on-load")))
        g.setRequired(RequiredSkills("v-empty", emptyMap()))
        assertEquals("skills", (g.check(sA, "a11y_tree", tap) as McpActionGate.Decision.Refuse).lock)
    }

    @Test fun strictGateAllowsTheFirstNormalCallOnlyAfterEveryCurrentReadAndFullIntent() {
        val g = closedGate()
        g.setRequired(RequiredSkills("v7", mapOf("on-load" to h1, "wkappbot-rules" to h2)))
        val intent = "상태를-확인해줘.=상태를-확인해-줘.=앱봇의-업데이트-상태를-확인해-줘.=appbot-android-update-status"
        fun lock(session: String, verb: String) = (g.check(session, verb, tap) as McpActionGate.Decision.Refuse).lock
        // A second session cannot open a screen or a write via A's proofs.
        assertEquals("skills", lock(sB, "a11y_tree"))
        assertTrue(g.recordRead(sA, "on-load", h1, "v7"))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "wkappbot_cli", cli("skill", "search", intent)))
        assertTrue(g.recordSearch(sA, McpActionGate.skillSearchWords(listOf("skill", "search", intent))!!))
        assertEquals("skills", lock(sA, "a11y_tree"))
        assertEquals("skills", lock(sA, "a11y_tap"))
        assertTrue(g.recordRead(sA, "wkappbot-rules", h2, "v7"))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tree", tap))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tap", tap))
        assertEquals("skills", lock(sB, "a11y_tree"))
        assertEquals("skills", lock(sB, "a11y_tap"))
        assertEquals("no-session", (g.check(null, "a11y_tree", tap) as McpActionGate.Decision.Refuse).lock)
        g.setRequired(RequiredSkills("v8", mapOf("on-load" to h1, "wkappbot-rules" to h2)))
        assertEquals("skills", lock(sA, "a11y_tree"))
    }

    @Test fun gatewayReceiptBelongsToItsLiveSessionOwner() {
        val ids = McpSessionIds(clock = { now })
        val ownerA = "a".repeat(16)
        val ownerB = "b".repeat(16)
        val sid = ids.open(ownerA)
        val proof = JSONObject().put("session", sid)
        assertFalse(GateReceipts.ownsSession(ids, proof))
        assertFalse(GateReceipts.ownsSession(ids, proof.put("owner", ownerB)))
        assertTrue(GateReceipts.ownsSession(ids, proof.put("owner", ownerA)))
        now += McpSessionIds.TTL_MS
        assertFalse(GateReceipts.ownsSession(ids, proof))
    }

    @Test fun malformedIntentAndProjectedReadsDoNotCreateEvidence() {
        val g = closedGate()
        g.setRequired(RequiredSkills("v7", mapOf("on-load" to h1)))
        assertNull(McpActionGate.completeSkillRead(listOf("skill", "read", "on-load", "--keep", "intro")))
        assertEquals("on-load", McpActionGate.completeSkillRead(listOf("skill", "read", "on-load")))
        assertFalse(GateReceipts.apply(g, JSONObject("""{"type":"gate_receipt","session":"$sA","kind":"read","skill":"on-load"}""")))
        assertTrue(g.recordRead(sA, "on-load", h1, "v7"))
        g.check(sA, "wkappbot_cli", cli("skill", "search", "원문=교정=강화=appbot--status"))
        assertEquals("intent", (g.check(sA, "a11y_tree", tap) as McpActionGate.Decision.Refuse).lock)
    }

    @Test fun theDocumentedIfNewerReadCountsAndOnlyCatalogueVerbsAreGatewayVerbs() {
        assertNull(McpActionGate.completeSkillRead(listOf("skill", "read", "on-load", "--keep", "intro")))
        assertEquals("on-load", McpActionGate.completeSkillRead(listOf("skill", "read", "on-load")))
        assertEquals("on-load", McpActionGate.completeSkillRead(listOf("skill", "read", "on-load", "--if-newer")))
        assertEquals("on-load", McpActionGate.completeSkillRead(listOf("skill", "show", "on-load", "--if-newer")))
        assertNull(McpActionGate.completeSkillRead(listOf("skill", "read", "on-load", "--if-newer", "more")))
        assertTrue(McpActionGate.gatewayVerb(listOf("skill", "read", "on-load")))
        assertTrue(McpActionGate.gatewayVerb(listOf("reflex", "push", "branch")))
        assertFalse(McpActionGate.gatewayVerb(listOf("git", "read", "file", "{}")))
        assertFalse(McpActionGate.gatewayVerb(emptyList()))
    }

    @Test fun readsAndSearchesReceivedWhileTheListIsMissingCountTheMomentItArrives() {
        val g = closedGate()
        pastOnload(g, sA); pastOnload(g, sB)
        assertTrue(g.recordRead(sA, "on-load", h1, "v7")); assertTrue(g.recordSearch(sA, 3))
        val still = text(g, g.check(sA, "a11y_tap", tap))
        assertTrue(still, "not received" in still && "on-load" in still)            // names the read it already holds
        g.setRequired(RequiredSkills("v7", mapOf("on-load" to h1, "wkappbot-rules" to h2)))
        val partial = g.check(sA, "a11y_tap", tap) as McpActionGate.Decision.Refuse
        val t = text(g, partial)
        assertTrue(t, "wkappbot-rules" in t && "on-load" !in t.substringAfter("arrived for:"))   // only the still-missing id is named
        assertTrue(g.recordRead(sA, "wkappbot-rules", h2, "v7"))
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tap", tap))
        assertEquals("skills", (g.check(sB, "a11y_tap", tap) as McpActionGate.Decision.Refuse).lock) // the other session got nothing
    }

    @Test fun aKeptReadForAnotherVersionOrHashIsDroppedWhenTheListArrives() {
        val g = closedGate(); pastOnload(g, sA); g.recordSearch(sA, 3)
        g.recordRead(sA, "on-load", h2, "v7")                       // wrong hash
        g.setRequired(RequiredSkills("v7", mapOf("on-load" to h1)))
        assertEquals("skills", (g.check(sA, "a11y_tap", tap) as McpActionGate.Decision.Refuse).lock)
    }

    @Test fun aGateThatDoesNotRequireAListKeepsTheOldLocksOnly() {
        val g = McpActionGate { now }                                // the JVM host default / debug builds
        pastOnload(g, sA); g.recordSearch(sA, 3)
        assertSame(McpActionGate.Decision.Allow, g.check(sA, "a11y_tap", tap))
    }
    @Test fun bridgeAcknowledgesOnlyWhatTheCurrentSessionGateActuallyRecorded() {
        val g = closedGate()
        val ackId = "16a381d2-4d94-4736-aded-7494a2014c09"
        val frame = JSONObject().put("type", "gate_receipt").put("session", sA).put("kind", "read")
            .put("skill", "on-load").put("hash", h1).put("list_version", "v7").put("ack", ackId)
        fun status(owner: Boolean, refresh: Boolean = false): String {
            val delivery = GateReceipts.applyFromBridge(g, frame, owner)
            assertEquals(refresh, delivery.refreshCatalogue)
            val ack = delivery.ack!!
            assertEquals("gate_receipt_ack", ack.getString("type"))
            assertEquals(ackId, ack.getString("ack"))
            assertFalse(ack.has("session")); assertFalse(ack.has("owner"))
            return ack.getString("status")
        }
        assertEquals("phone_rejected", status(false))
        assertEquals("pending_catalog", status(true, refresh = true))
        g.setRequired(RequiredSkills("v7", mapOf("on-load" to h1)))
        assertEquals("recorded", status(true))
        frame.put("hash", h2)
        assertEquals("phone_rejected", status(true))
        frame.put("list_version", "v8")
        assertEquals("phone_rejected", status(false))
        assertEquals("phone_rejected", status(true, refresh = true))
        frame.put("ack", "malformed")
        assertNull(GateReceipts.applyFromBridge(g, frame, true).ack)
        assertEquals("skills", (g.check(sB, "a11y_tree", tap) as McpActionGate.Decision.Refuse).lock)
    }
}

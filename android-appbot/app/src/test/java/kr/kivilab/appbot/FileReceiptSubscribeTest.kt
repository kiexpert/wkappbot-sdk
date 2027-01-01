package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * #1796 follow-up: a fresh MCP session of an AI app whose own sealed session file (or the opt-in pairing receipt)
 * already holds the required skill reads passes the skills lock by that receipt. Such a session is NOT refused for the
 * subscribe call (#1796 follow-up review: `creditSubscribe` only frees sessions that were refused, so demanding the
 * subscribe call from a per-session-call app would lock it out for good) — but when it calls `ai_recv` itself the
 * subscribe call is credited (`subscribed`), so `NoticeFollow.follow(detect = true)` registers its wake target.
 * `onloadRead` stays the session's own read, the condition that still owes the subscribe call.
 */
class FileReceiptSubscribeTest {
    private var now = 1_000_000L
    private val hash = "a".repeat(64)

    /** The AI app's session file, one per app prefix (`chatgpt/old`, `chatgpt/new` are the same app). */
    private class AppReceipts : McpActionGate.Receipts {
        private val reads = HashMap<String, McpActionGate.Receipt>()
        private val searches = HashMap<String, Long>()
        private fun app(session: String) = session.substringBefore('/')
        override fun saveRead(session: String, id: String, hash: String, version: String, atMs: Long) {
            reads[app(session) + "|" + id] = McpActionGate.Receipt(version, hash, atMs)
        }
        override fun saveSearch(session: String, words: Int, atMs: Long) { searches[app(session)] = atMs }
        override fun read(session: String, id: String, now: Long) = reads[app(session) + "|" + id]
        override fun searchedAt(session: String, now: Long) = searches[app(session)]
    }

    private fun gate() = McpActionGate { now }.apply {
        listRequired = true
        receipts = AppReceipts()
        setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
    }
    private fun readOnLoad(c: McpActionGate, session: String, version: String = "v1") {
        assertTrue(c.recordRead(session, "on-load", hash, version))
        assertTrue(c.recordSearch(session, 4))
    }
    private fun lock(c: McpActionGate, session: String, tool: String, notices: Boolean = true) =
        (c.check(session, tool, JSONObject(), notices) as? McpActionGate.Decision.Refuse)?.lock

    @Test fun aFileReceiptSatisfiesTheSkillsLockAndItsFirstActionIsNotRefused() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        // The fresh session read nothing itself: its app's file receipt is all it has.
        assertFalse("a receipt is not this session's own read", g.onloadRead("chatgpt/new"))
        assertTrue("the file receipt satisfies the skills lock", g.readSatisfied("chatgpt/new"))
        assertNull("no subscribe refusal for a receipt-passed session", lock(g, "chatgpt/new", "a11y_tap"))
        assertNull("its next action passes too, without a subscribe call", lock(g, "chatgpt/new", "a11y_tap"))
        assertFalse(g.subscribed("chatgpt/new"))
        // Calling ai_recv itself is credited: the session is subscribed and actions still run.
        assertNull(lock(g, "chatgpt/new", "ai_recv"))
        assertTrue("ai_recv credits the receipt-passed session", g.subscribed("chatgpt/new"))
        assertNull(lock(g, "chatgpt/new", "a11y_tap"))
    }

    @Test fun aSessionWithItsOwnReadStillOwesTheSubscribeCall() {
        val g = gate()
        g.recordRead("own/session", "on-load", hash, "v1")
        g.recordSearch("own/session", 4)
        assertTrue(g.onloadRead("own/session"))
        assertEquals("subscribe", lock(g, "own/session", "a11y_tap"))
        assertNull(lock(g, "own/session", "ai_recv"))
        assertTrue(g.subscribed("own/session"))
        assertNull(lock(g, "own/session", "a11y_tap"))
    }

    @Test fun aFileReceiptForAnotherListVersionStillLocks() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        g.setRequired(RequiredSkills("v2", mapOf("on-load" to hash)))
        assertFalse("an old list version's receipt does not count", g.readSatisfied("chatgpt/new"))
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
        g.setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
        assertTrue(g.readSatisfied("chatgpt/new"))
        assertNull(lock(g, "chatgpt/new", "a11y_tap"))
    }

    @Test fun aFileReceiptThatIsATooOldDoesNotCountAfterADay() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        now += McpActionGate.PAIRING_TTL_MS
        assertFalse(g.readSatisfied("chatgpt/new"))
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
    }

    @Test fun aDifferentAppsFileDoesNotOpenTheLock() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        assertFalse(g.readSatisfied("claude/new"))
        assertEquals("skills", lock(g, "claude/new", "a11y_tap"))
    }

    @Test fun withNoFileReceiptsASessionStillLocksAndTheOldNoListRuleIsUnchanged() {
        val g = McpActionGate { now }.apply { listRequired = true; setRequired(RequiredSkills("v1", mapOf("on-load" to hash))) }
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
        assertFalse(g.subscribed("chatgpt/new"))
        val legacy = McpActionGate { now }
        assertFalse(legacy.onloadRead("s"))
        assertFalse(legacy.readSatisfied("s"))
        legacy.recordRead("s", "on-load", null, null)
        assertTrue(legacy.onloadRead("s"))
        assertTrue(legacy.readSatisfied("s"))
        legacy.listRequired = true
        assertFalse("an empty list still requires the list", legacy.onloadRead("s"))
        assertFalse(legacy.readSatisfied("s"))
    }
}

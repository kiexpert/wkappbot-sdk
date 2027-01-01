package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * #1796 follow-up: a fresh MCP session of an AI app whose own sealed session file already holds the required skill reads
 * passes the skills lock by that file receipt. It must still be asked for (and credited with) the phone-notices subscribe
 * call, and it must be able to make that call itself: otherwise the subscribe step was skipped, `markSubscribed` and
 * `NoticeFollow.follow(detect = true)` never ran, and the conversation never became a wake target for the bell nudge.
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

    @Test fun aFileReceiptSatisfiesTheSkillsLockAndStillOwesTheSubscribeCall() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        // The fresh session read nothing itself: its app's file receipt is all it has.
        assertTrue("the file receipt is accepted as the on-load read", g.onloadRead("chatgpt/new"))
        assertEquals("the fresh session owes the subscribe call", "subscribe", lock(g, "chatgpt/new", "a11y_tap"))
        // Calling ai_recv itself is allowed and counts as the subscribe call.
        assertNull(lock(g, "chatgpt/new", "ai_recv"))
        assertTrue("the ai_recv call credited the session", g.subscribed("chatgpt/new"))
        assertNull("after subscribing the action runs", lock(g, "chatgpt/new", "a11y_tap"))
        // A different app's file does not open the lock.
        assertFalse(g.onloadRead("claude/new"))
        assertEquals("skills", lock(g, "claude/new", "a11y_tap"))
    }

    @Test fun aFileReceiptForAnotherListVersionStillLocks() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        g.setRequired(RequiredSkills("v2", mapOf("on-load" to hash)))
        assertFalse("an old list version's receipt does not count", g.onloadRead("chatgpt/new"))
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
        g.setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
        assertTrue(g.onloadRead("chatgpt/new"))
        assertEquals("subscribe", lock(g, "chatgpt/new", "a11y_tap"))
    }

    @Test fun aFileReceiptThatIsATooOldDoesNotCountAfterADay() {
        val g = gate()
        readOnLoad(g, "chatgpt/old")
        now += McpActionGate.PAIRING_TTL_MS
        assertFalse(g.onloadRead("chatgpt/new"))
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
    }

    @Test fun withNoFileReceiptsASessionStillLocksAndTheOldNoListRuleIsUnchanged() {
        val g = McpActionGate { now }.apply { listRequired = true; setRequired(RequiredSkills("v1", mapOf("on-load" to hash))) }
        assertEquals("skills", lock(g, "chatgpt/new", "ai_recv"))
        assertFalse(g.subscribed("chatgpt/new"))
        val legacy = McpActionGate { now }
        assertFalse(legacy.onloadRead("s"))
        legacy.recordRead("s", "on-load", null, null)
        assertTrue(legacy.onloadRead("s"))
        legacy.listRequired = true
        assertFalse("an empty list still requires the list", legacy.onloadRead("s"))
    }
}

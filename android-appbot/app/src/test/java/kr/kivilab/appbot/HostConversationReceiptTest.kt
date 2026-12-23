package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A host that opens a new MCP session per call: reads carry over only for the same owner and host conversation, and only for a while. */
class HostConversationReceiptTest {
    private var now = 1_800_000_000_000L
    private val owner = "a".repeat(16)
    private val hash = "b".repeat(64)
    private val gate = McpActionGate({ now }).apply { listRequired = true; setRequired(list("v1", hash)) }
    private val conv = GateReceipts.conversationKey(owner, GateReceipts.conversationTag("conversation-A"))!!

    private fun list(version: String, h: String) = RequiredSkills(version, mapOf("on-load" to h))
    private fun lock(session: String?, conversation: String?) =
        (gate.check(session, "a11y_click", JSONObject(), conversation) as? McpActionGate.Decision.Refuse)?.lock
    private fun readAndSearch() {
        gate.recordSearch("1".repeat(32), 3, conv)
        gate.recordRead("2".repeat(32), "on-load", null, null, conv)
    }
    private val next = "3".repeat(32)

    @Test fun sameConversationPasses() { readAndSearch(); assertNull(lock(next, conv)) }
    @Test fun searchAloneDoesNotOpenTheSkillsLock() {
        gate.recordSearch("1".repeat(32), 3, conv); assertEquals("skills", lock(next, conv))
    }
    @Test fun readAloneDoesNotOpenTheIntentLock() {
        gate.recordRead("2".repeat(32), "on-load", null, null, conv); assertEquals("intent", lock(next, conv))
    }
    @Test fun otherConversationOwnerOrNoneIsRefused() {
        readAndSearch()
        val tag = GateReceipts.conversationTag("conversation-A")
        assertEquals("skills", lock(next, GateReceipts.conversationKey(owner, GateReceipts.conversationTag("conversation-B"))))
        assertEquals("skills", lock(next, GateReceipts.conversationKey("c".repeat(16), tag))) // another pairing, or a new token
        assertEquals("skills", lock(next, null))
        assertEquals("no-session", lock(null, conv))
    }
    @Test fun expiresAndUseDoesNotExtendIt() {
        readAndSearch()
        now += McpActionGate.CONVERSATION_TTL_MS - 1; assertNull(lock(next, conv))
        now += 1; assertEquals("skills", lock("4".repeat(32), conv))
    }
    @Test fun aNewListVersionMeansReadingAgain() {
        readAndSearch(); gate.setRequired(list("v2", "d".repeat(64)))
        assertEquals("skills", lock(next, conv))
    }
    @Test fun unusableConversationIdsAreIgnored() {
        for (raw in listOf<Any?>(null, "", "has space", "x".repeat(257), 7, JSONObject())) assertNull(GateReceipts.conversationTag(raw))
        assertNotNull(GateReceipts.conversationTag("x".repeat(256)))
        assertNull(GateReceipts.conversationKey("not-an-owner", GateReceipts.conversationTag("a")))
        assertNull(GateReceipts.conversationKey(owner, "raw-id"))
    }
    private fun gatewayRead(ids: McpSessionIds, session: String, oauthSession: Boolean = ids.isOAuth(owner, session)) =
        GateReceipts.apply(gate, JSONObject().put("type", "gate_receipt").put("kind", "read").put("session", session).put("owner", owner)
            .put("skill", "on-load").put("hash", hash).put("list_version", "v1")
            .put("conversation", GateReceipts.conversationTag("conversation-A")), oauthSession)

    @Test fun onlyOAuthSessionsAreMarkedForCarrying() {
        val ids = McpSessionIds({ now })
        val oauth = ids.open(owner, oauth = true)
        val named = ids.open(owner)
        val local = ids.open(owner, local = true)
        assertTrue(ids.isOAuth(owner, oauth))
        assertFalse(ids.isOAuth(owner, named))
        assertFalse(ids.isOAuth(owner, local))
        assertFalse(ids.isOAuth("c".repeat(16), oauth))
    }
    @Test fun aNamedOrLocalTokenReceiptCarriesNothing() {
        val ids = McpSessionIds({ now })
        assertTrue(gatewayRead(ids, ids.open(owner))) // the read still counts for its own session
        gate.recordSearch("1".repeat(32), 3, conv)
        assertEquals("skills", lock(next, conv))
    }
    @Test fun anOAuthReceiptCarries() {
        val ids = McpSessionIds({ now })
        assertTrue(gatewayRead(ids, ids.open(owner, oauth = true)))
        gate.recordSearch("1".repeat(32), 3, conv)
        assertNull(lock(next, conv))
    }

    @Test fun gatewayFrameWithoutAnOwnerCarriesNothing() {
        val frame = JSONObject().put("type", "gate_receipt").put("kind", "read").put("session", "2".repeat(32))
            .put("skill", "on-load").put("hash", hash).put("list_version", "v1").put("conversation", GateReceipts.conversationTag("conversation-A"))
        GateReceipts.apply(gate, frame, true)
        gate.recordSearch("1".repeat(32), 3, conv)
        assertEquals("skills", lock(next, conv))
    }
}

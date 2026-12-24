package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiNotificationSeatTest {
    private val pairing = AiPairing(AiPairing.newId(), "OAuth approved AI")
    private val other = AiPairing(AiPairing.newId(), "Other approved AI")
    private val raw = "a".repeat(32)
    private val foreign = "b".repeat(32)
    private val seat = LocalAiTools.journalId(raw)
    private val foreignSeat = LocalAiTools.journalId(foreign)
    private val core = AiNotificationCore(object : PairingResolver {
        override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? =
            when (token) { "approved" -> task(pairing); "other" -> task(other); else -> null }
    }, { "kr.kivilab.appbot" }, { null }, { _, _ -> })

    private fun call(tool: String, args: JSONObject = JSONObject(), token: String = "approved",
                     session: String = seat, noticeSession: String = raw) =
        core.call(token, null, tool, args, session, noticeSession)!!

    @Test fun freshApprovedPairingRegistersWithoutASeparatePoll() {
        core.rememberClient(seat, "Dot")
        core.registerSession("approved", null, raw)
        val peers = core.mailbox.peers()
        assertEquals(2, peers.size) // pairing directory entry plus exact session
        assertTrue(peers.any { it.name.startsWith("Dot (") })
        assertTrue(peers.none { it.listening })
    }

    @Test fun toolsOnlyResolverRefusesWithoutCreatingASeat() {
        core.registerSession("tools-only", null, raw)
        assertNull(core.inboxFor("tools-only", null, raw))
        val result = call("ai_recv", JSONObject().put("timeoutMs", 0), token = "tools-only")
        assertEquals("pairing_required", result.getString("error"))
        assertTrue(core.mailbox.peers().isEmpty())
    }

    @Test fun initializationPollingAndAutomaticInboxUseOneExactSessionSeat() {
        // Existing pairing already observed: isolates duplicate-seat regression.
        core.observe(pairing)
        core.rememberClient(seat, "Dot")
        core.registerSession("approved", null, raw)
        val before = core.mailbox.peers().single { it.id != pairing.id }
        assertFalse(before.listening)
        assertTrue(call("ai_recv", JSONObject().put("timeoutMs", 0)).getBoolean("ok"))
        val after = core.mailbox.peers().single { it.id != pairing.id }
        assertEquals(before.id, after.id)
        assertTrue(after.listening)
        val msg = core.mailbox.send(null, after.id, "direct", "one")
        assertTrue(msg.ok)
        val inbox = core.inboxFor("approved", null, raw)!!
        assertEquals(msg.id, inbox.getJSONObject(0).getString("messageId"))
        assertTrue(call("ai_ack", JSONObject().put("messageId", msg.id)).getBoolean("ok"))
        assertNull(core.inboxFor("approved", null, raw))
    }

    @Test fun directAndRawDeviceNoticesStayIsolatedAndCanBothBeAcked() {
        core.registerSession("approved", null, raw)
        call("ai_recv", JSONObject().put("timeoutMs", 0))
        core.registerSession("approved", null, foreign)
        core.registerSession("other", null, raw)
        val recipient = core.mailbox.peers().single { it.listening && it.id != pairing.id }
        val direct = core.mailbox.send(null, recipient.id, "direct", "two")
        val note = core.mailbox.notice(pairing.id, raw, "task_done", "notice")
        assertEquals(2, core.mailbox.pending(pairing.id, seat, raw))
        assertEquals(0, core.mailbox.pending(pairing.id, foreignSeat, foreign))
        assertEquals(0, core.mailbox.pending(other.id, seat, raw))
        assertNull(core.inboxFor("approved", null, foreign))
        assertNull(core.inboxFor("other", null, raw))
        val inbox = core.inboxFor("approved", null, raw)!!
        assertEquals(setOf(direct.id, note.id), (0 until inbox.length()).map { inbox.getJSONObject(it).getString("messageId") }.toSet())
        for (id in listOf(direct.id, note.id)) {
            val args = JSONObject().put("messageId", id)
            assertFalse(call("ai_ack", args, session = foreignSeat, noticeSession = foreign).getBoolean("ok"))
            assertFalse(call("ai_ack", args, token = "other").getBoolean("ok"))
            assertTrue(call("ai_ack", args).getBoolean("ok"))
        }
        assertNull(core.inboxFor("approved", null, raw))
        assertEquals(0, core.mailbox.pending(pairing.id, seat, raw))
    }
}

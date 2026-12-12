package kr.kivilab.appbot.bell

import org.junit.Assert.*
import org.junit.Test

class WkSigBellInboxTest {
    private val key = ByteArray(32) { it.toByte() }
    private val plain = """{"title":"검증","text":"fixture"}"""
    private val envelope = WkSigBellEnvelope.seal(key, "phone", "claude", "task.completed", plain)
    private val frame = BellInboxFrame("event-1", "claude", "task.completed", envelope)

    @Test fun receiptOnlyAfterVerifiedDecryptionAndDurableAcceptance() {
        val sequence = mutableListOf<String>()
        val t = WkSigBellClient {
            assertEquals("/v1/events/event-1/ack", it.path)
            sequence += "ack"
            BellReply(200, """{"eventId":"event-1","state":"acked"}""")
        }
        val inbox = WkSigBellInbox("phone", t) { if (it == "630dcd2966c43366") key else null }
        val got = inbox.acceptFromInbox(frame) { authenticated ->
            assertEquals("event-1", authenticated.eventId)
            assertEquals(envelope, authenticated.envelope)
            assertNotEquals(plain, authenticated.envelope)
            sequence += "persist"
            true
        }
        assertEquals("acked", got.result)
        assertEquals(listOf("persist", "ack"), sequence)
    }

    @Test fun wrongRecipientMissingKeyAndFailedPersistenceNeverSendAck() {
        val t = WkSigBellClient { error("unexpected network call") }
        assertEquals("invalid_envelope", WkSigBellInbox("other", t) { key }.acceptFromInbox(frame) { _ ->
            error("invalid plaintext must not be handed to sink")
        }.result)
        assertEquals("key_not_approved", WkSigBellInbox("phone", t) { null }.acceptFromInbox(frame) { _ ->
            error("unknown key")
        }.result)
        assertEquals("not_persisted", WkSigBellInbox("phone", t) { key }.acceptFromInbox(frame) { _ -> false }.result)
    }

    @Test fun transientAckKeepsOriginalIdForSafeReplay() {
        val receipts = mutableListOf<String>()
        val t = WkSigBellClient {
            receipts += it.path
            BellReply(if (receipts.size == 1) 429 else 200, """{"eventId":"event-1","state":"acked"}""")
        }
        val inbox = WkSigBellInbox("phone", t) { key }
        val stored = mutableSetOf<String>()
        val sink = { accepted: BellInboxFrame -> stored.add(accepted.eventId); true }
        assertEquals("receipt_pending", inbox.acceptFromInbox(frame, sink).result)
        assertEquals("acked", inbox.acceptFromInbox(frame, sink).result)
        assertEquals(setOf("event-1"), stored)
        assertEquals(listOf("/v1/events/event-1/ack", "/v1/events/event-1/ack"), receipts)
    }

    @Test fun authenticatedMalformedJsonNeverReachesSinkAndMismatchedAckIsPending() {
        val malformed = WkSigBellEnvelope.seal(key, "phone", "claude", "task.completed", """{"title":1}""")
        val wrong = BellInboxFrame("event-2", "claude", "task.completed", malformed)
        var count = 0
        val c = WkSigBellClient { count++; BellReply(200, """{"eventId":"wrong","state":"acked"}""") }
        val i = WkSigBellInbox("phone", c) { key }
        assertEquals("invalid_message", i.acceptFromInbox(wrong) { _ -> error("invalid message") }.result)
        assertEquals(0, count)
        assertEquals("receipt_pending", i.acceptFromInbox(frame) { _ -> true }.result)
        assertEquals(1, count)
    }
}

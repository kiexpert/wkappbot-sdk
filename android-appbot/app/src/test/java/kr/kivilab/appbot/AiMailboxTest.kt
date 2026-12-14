package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors

class AiMailboxTest {
    private var now = 0L
    private val box = AiMailbox { now }

    private fun peer(token: String, label: String = token): String {
        box.seen(token, label)
        return box.peers().last { it.name == label }.id
    }

    @Test fun ownerSendsAndOnlyRecipientCanAcknowledgeFetchedMessage() {
        val to = peer("alice")
        peer("bob")
        assertEquals("receiver_unavailable", box.send(null, to, "안녕하세요", "key").state)
        assertTrue(box.receive("alice").isEmpty())
        val sent = box.send(null, to, "안녕하세요", "key")
        val id = sent.id!!
        assertEquals("queued", sent.state)
        assertEquals(1, box.pending("alice"))
        assertEquals(0, box.pending("bob"))
        assertTrue(box.receive("bob").isEmpty())
        assertEquals("not_found", box.ack("bob", id).state)
        assertEquals("not_found", box.ack("alice", id).state)
        assertEquals("안녕하세요", box.receive("alice").single().text)
        assertEquals(id, box.receive("alice").single().id)
        assertEquals("queued", box.status(null, id).state)
        assertEquals("not_found", box.status("alice", id).state)
        assertEquals("delivered", box.ack("alice", id).state)
        assertEquals("delivered", box.ack("alice", id).state)
        assertEquals("delivered", box.status(null, id).state)
        assertEquals(0, box.pending("alice"))
    }

    @Test fun namedSenderRetriesOnceAndNeverReroutes() {
        val to = peer("alice")
        val other = peer("bob")
        peer("sender", "Claude")
        box.receive("alice")
        box.receive("bob")
        val first = box.send("sender", to, "one", "retry")
        assertEquals(first, box.send("sender", to, "one", "retry"))
        assertEquals("request_id_reused", box.send("sender", other, "one", "retry").state)
        assertEquals("request_id_reused", box.send("sender", to, "different", "retry").state)
        assertEquals("Claude", box.receive("alice").single().from)
        assertTrue(box.receive("bob").isEmpty())
        assertEquals("not_found", box.status(null, first.id!!).state)
    }

    @Test fun expiresLeasesAndMessagesAndRequiresReauthenticationOnRevocation() {
        val before = peer("alice")
        box.receive("alice")
        val id = box.send(null, before, "old", "key").id!!
        now += AiMailbox.LEASE_MS
        assertFalse(box.peers().single().listening)
        assertEquals("receiver_unavailable", box.send(null, before, "new", "next").state)
        now += AiMailbox.RETAIN_MS
        assertEquals("not_found", box.status(null, id).state)
        assertTrue(box.receive("alice").isEmpty())
        box.revoke("alice")
        assertEquals("unknown_recipient", box.send(null, before, "new", "next").state)
        assertNotEquals(before, peer("alice"))
    }

    @Test fun duplicateLabelsAndRevocationDoNotCrossDeliver() {
        val first = peer("alice", "AI")
        box.seen("bob", "AI")
        val second = box.peers().single { it.id != first }.id
        box.receive("alice")
        box.receive("bob")
        val id = box.send("alice", second, "private", "key").id!!
        box.revoke("alice")
        assertEquals("not_found", box.ack("bob", id).state)
        assertTrue(box.receive("bob").isEmpty())
        assertEquals("unknown_recipient", box.send(null, first, "new", "key").state)
        assertEquals("queued", box.send(null, second, "new", "key").state)
    }

    @Test fun validatesTextAndResistsConcurrentDuplicateSends() {
        val to = peer("alice")
        box.receive("alice")
        for (invalid in listOf("", "  ", "x".repeat(1001), "a\u0000b"))
            assertEquals("invalid_message", box.send(null, to, invalid, "key").state)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val ids = (1..24).map {
                pool.submit<String?> { box.send(null, to, "same", "key").id }
            }.map { it.get() }.toSet()
            assertEquals(1, ids.size)
            assertEquals(1, box.pending("alice"))
        } finally { pool.shutdownNow() }
        repeat(15) { assertTrue(box.send(null, to, "more", "other$it").ok) }
        assertEquals("mailbox_full", box.send(null, to, "overflow", "full").state)
    }

    @Test fun browserReturnCanWaitForExactSessionWithoutExposingItToSharedPairingPeers() {
        peer("alice"); peer("bob")
        val id = box.controlReturned("alice", "opener", 4).id!!
        assertEquals(0, box.pending("alice"))
        assertEquals(0, box.pending("alice", "other-session"))
        assertTrue(box.receive("alice").isEmpty())
        assertTrue(box.receive("alice", "other-session").isEmpty())
        assertTrue(box.receive("bob", "opener").isEmpty())
        assertEquals(1, box.pending("alice", "opener"))
        assertEquals(4, box.receive("alice", "opener").single().tabSlot)
        assertEquals("not_found", box.ack("alice", id, "other-session").state)
        assertEquals("delivered", box.ack("alice", id, "opener").state)
        assertTrue(box.receive("alice", "opener").isEmpty())
    }

    @Test fun registeredPairingIsListedBeforeItCallsAndAfterItGoesQuiet() {
        val dot = AiPairing(AiPairing.newId(), "Dot")
        val duet = AiPairing(AiPairing.newId(), "Default")
        box.sync(listOf(duet, dot))
        assertEquals(listOf("Default", "Dot"), box.peers().map { it.name })
        assertFalse(box.peers().single { it.id == dot.id }.listening)
        now += 60 * 60_000L // an hour without a single call
        box.sync(listOf(duet, dot))
        assertEquals(dot.id, box.peers().single { it.name == "Dot" }.id)
        // Listed is not ready: no lease, nothing is queued.
        assertEquals("receiver_unavailable", box.send(duet.id, dot.id, "ping", "r1").state)
        assertEquals(0, box.pending(dot.id))
        box.seen(dot.id, dot.name, dot.id)
        assertTrue(box.receive(dot.id).isEmpty())
        assertTrue(box.peers().single { it.id == dot.id }.listening)
        val sent = box.send(duet.id, dot.id, "ping", "r1")
        assertEquals("queued", sent.state)
        assertEquals("Default", box.receive(dot.id).single().from)
        assertEquals("delivered", box.ack(dot.id, sent.id!!).state)
        assertEquals("delivered", box.status(duet.id, sent.id!!).state)
    }

    @Test fun registeredPairingSurvivesARestartWithTheSameAddress() {
        val dot = AiPairing(AiPairing.newId(), "Dot")
        box.sync(listOf(dot))
        val restarted = AiMailbox { now }
        restarted.sync(listOf(dot))
        assertEquals(listOf(dot.id), restarted.peers().map { it.id })
    }

    @Test fun syncKeepsLeaseAndQueueAndDropsUnregisteredPairings() {
        val dot = AiPairing(AiPairing.newId(), "Dot")
        val gone = AiPairing(AiPairing.newId(), "Removed AI")
        box.sync(listOf(dot, gone))
        box.seen(dot.id, dot.name, dot.id)
        box.receive(dot.id)
        val id = box.send(null, dot.id, "keep", "k").id!!
        box.sync(listOf(AiPairing(dot.id, "Dot dev"), gone))
        assertTrue(box.peers().single { it.id == dot.id }.listening)
        assertEquals("Dot dev", box.peers().single { it.id == dot.id }.name)
        assertEquals(1, box.pending(dot.id))
        box.sync(listOf(dot))
        assertEquals(listOf(dot.id), box.peers().map { it.id })
        assertEquals("queued", box.status(null, id).state)
    }
}

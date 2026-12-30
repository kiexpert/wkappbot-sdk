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

    @Test fun aLongSectorAnswerArrivesInNumberedPartsWithNothingLost() {
        peer("alice")
        val answer = "가".repeat(998) + "😀" + "x".repeat(2500)
        box.notice("alice", null, "sector_answer", answer)
        val parts = box.receive("alice").map { it.text }
        assertEquals(4, parts.size)
        assertTrue(parts.all { it.length <= AiMailbox.MAX_TEXT })
        assertEquals("[1/4] ", parts[0].take(6))
        assertFalse(Character.isHighSurrogate(parts[0].last()))
        assertEquals(answer, parts.joinToString("") { it.substringAfter("] ") })
        box.notice("alice", null, "sector_answer", "y".repeat(100_000))
        val last = box.receive("alice").last().text
        assertTrue(last, last.startsWith("[16/16] ") && "more characters were cut" in last && last.length <= AiMailbox.MAX_TEXT)
    }

    @Test fun ownerSendsAndOnlyRecipientCanAcknowledgeFetchedMessage() {
        val to = peer("alice")
        peer("bob")
        assertFalse(box.peers().first { it.id == to }.listening)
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
        assertEquals("queued", box.send(null, before, "new", "next").state)
        now += AiMailbox.RETAIN_MS
        assertEquals("expired", box.status(null, id).state)
        assertFalse(box.status(null, id).ok)
        assertEquals("not_found", box.status("alice", id).state) // only the sender learns that it existed
        assertEquals("not_found", box.status(null, "never-sent").state)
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

    @Test fun subscribersSharingOneTokenAreSeparatelyAddressable() {
        val shared = peer("default", "기본")
        // A session-bearing client subscribes; a stateless client on the same token receives too.
        assertTrue(box.receive("default", "s1", "기본 · claude-code").isEmpty())
        assertTrue(box.receive("default").isEmpty())
        val sub = box.peers().single { it.id != shared }
        assertTrue(sub.name.startsWith("기본 · claude-code ("))
        assertTrue(sub.listening)
        assertTrue(box.peers().single { it.id == shared }.listening)

        // Stateless -> subscriber: only that session fetches it, never the sender or another session.
        val toSub = box.send("default", sub.id, "for s1", "k1").id!!
        assertTrue(box.receive("default").isEmpty())
        assertTrue(box.receive("default", "s2", "other").isEmpty())
        assertEquals("not_found", box.ack("default", toSub).state)
        val got = box.receive("default", "s1").single()
        assertEquals("for s1", got.text)
        assertEquals("기본", got.from)
        assertEquals("delivered", box.ack("default", toSub, "s1").state)
        assertEquals("delivered", box.status("default", toSub).state)

        // Subscriber -> shared seat: the sender never gets its own note back, the stateless client does.
        val toShared = box.send("default", shared, "for stateless", "k2", "s1").id!!
        assertTrue(box.receive("default", "s1").isEmpty())
        val back = box.receive("default").single()
        assertEquals("for stateless", back.text)
        assertEquals(sub.name, back.from)
        assertEquals("delivered", box.ack("default", toShared).state)
    }

    @Test fun subscriptionSeatsKeepTheirAddressAndExpire() {
        peer("default", "기본")
        box.receive("default", "s1", "기본 · a")
        val first = box.peers().single { it.name.startsWith("기본 · a") }.id
        box.receive("default", "s1", "기본 · a")
        assertEquals(first, box.peers().single { it.name.startsWith("기본 · a") }.id)
        now += AiMailbox.LEASE_MS
        assertFalse(box.peers().single { it.id == first }.listening)
        now += AiMailbox.RETAIN_MS
        box.seen("default", "기본")
        assertEquals("unknown_recipient", box.send(null, first, "late", "k").state)
        box.revoke("default")
        assertTrue(box.peers().isEmpty())
    }

    @Test fun longPollReturnsAsSoonAsAMessageArrives() {
        val live = AiMailbox()
        live.seen("a", "A")
        live.seen("b", "B")
        val to = live.peers().single { it.name == "B" }.id
        val started = System.nanoTime()
        Thread { Thread.sleep(200); live.send("a", to, "wake", "k") }.start()
        val notes = live.receive("b", waitMs = 10_000)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("wake", notes.single().text)
        assertTrue("returned after ${elapsedMs}ms", elapsedMs in 150..3_000)
        assertEquals("delivered", live.ack("b", notes.single().id).state)

        val quiet = System.nanoTime()
        assertTrue(live.receive("b", waitMs = 300).isEmpty())
        assertTrue((System.nanoTime() - quiet) / 1_000_000 >= 250)
        assertTrue(live.receive("missing", waitMs = 5_000).isEmpty())
    }

    @Test fun aWakeThatLandsBetweenFetchAndWaitIsNotMissed() {
        // The clock sends a message at the exact moment after fetch() released the lock and before wait() starts.
        var calls = 0
        var armAt = -1
        var sent = false
        var to = ""
        var live: AiMailbox? = null
        val timed = AiMailbox {
            calls++
            if (armAt >= 0 && calls == armAt + 3 && !sent) { sent = true; live!!.send("a", to, "wake", "k") }
            0L
        }
        live = timed
        timed.seen("a", "A"); timed.seen("b", "B")
        to = timed.peers().single { it.name == "B" }.id
        armAt = calls
        val started = System.nanoTime()
        val notes = timed.receive("b", waitMs = 10_000)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("wake", notes.single().text)
        assertTrue("returned after ${elapsedMs}ms: the wake landed between fetch and wait and was slept over", elapsedMs < 500)
    }

    @Test fun pendingCountsNoticesForTheRawSessionWhenAsked() {
        box.seen("p1", "Pair", "p1")
        box.notice("p1", "S", "task_done", "done")
        assertEquals(0, box.pending("p1", "local-S"))
        assertEquals(1, box.pending("p1", "local-S", "S"))
    }

    @Test fun headerlessNamedCallerGetsItsOwnSeatOnTheSameToken() {
        val plain = peer("default")
        val duet = AiNotificationTools.seatOf(null, "Duet")
        assertEquals("name:Duet", duet)
        assertEquals("local-x", AiNotificationTools.seatOf("local-x", "Duet"))
        assertNull(AiNotificationTools.seatOf(null, null))
        box.receive("default")
        box.receive("default", duet, "default · Duet")
        val named = box.peers().single { it.name.startsWith("default · Duet (") }
        assertTrue(named.listening)
        assertNotEquals(plain, named.id)
        // A message to the named seat reaches it alone, and only that seat can acknowledge it.
        val id = box.send("default", named.id, "hi", "r1").id!!
        assertTrue(box.receive("default").isEmpty())
        assertEquals("not_found", box.ack("default", id).state)
        assertEquals("hi", box.receive("default", duet).single().text)
        assertEquals("delivered", box.ack("default", id, duet).state)
        // Its sends carry its name and skip itself, while the plain seat receives them.
        box.send("default", plain, "back", "r2", duet)
        assertEquals(named.name, box.receive("default").single().from)
        assertTrue(box.receive("default", duet).isEmpty())
    }

    @Test fun aRegisteredSessionThatNeverCalledReceiveGetsItsMessageOnTheNextToolResult() {
        box.seen("cred", "Claude")
        box.register("cred", "sess-chatgpt", "ChatGPT")
        val addr = box.peers().first { it.name.startsWith("ChatGPT") }
        assertFalse("registered, not subscribed", addr.listening)
        assertEquals("queued", box.send(null, addr.id, "hello dot", "k1").state)
        val got = box.collect("cred", "sess-chatgpt").single()
        assertEquals("hello dot", got.text)
        assertEquals("another session of the same credential sees nothing", 0, box.collect("cred", "sess-other").size)
        assertEquals(1, box.fetchedCount); assertEquals(0, box.ackedCount)
        assertEquals("delivered", box.ack("cred", got.id, "sess-chatgpt").state)
        assertEquals(1, box.ackedCount)
        assertTrue("acked messages are not handed over again", box.collect("cred", "sess-chatgpt").isEmpty())
    }

    @Test fun registerNeverCreatesAPairingSeat() {
        box.register("unpaired", "s", "x")
        assertTrue(box.peers().isEmpty()); assertTrue(box.collect("unpaired", "s").isEmpty())
    }

    @Test fun aReceivedMessageCarriesTheAddressToAnswer() {
        val box = AiMailbox { 0L }
        box.seen("a", "A", "addr-a"); box.seen("b", "B", "addr-b")
        assertTrue(box.send("a", "addr-b", "ping", "k1").ok)
        val got = box.receive("b").single()
        assertEquals("addr-a", got.fromId)
        assertTrue(box.send("b", got.fromId!!, "pong", "k2").ok)
        assertEquals("pong", box.receive("a").single().text)
        // a sender on a session seat is answered on that seat, not on the shared pairing
        box.receive("a", "s1", "Dot")
        assertTrue(box.send("a", "addr-b", "from s1", "k3", senderSession = "s1").ok)
        val seat = box.receive("b").last().fromId!!
        assertTrue(seat != "addr-a" && box.peers().any { it.id == seat })
        assertTrue(box.send("b", seat, "to s1", "k4").ok)
        assertEquals("to s1", box.receive("a", "s1").last().text)
        assertTrue("the shared pairing does not see it", box.receive("a").none { it.text == "to s1" })
        // the device owner has no address
        assertTrue(box.send(null, "addr-b", "owner", "k5").ok)
        assertEquals(null, box.receive("b").last().fromId)
    }
}

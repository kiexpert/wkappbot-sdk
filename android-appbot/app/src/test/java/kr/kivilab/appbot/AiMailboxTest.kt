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
        // Listed but not listening: like email, the message waits for the quiet AI's next receive.
        box.seen(duet.id, duet.name, duet.id)
        val sent = box.send(duet.id, dot.id, "ping", "r1")
        assertEquals("queued", sent.state)
        assertEquals(1, box.pending(dot.id))
        box.seen(dot.id, dot.name, dot.id)
        assertEquals("Default", box.receive(dot.id).single().from)
        assertTrue(box.peers().single { it.id == dot.id }.listening)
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

    @Test fun receivedMessageCarriesTheSenderAddressSoTheReceiverCanReply() {
        val alice = peer("alice")
        val claude = peer("claude", "Claude")
        box.receive("alice")
        box.receive("claude")
        box.send(null, alice, "from the owner", "o1")
        val fromOwner = box.receive("alice").single()
        assertNull(fromOwner.fromId)
        box.ack("alice", fromOwner.id)
        box.send("claude", alice, "ping", "p1")
        val got = box.receive("alice").single()
        assertEquals(claude, got.fromId)
        assertEquals("queued", box.send("alice", got.fromId!!, "pong", "p2").state)
        val reply = box.receive("claude").single()
        assertEquals("pong", reply.text)
        assertEquals(alice, reply.fromId)
    }

    @Test fun recipientListMarksOnlyTheCallersOwnEntry() {
        val first = peer("first", "Claude")
        box.seen("second", "Claude")
        assertEquals(listOf(first), box.peers("first").filter { it.self }.map { it.id })
        assertEquals(1, box.peers("second").count { it.self })
        assertNotEquals(first, box.peers("second").single { it.self }.id)
        assertTrue(box.peers().none { it.self })
    }

    @Test fun aMessageKeepsItsFinalStateAfterRetentionInsteadOfVanishing() {
        val to = peer("alice")
        peer("sender")
        box.receive("alice")
        val acked = box.send("sender", to, "one", "a").id!!
        val missed = box.send("sender", to, "two", "b").id!!
        box.receive("alice")
        box.ack("alice", acked)
        now += AiMailbox.RETAIN_MS
        assertEquals("delivered", box.status("sender", acked).state)
        assertEquals("expired", box.status("sender", missed).state)
        assertEquals("expired", box.ack("alice", missed).state)
        assertEquals("not_found", box.status("alice", missed).state) // only the sender learns the state
        assertEquals("not_found", box.ack("sender", missed).state) // only the receiver can acknowledge
        box.revoke("sender")
        assertEquals("not_found", box.ack("alice", missed).state)
    }

    @Test fun finishedMessageRecordsStayBounded() {
        val to = peer("alice")
        peer("sender")
        val ids = (1..600).map {
            box.receive("alice")
            box.send("sender", to, "n$it", "k$it").id!!.also { now += AiMailbox.RETAIN_MS }
        }
        box.receive("alice")
        assertEquals("not_found", box.status("sender", ids.first()).state)
        assertEquals("expired", box.status("sender", ids.last()).state)
    }

    @Test fun aBadRequestIdIsNamedAsSuchAndMatchesTheAdvertisedPattern() {
        val to = peer("alice")
        box.receive("alice")
        val schema = Regex(AiMailbox.REQUEST_ID_PATTERN)
        for (bad in listOf("a.b", "a:b", "한글", "x".repeat(65))) {
            assertEquals(bad, "invalid_request_id", box.send(null, to, "fine", bad).state)
            assertFalse(schema.containsMatchIn(bad))
        }
        for (good in listOf("a-b_C9", java.util.UUID.randomUUID().toString())) {
            assertTrue(schema.containsMatchIn(good))
            assertTrue(box.send(null, to, "fine $good", good).ok)
        }
    }

    @Test fun textLimitCountsCharactersTheWayTheToolSchemaDoes() {
        val to = peer("alice")
        box.receive("alice")
        val emoji = "\uD83D\uDE00"
        assertEquals("queued", box.send(null, to, emoji.repeat(AiMailbox.MAX_TEXT), "e1").state)
        assertEquals("invalid_message", box.send(null, to, emoji.repeat(AiMailbox.MAX_TEXT + 1), "e2").state)
        assertEquals("queued", box.send(null, to, "가".repeat(AiMailbox.MAX_TEXT), "e3").state)
    }

    @Test fun concurrentCallsFromEveryEntryPointNeitherDeadlockNorBreakTheBounds() {
        val clock = java.util.concurrent.atomic.AtomicLong()
        val shared = AiMailbox { clock.get() }
        val names = (0 until 4).map { AiPairing(AiPairing.newId(), "AI $it") }
        names.forEach { shared.seen(it.id, it.name, it.id) }
        val pool = Executors.newFixedThreadPool(8)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(8) { worker ->
            pool.submit {
                val rnd = java.util.Random(worker.toLong())
                repeat(3000) { step ->
                    try {
                        val me = names[rnd.nextInt(names.size)].id
                        val to = names[rnd.nextInt(names.size)].id
                        when (rnd.nextInt(8)) {
                            0 -> shared.sync(names.shuffled(rnd).take(1 + rnd.nextInt(names.size)))
                            1 -> listOf(null, "duet", "spokesman")[rnd.nextInt(3)].let { sub ->
                                val session = "w$worker".takeIf { rnd.nextBoolean() }
                                shared.inbox(me, session, sub).notes.forEach {
                                    if (rnd.nextBoolean()) shared.ack(me, it.id, session, sub) }
                            }
                            2 -> shared.send(me, to, "w$worker s$step", "w${worker}s$step",
                                listOf(null, "duet")[rnd.nextInt(2)])
                            3 -> shared.send(null, to, "owner $step", "o${worker}s$step")
                            4 -> shared.peers(me).let { list -> check(list.count { it.self } <= 1) }
                            5 -> shared.status(me, java.util.UUID.randomUUID().toString())
                            6 -> clock.addAndGet(rnd.nextInt(30_000).toLong())
                            else -> shared.pending(me)
                        }
                    } catch (t: Throwable) { failures.add(t) }
                }
            }
        }
        pool.shutdown()
        assertTrue("deadlock or stall", pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(failures.joinToString { it.toString() }, failures.isEmpty())
        names.forEach { assertTrue(shared.pending(it.id) <= 32) } // 16 for the pairing, 16 addressed to "duet"
    }

    @Test fun aiSharingOnePairingEachGetAndAcknowledgeTheirOwnCopy() {
        val shared = peer("shared", "Default")
        peer("dot", "Dot")
        box.receive("shared", subscriber = "duet")
        box.receive("shared", subscriber = "spokesman")
        val id = box.send("dot", shared, "ping", "p1").id!!
        assertEquals(listOf(id), box.receive("shared", subscriber = "duet").map { it.id })
        assertEquals("not_found", box.ack("shared", id, subscriber = "spokesman").state) // not fetched by it yet
        assertEquals("delivered", box.ack("shared", id, subscriber = "duet").state)
        assertEquals("delivered", box.status("dot", id).state)
        assertTrue(box.receive("shared", subscriber = "duet").isEmpty())
        // The first ack no longer hides the message from the other AI on the same credential.
        assertEquals(listOf(id), box.receive("shared", subscriber = "spokesman").map { it.id })
        assertEquals("delivered", box.ack("shared", id, subscriber = "spokesman").state)
        assertTrue(box.receive("shared", subscriber = "spokesman").isEmpty())
        assertTrue(box.receive("shared").isEmpty()) // an unnamed reader keeps the old meaning: anyone's ack
    }

    @Test fun aNewSubscriberIsNotFloodedWithMessagesOthersAlreadyHandled() {
        val shared = peer("shared")
        peer("dot")
        box.receive("shared")
        val handled = box.send("dot", shared, "old", "o1").id!!
        val waiting = box.send("dot", shared, "unread", "o2").id!!
        box.receive("shared")
        box.ack("shared", handled)
        now += 1
        assertEquals(listOf(waiting), box.receive("shared", subscriber = "late").map { it.id })
        val fresh = box.send("dot", shared, "new", "o3").id!!
        box.ack("shared", fresh.also { box.receive("shared") })
        assertEquals(listOf(waiting, fresh), box.receive("shared", subscriber = "late").map { it.id })
    }

    @Test fun subscribersPerPairingStayBoundedAndOnlyIdleNamesAreDropped() {
        val shared = peer("shared")
        peer("dot")
        repeat(8) { now += 1; box.receive("shared", subscriber = "ai$it") }
        // All eight are inside their lease: a ninth name is refused, nobody is silently pushed out.
        val full = box.inbox("shared", subscriber = "ninth")
        assertEquals("too_many_subscribers", full.error)
        assertTrue(full.retryAfterSeconds in 1..45)
        now += AiMailbox.LEASE_MS
        box.receive("shared", subscriber = "ai7")
        now += 1
        assertNull(box.inbox("shared", subscriber = "ninth").error) // the quietest idle name made room
        assertEquals(8, box.peers().single { it.id == shared }.subscribers.size)
        assertFalse(box.peers().single { it.id == shared }.subscribers.any { it.name == "ai0" })
    }

    @Test fun aNameInUseByAnotherSessionIsRefusedUntilItsHolderGoesQuiet() {
        val shared = peer("shared")
        peer("dot")
        val id = box.send("dot", shared, "hi", "c1").id!!
        assertEquals(listOf(id), box.inbox("shared", "duet-session", "duet").notes.map { it.id })
        now += 10_000
        val clash = box.inbox("shared", "other-session", "duet")
        assertEquals("subscriber_in_use", clash.error)
        assertEquals(35, clash.retryAfterSeconds)
        assertTrue(clash.notes.isEmpty())
        assertEquals("subscriber_in_use", box.ack("shared", id, "other-session", "duet").state)
        assertEquals("subscriber_in_use", box.inbox("shared", null, "duet").error) // no session can't take it either
        // The holder itself carries on, and a different name on the same pairing is free.
        assertNull(box.inbox("shared", "duet-session", "duet").error)
        assertNull(box.inbox("shared", "other-session", "spokesman").error)
        assertEquals("delivered", box.ack("shared", id, "duet-session", "duet").state)
        // After one quiet lease the name can move, e.g. when the same AI reconnects with a new session.
        now += AiMailbox.LEASE_MS
        assertNull(box.inbox("shared", "new-session", "duet").error)
        assertEquals("subscriber_in_use", box.inbox("shared", "duet-session", "duet").error)
    }

    @Test fun aSenderCanAddressOneSubscriberOfASharedPairing() {
        val shared = peer("shared", "Default")
        peer("dot", "Dot")
        box.receive("shared", "s1", "duet")
        box.receive("shared", "s2", "spokesman")
        assertEquals(listOf("duet", "spokesman"), box.peers().single { it.id == shared }.subscribers.map { it.name })
        assertTrue(box.peers().single { it.id == shared }.subscribers.all { it.listening })
        assertEquals("unknown_subscriber", box.send("dot", shared, "typo", "t0", "duett").state)
        val id = box.send("dot", shared, "only you", "t1", "duet").id!!
        assertEquals("request_id_reused", box.send("dot", shared, "only you", "t1", "spokesman").state)
        assertEquals("queued", box.send("dot", shared, "only you", "t1", "duet").state) // exact retry
        assertTrue(box.receive("shared", "s2", "spokesman").isEmpty())
        assertTrue(box.receive("shared").isEmpty()) // an unnamed reader does not see it either
        assertEquals("not_found", box.ack("shared", id).state)
        assertEquals(listOf(id), box.receive("shared", "s1", "duet").map { it.id })
        assertEquals("delivered", box.ack("shared", id, "s1", "duet").state)
        assertEquals("delivered", box.status("dot", id).state)
        now += AiMailbox.LEASE_MS
        assertFalse(box.peers().single { it.id == shared }.subscribers.single { it.name == "duet" }.listening)
    }

    @Test fun mailToASubscriberThatWentAwayNeverBlocksTheRestOfThePairing() {
        val shared = peer("shared")
        peer("dot")
        box.receive("shared", "s1", "gone")
        val addressed = (1..16).map { box.send("dot", shared, "for gone $it", "g$it", "gone").id!! }
        assertEquals("mailbox_full", box.send("dot", shared, "one more", "g17", "gone").state)
        // The pairing's own queue is untouched by the stuck addressed mail.
        assertEquals("queued", box.send("dot", shared, "for everyone", "all1").state)
        assertEquals("queued", box.controlReturned("shared", "s1", 1).state)
        // When the name is dropped to make room, its unread mail reads expired instead of waiting a day.
        repeat(8) { now += 1; box.receive("shared", "x$it", "ai$it") }
        now += AiMailbox.LEASE_MS
        repeat(7) { box.receive("shared", "x$it", "ai$it") }
        assertNull(box.inbox("shared", "x8", "newcomer").error)
        assertFalse(box.peers().single { it.id == shared }.subscribers.any { it.name == "gone" })
        addressed.forEach { assertEquals("expired", box.status("dot", it).state) }
        assertEquals("queued", box.send("dot", shared, "after", "g18", "ai0").state)
    }

    @Test fun anExactRetryAfterAMessageLeftTheMailboxReturnsTheOriginalNotANewCopy() {
        val shared = peer("shared")
        peer("dot")
        box.receive("shared", "s1", "gone")
        val first = box.send("dot", shared, "for gone", "keep1", "gone").id!!
        // Drop "gone" to make room; its unread mail expires.
        repeat(7) { now += 1; box.receive("shared", "x$it", "ai$it") }
        now += AiMailbox.LEASE_MS
        repeat(7) { box.receive("shared", "x$it", "ai$it") }
        box.receive("shared", "x8", "newcomer")
        assertEquals("expired", box.status("dot", first).state)
        // Before and after the name comes back, the retry names the original message and its state.
        assertEquals(AiMailbox.Result("expired", first), box.send("dot", shared, "for gone", "keep1", "gone"))
        now += AiMailbox.LEASE_MS
        assertNull(box.inbox("shared", "s1", "gone").error) // the name is back
        assertEquals(AiMailbox.Result("expired", first), box.send("dot", shared, "for gone", "keep1", "gone"))
        assertTrue(box.receive("shared", "s1", "gone").isEmpty())
        assertEquals("request_id_reused", box.send("dot", shared, "other text", "keep1", "gone").state)
        // The same holds after normal retention ends.
        box.receive("shared")
        val plain = box.send("dot", shared, "plain", "keep2").id!!
        box.receive("shared"); box.ack("shared", plain)
        now += AiMailbox.RETAIN_MS
        assertEquals(AiMailbox.Result("delivered", plain), box.send("dot", shared, "plain", "keep2"))
        assertTrue(box.receive("shared").isEmpty())
    }

    @Test fun aRetryAfterAMessageLeftIsMatchedOnItsTextNotItsHashCode() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val shared = peer("shared")
        peer("dot")
        box.receive("shared")
        val sent = box.send("dot", shared, "Aa", "same").id!!
        box.receive("shared"); box.ack("shared", sent)
        now += AiMailbox.RETAIN_MS
        box.receive("shared")
        assertEquals("request_id_reused", box.send("dot", shared, "BB", "same").state)
        assertEquals(AiMailbox.Result("delivered", sent), box.send("dot", shared, "Aa", "same"))
    }
}

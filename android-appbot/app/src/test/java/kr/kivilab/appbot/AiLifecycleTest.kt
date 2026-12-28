package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AiLifecycleTest {
    private var now = 1_000L
    private val mailbox = AiMailbox { now }
    private val a = AiPairing.newId(); private val b = AiPairing.newId(); private val revoked = AiPairing.newId()
    private val live = mutableSetOf(a, b, revoked)
    private class MemStore : AiLifecycle.Store { var v: String? = null; override fun read() = v; override fun write(json: String?) { v = json } }
    private val store = MemStore()
    private fun lifecycle(version: String) = AiLifecycle(mailbox, store, version, { it in live }, sleep = { now += it })

    private fun subscribe(pairing: String, session: String? = null) { mailbox.seen(pairing, pairing.take(4)); mailbox.receive(pairing, session, session?.let { "s" }) }

    @Test fun updateStopsNotifiesEverySubscriberAndTheNextStartSaysBackOnline() {
        subscribe(a); subscribe(b, "seat-b")
        val old = lifecycle("1.0.1")
        assertEquals(2, old.onStopping("update"))
        // the subscribers receive the stop notice on their next fetch
        assertEquals("AppBot stopping: update 1.0.1", mailbox.receive(a).single().text)
        assertEquals("AppBot stopping: update 1.0.1", mailbox.receive(b, "seat-b").single().text)
        // only pairing ids were saved: no message text
        val saved = store.v!!
        assertTrue(saved, a in saved && b in saved && "stopping" !in saved)

        // the process restarts: a fresh mailbox, the new build
        val fresh = AiMailbox { now }
        val next = AiLifecycle(fresh, store, "1.0.2", { it in live }, sleep = { now += it })
        assertEquals(2, next.onStarted())
        assertNull(store.v)                                                  // the list is cleared
        fresh.seen(a, "a")                                                   // the AI's next call re-creates its pairing seat (observe), then it subscribes again
        assertEquals("AppBot back online 1.0.2, register again with ai_recv", fresh.receive(a).single().text)
        assertEquals(0, next.onStarted())                                    // one notice only
    }

    @Test fun aRevokedPairingGetsNoNotice() {
        subscribe(a); subscribe(revoked)
        lifecycle("1.0.1").onStopping("exit")
        live.remove(revoked)
        val fresh = AiMailbox { now }
        assertEquals(1, AiLifecycle(fresh, store, "1.0.2", { it in live }).onStarted())
        fresh.seen(revoked, "r"); fresh.seen(a, "a")
        assertTrue(fresh.receive(revoked).isEmpty())
        assertEquals(1, fresh.receive(a).size)
    }

    @Test fun aNoticeIsNeverDeliveredUntilAcknowledged() {
        subscribe(a)
        lifecycle("1.0.1").onStopping("exit")
        val note = mailbox.receive(a).single()
        assertEquals(1, mailbox.pending(a))                                  // fetched but not acknowledged: still pending
        assertEquals("delivered", mailbox.ack(a, note.id).state)
        assertEquals(0, mailbox.pending(a))
    }

    @Test fun theStopWaitIsBoundedAndNobodyListeningMeansNoNoticeAndNothingSaved() {
        assertEquals(0, lifecycle("1.0.1").onStopping("exit"))
        assertNull(store.v)
        val box2 = AiMailbox { now }; subscribe2(box2)
        val before = now
        AiLifecycle(box2, MemStore(), "1.0.1", { true }, sleep = { now += it }).onStopping("update", waitMs = 300)  // nobody fetches
        assertTrue(now - before <= 400)
    }
    private fun subscribe2(box: AiMailbox) { box.seen(a, "x"); box.receive(a) }

    @Test fun aSecondStopInTheSameProcessSendsNothingAndACancelledUpdateAllowsANewOne() {
        subscribe(a)
        val lc = lifecycle("1.0.1")
        assertEquals(1, lc.onStopping("update"))
        assertEquals(0, lc.onStopping("stopped"))
        lc.onStopAborted()
        assertNull(store.v)
        assertEquals(1, lc.onStopping("exit"))
    }

    @Test fun garbageInTheStoreNotifiesNobody() {
        store.v = "not json"
        assertEquals(0, lifecycle("1.0.2").onStarted())
        store.v = "[\"not-a-uuid\"]"
        assertEquals(0, lifecycle("1.0.2").onStarted())
    }
}

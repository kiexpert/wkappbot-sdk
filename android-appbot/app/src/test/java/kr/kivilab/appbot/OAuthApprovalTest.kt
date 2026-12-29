package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class OAuthApprovalTest {
    private var now = 1_000L
    private val a = OAuthApproval { now }
    private val p = mapOf("client_id" to "c", "redirect_uri" to "https://chatgpt.com/cb")

    @Test fun aFakeClientWalksFromRequestToApprovalWithExactlyOneConsentEvent() {
        val pend = a.request(p, "ChatGPT", "chatgpt.com")!!
        assertEquals(OAuthApproval.State.PENDING, a.state(pend.id))
        assertEquals("a browser refresh keeps the same card", pend.id, a.request(p, "ChatGPT", "chatgpt.com")!!.id)
        assertTrue(a.decide(pend.id, true, unlocked = true))
        assertEquals(OAuthApproval.State.APPROVED, a.state(pend.id))
        assertNotNull(a.consume(pend.id)); assertNull("a code is minted once", a.consume(pend.id))
        assertEquals(1, a.consentEvents)
    }
    @Test fun aDifferentRequestIsRefusedWhileACardIsOpen() {
        a.request(p, "A", "x")!!
        assertNull(a.request(p + ("state" to "other"), "B", "y"))
    }
    @Test fun denyAndExpiryNeverApprove() {
        val d = a.request(p, "A", "x")!!; assertTrue(a.decide(d.id, false, unlocked = false)); assertNull(a.consume(d.id))
        val e = a.request(p, "A", "x")!!; now += OAuthApproval.TTL_MS
        assertEquals(OAuthApproval.State.EXPIRED, a.state(e.id)); assertFalse(a.decide(e.id, true, unlocked = true)); assertNull(a.consume(e.id))
    }
    @Test fun anUnknownIdCannotApprove() { a.request(p, "A", "x"); assertFalse(a.decide("0".repeat(32), true, unlocked = true)); assertEquals(0, a.consentEvents) }

    @Test fun aCardCancelledByTheCodeRoadIsNoLongerPending() {
        val pend = a.request(p, "A", "x")!!
        a.cancelPending()
        assertNull(a.pending()); assertFalse(a.decide(pend.id, true, unlocked = true)); assertNull(a.consume(pend.id))
    }

    @Test fun aRequestThatReplacesTheAskedOneIsNotApprovedByItsPrompt() {
        val first = a.request(p, "A", "x")!!
        val prompt = LockPrompt()
        prompt.ask(first.id)
        now += OAuthApproval.TTL_MS
        val second = a.request(p + ("state" to "other"), "B", "y")!!
        assertFalse(a.decide(prompt.closed(true)!!, true, unlocked = true))
        assertEquals(OAuthApproval.State.PENDING, a.state(second.id))
    }

    @Test fun aTapWithoutTheScreenLockApprovesNothingAndTheCardStays() {
        val pend = a.request(p, "A", "x")!!
        assertFalse(a.decide(pend.id, true, unlocked = false))
        assertEquals(OAuthApproval.State.PENDING, a.state(pend.id))
        assertNull(a.consume(pend.id))
        assertEquals(0, a.consentEvents)
        assertTrue(a.decide(pend.id, true, unlocked = true))
    }
}

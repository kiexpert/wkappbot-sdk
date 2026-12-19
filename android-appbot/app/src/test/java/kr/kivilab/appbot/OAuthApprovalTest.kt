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
        assertTrue(a.decide(pend.id, true))
        assertEquals(OAuthApproval.State.APPROVED, a.state(pend.id))
        assertNotNull(a.consume(pend.id)); assertNull("a code is minted once", a.consume(pend.id))
        assertEquals(1, a.consentEvents)
    }
    @Test fun aDifferentRequestIsRefusedWhileACardIsOpen() {
        a.request(p, "A", "x")!!
        assertNull(a.request(p + ("state" to "other"), "B", "y"))
    }
    @Test fun denyAndExpiryNeverApprove() {
        val d = a.request(p, "A", "x")!!; assertTrue(a.decide(d.id, false)); assertNull(a.consume(d.id))
        val e = a.request(p, "A", "x")!!; now += OAuthApproval.TTL_MS
        assertEquals(OAuthApproval.State.EXPIRED, a.state(e.id)); assertFalse(a.decide(e.id, true)); assertNull(a.consume(e.id))
    }
    @Test fun anUnknownIdCannotApprove() { a.request(p, "A", "x"); assertFalse(a.decide("0".repeat(32), true)); assertEquals(0, a.consentEvents) }

    @Test fun aCardCancelledByTheCodeRoadIsNoLongerPending() {
        val pend = a.request(p, "A", "x")!!
        a.cancelPending()
        assertNull(a.pending()); assertFalse(a.decide(pend.id, true)); assertNull(a.consume(pend.id))
    }

    @Test fun inboxChoiceIsBoundToOnePhoneDecisionAndCannotBeRescoped() {
        val approvals = OAuthApproval()
        val p = approvals.request(mapOf("client_id" to "fixture"), "Fixture", "localhost")!!
        org.junit.Assert.assertTrue(approvals.decide(p.id, true, true))
        org.junit.Assert.assertFalse(approvals.decide(p.id, true, false))
        org.junit.Assert.assertTrue(approvals.consume(p.id)!!.receiveInbox)
        org.junit.Assert.assertNull(approvals.consume(p.id))
        org.junit.Assert.assertEquals(1, approvals.consentEvents)
    }
    @Test fun noInboxWhenToolsOnlyOrDenied() {
        val a = OAuthApproval()
        val tools = a.request(mapOf("client_id" to "fixture-tools"), "Tool", "localhost")!!
        org.junit.Assert.assertTrue(a.decide(tools.id, true))
        org.junit.Assert.assertFalse(a.consume(tools.id)!!.receiveInbox)
        val deny = a.request(mapOf("client_id" to "fixture-deny"), "Deny", "localhost")!!
        org.junit.Assert.assertTrue(a.decide(deny.id, false, true))
        org.junit.Assert.assertFalse(deny.receiveInbox)
        org.junit.Assert.assertNull(a.consume(deny.id))
    }

}

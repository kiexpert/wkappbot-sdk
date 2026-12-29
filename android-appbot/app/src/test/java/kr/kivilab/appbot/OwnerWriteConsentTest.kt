package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerWriteConsentTest {
    private class Mem(var text: String? = null, var writable: Boolean = true) : OwnerWriteConsent.Store {
        override fun read() = text
        override fun write(json: String): Boolean { if (writable) text = json; return writable }
    }

    private var now = 1_000_000L
    private val store = Mem()
    private val consent = OwnerWriteConsent(store) { now }
    private val a = OwnerAsk("digest-a", "claude.ai")
    private val b = OwnerAsk("digest-b", "other")
    private val gateway = OwnerWriteConsent.GATEWAY

    private fun call(named: OwnerAsk? = a, base: String? = gateway, bridge: Boolean = true, release: Boolean = true) =
        consent.decision(release, false, base, bridge, named)

    private fun tap(who: OwnerAsk = a, allow: Boolean = true) = consent.decide(consent.ask(who.tokenId, who.name).card.id, allow)

    @Test fun beforeTheTapTheCallIsRefusedAndMayAsk() {
        val d = call()
        assertFalse(d.allowed)
        assertEquals(a, d.ask)
        val w = consent.ask(a.tokenId, a.name)
        assertEquals("owner_write_consent_pending", w.answer().getString("error"))
        assertFalse(call().allowed)
    }

    @Test fun afterTheTapThatTokenIsAllowedAndNoOther() {
        assertTrue(tap())
        assertTrue(call().allowed)
        assertFalse(call(b).allowed)
        assertFalse(call(null).allowed)
        // the grant survives a restart and holds no token text
        assertTrue(OwnerWriteConsent(store) { now }.allowed(a.tokenId))
        assertEquals("[\"digest-a\"]", store.text)
    }

    @Test fun aRevokedGrantOrTokenIsRefused() {
        tap()
        consent.revoke(a.tokenId)
        assertFalse(call().allowed)
        // revoking also closes a waiting card: its old tap grants nothing
        val card = consent.ask(a.tokenId, a.name).card
        consent.revoke(a.tokenId)
        assertFalse(consent.decide(card.id, true))
        assertFalse(call().allowed)
    }

    @Test fun aDeniedCardStaysRefusedWithoutANewCardUntilItExpires() {
        assertTrue(tap(allow = false))
        assertFalse(call().allowed)
        val again = consent.ask(a.tokenId, a.name)
        assertFalse(again.raise)
        assertEquals("owner_write_consent_denied", again.answer().getString("error"))
        assertNull(consent.card(again.card.id))
        assertFalse(consent.decide(again.card.id, true))
        now += OwnerWriteConsent.TTL_MS
        assertTrue(consent.ask(a.tokenId, a.name).raise)
    }

    @Test fun oneCardPerTokenAndAnExpiredCardGrantsNothing() {
        val first = consent.ask(a.tokenId, a.name)
        assertTrue(first.raise)
        val second = consent.ask(a.tokenId, a.name)
        assertFalse(second.raise)
        assertEquals(first.card.id, second.card.id)
        assertNotNull(consent.card(first.card.id))
        assertTrue(consent.ask(b.tokenId, b.name).raise)
        now += OwnerWriteConsent.TTL_MS
        assertNull(consent.card(first.card.id))
        assertFalse(consent.decide(first.card.id, true))
        assertFalse(call().allowed)
    }

    @Test fun aCardThatArrivesDuringTheLockPromptIsNotTheOneGranted() {
        val cardA = consent.ask(a.tokenId, a.name).card.id
        val prompt = LockPrompt()
        assertTrue(prompt.ask(cardA))
        val cardB = consent.ask(b.tokenId, b.name).card.id
        assertEquals(cardA, prompt.shown(cardB))
        assertFalse(prompt.ask(cardB))
        // the activity is recreated from its saved id before the result arrives
        val restored = LockPrompt(prompt.askedFor)
        assertTrue(consent.decide(restored.closed(true)!!, true))
        assertTrue(call().allowed)
        assertFalse(call(b).allowed)
        assertNull(restored.closed(true))
    }

    @Test fun aClosedOrFailedPromptGrantsNothingAndAGoneCardStaysGone() {
        val prompt = LockPrompt()
        assertNull(prompt.closed(true))
        val id = consent.ask(a.tokenId, a.name).card.id
        prompt.ask(id)
        assertNull(prompt.closed(false))
        prompt.ask(id)
        now += OwnerWriteConsent.TTL_MS
        assertFalse(consent.decide(prompt.closed(true)!!, true))
        assertFalse(call().allowed)
    }

    @Test fun noGrantAndNoCardOffTheGatewayBridge() {
        tap()
        for (d in listOf(call(bridge = false), call(base = "http://127.0.0.1:8765"), call(base = "https://x.trycloudflare.com"),
                call(base = null), call(release = false))) {
            assertFalse(d.allowed)
            assertNull(d.ask)
        }
    }

    @Test fun thePhoneSignInKeepsItsRightOnTheGatewayOnly() {
        assertTrue(consent.decision(true, true, gateway, false, null).allowed)
        assertFalse(consent.decision(true, true, "https://x.trycloudflare.com", true, null).allowed)
    }

    @Test fun aGrantThatCannotBeStoredIsNoGrant() {
        store.writable = false
        assertFalse(tap())
        assertFalse(call().allowed)
        store.writable = true
        store.text = "not json"
        assertFalse(call().allowed)
    }
}

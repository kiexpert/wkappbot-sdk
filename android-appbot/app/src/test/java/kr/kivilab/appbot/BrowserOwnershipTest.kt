package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserOwnershipTest {
    @Test fun shownPageRemainsAutomaticUntilBodyTouch() {
        val o = BrowserOwnership()
        assertTrue(o.accepts(o.epoch))
        assertTrue(o.takeOver("body"))
        assertFalse(o.accepts(o.epoch))
        assertFalse(o.takeOver("more taps"))
        assertEquals("body", o.ownerReason)
    }

    @Test fun appSwitchReturnsTouchControlAndNextBodyTouchTakesItBack() {
        val o = BrowserOwnership()
        val beforeTouch = o.epoch
        assertTrue(o.takeOver("body"))
        assertTrue(o.releaseTouchOnAppSwitch())
        assertFalse(o.accepts(beforeTouch))
        assertTrue(o.accepts(o.epoch))
        assertFalse(o.releaseTouchOnAppSwitch())
        assertTrue(o.takeOver("body again"))
        assertFalse(o.accepts(o.epoch))
    }

    @Test fun appSwitchDoesNotDismissExplicitLoginOrVerificationHandoff() {
        val o = BrowserOwnership()
        assertTrue(o.takeOver("verification", explicit = true))
        val handedOff = o.epoch
        assertFalse(o.takeOver("body"))
        assertFalse(o.releaseTouchOnAppSwitch())
        assertEquals(handedOff, o.epoch)
        assertEquals("verification", o.ownerReason)
        assertFalse(o.accepts(handedOff))
        assertTrue(o.resumeAgent())
        assertTrue(o.takeOver("normal touch"))
        assertTrue(o.releaseTouchOnAppSwitch())
    }

    @Test fun appSwitchReleasesOrdinaryOwnershipAcrossNumberedTabsButKeepsExplicitHandoff() {
        val sdk = BrowserOwnership()
        val tab2 = BrowserOwnership()
        val tab9 = BrowserOwnership()
        sdk.takeOver("verify", explicit = true)
        tab2.takeOver("ordinary tap")
        tab9.takeOver("ordinary tap")
        val stale = tab9.epoch
        assertTrue(BrowserOwnership.releaseTouchesOnAppSwitch(listOf(sdk, tab2, tab9)))
        assertEquals("verify", sdk.ownerReason)
        assertNull(tab2.ownerReason)
        assertNull(tab9.ownerReason)
        assertFalse(tab9.accepts(stale))
        assertFalse(BrowserOwnership.releaseTouchesOnAppSwitch(listOf(sdk, tab2, tab9)))
    }

    @Test fun touchingTabResumesButDiscardsPreHandoffCallbacks() {
        val o = BrowserOwnership()
        val preTouch = o.epoch
        o.takeOver("body")
        assertTrue(o.resumeAgent())
        assertFalse(o.accepts(preTouch))
        assertTrue(o.accepts(o.epoch))
        assertFalse(o.resumeAgent())
    }

    @Test fun returnGoesOnlyToTheOpenerAndOnlyAfterActualHandoff() {
        val normal = BrowserOwnership()
        val explicit = BrowserOwnership()
        val seen = mutableListOf<String>()
        normal.bindControlReturn { seen.add("normal-opener") }
        explicit.bindControlReturn { seen.add("explicit-opener") }
        assertFalse(normal.resumeAgent())
        normal.takeOver("touch")
        explicit.takeOver("login", explicit = true)
        normal.bindControlReturn { seen.add("not-the-opener") }
        assertTrue(BrowserOwnership.releaseTouchesOnAppSwitch(listOf(normal, explicit)))
        assertFalse(BrowserOwnership.releaseTouchesOnAppSwitch(listOf(normal, explicit)))
        assertEquals(listOf("normal-opener"), seen)
        assertTrue(explicit.resumeAgent())
        assertEquals(listOf("normal-opener", "explicit-opener"), seen)
        explicit.takeOver("failed launch", explicit = true)
        assertTrue(explicit.resumeAgent(notify = false))
        assertEquals(2, seen.size)
    }
}

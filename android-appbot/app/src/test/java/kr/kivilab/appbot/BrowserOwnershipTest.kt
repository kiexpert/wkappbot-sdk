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

    @Test fun touchingTabResumesButDiscardsPreHandoffCallbacks() {
        val o = BrowserOwnership()
        val preTouch = o.epoch
        o.takeOver("body")
        assertTrue(o.resumeAgent())
        assertFalse(o.accepts(preTouch))
        assertTrue(o.accepts(o.epoch))
        assertFalse(o.resumeAgent())
    }
}

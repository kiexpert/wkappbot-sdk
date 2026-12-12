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

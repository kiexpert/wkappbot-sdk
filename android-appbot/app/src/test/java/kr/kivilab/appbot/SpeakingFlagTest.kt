package kr.kivilab.appbot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakingFlagTest {
    @Test fun aCallbackBeforeTheCallReturnsLeavesTheFlagClear() {
        val f = SpeakingFlag()
        assertTrue(f.start { assertTrue(f.on); f.on = false; true }) // onDone / onError first, wait:false
        assertFalse(f.on)
    }

    @Test fun anAcceptedUtteranceStaysMarkedUntilItsCallback() {
        val f = SpeakingFlag()
        assertTrue(f.start { true })
        assertTrue(f.on)
    }

    @Test fun aRefusalOrAThrowClearsTheFlag() {
        val f = SpeakingFlag()
        assertFalse(f.start { false })
        assertFalse(f.on)
        runCatching { f.start { error("engine gone") } }
        assertFalse(f.on)
    }
}

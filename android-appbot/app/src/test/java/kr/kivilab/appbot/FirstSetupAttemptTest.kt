package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstSetupAttemptTest {
    @Test fun transientPauseRetainsOnlyOneExplicitAttempt() {
        val attempt = FirstSetupAttempt()
        var calls = 0
        val launch = { calls++; true }
        attempt.resume()
        attempt.accept(false)
        assertTrue(attempt.ready)
        attempt.pause()
        assertFalse(attempt.dispatch(true, true, launch))
        attempt.resume()
        assertTrue(attempt.ready)
        assertTrue(attempt.dispatch(true, true, launch))
        assertFalse(attempt.dispatch(true, true, launch))
        assertEquals(1, calls)
    }

    @Test fun focusLossDefersDispatch() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        attempt.accept(false)
        assertFalse(attempt.dispatch(true, false) { error("not focused") })
        assertTrue(attempt.ready)
        assertTrue(attempt.dispatch(true, true) { true })
        assertFalse(attempt.ready)
    }

    @Test fun deliberateDismissalCancelsPendingAcrossResume() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        attempt.accept(false)
        attempt.pause()
        attempt.cancel()
        attempt.resume()
        assertFalse(attempt.ready)
        assertFalse(attempt.dispatch(true,true) { error("cancelled") })
    }

    @Test fun manualTabOrOverlayNavigationCancelsWhileStillResumed() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        attempt.accept(false)
        assertTrue(attempt.ready)
        // The UI can leave the setup guide without a lifecycle event or changing the top-level screen.
        attempt.cancel()
        assertFalse(attempt.dispatch(true, true) { error("manual navigation cancelled") })
        attempt.pause()
        attempt.resume()
        assertFalse(attempt.ready)
    }

    @Test fun invalidConsentOrRouteCancelsRatherThanDefers() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        attempt.accept(false)
        assertFalse(attempt.dispatch(false, true) { error("ineligible") })
        assertFalse(attempt.dispatch(true, true) { error("was cancelled") })
    }

    @Test fun ordinaryResumeAndCompletedSetupNeverArm() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        assertFalse(attempt.dispatch(true, true) { error("no consent") })
        attempt.accept(true)
        assertFalse(attempt.dispatch(true, true) { error("already dispatched") })
    }

    @Test fun failedPlatformLaunchDoesNotPersistOrRetry() {
        val attempt = FirstSetupAttempt()
        attempt.resume()
        attempt.accept(false)
        var calls = 0
        assertFalse(attempt.dispatch(true, true) { calls++; false })
        assertFalse(attempt.dispatch(true, true) { calls++; true })
        assertEquals(1, calls)
        // A later separate explicit consent action can open again.
        attempt.accept(false)
        assertTrue(attempt.dispatch(true, true) { calls++; true })
        assertEquals(2, calls)
    }
}

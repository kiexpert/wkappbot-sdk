package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundVerificationTest {
    private val target = ForegroundWindow(0, 19)
    private fun verify(vararg samples: ForegroundWindow?): ForegroundWindow? {
        val it = samples.iterator()
        return awaitVerifiedForeground({ it.next() }, {}, samples.size)
    }

    @Test fun sameFocusedWindowTwiceIsVerified() =
        assertEquals(target, verify(null, target, target))

    @Test fun dispatchWithoutForegroundNeverSucceeds() =
        assertNull(verify(null, null, null, null))

    @Test fun focusAndDisplayChangesInvalidateEarlierSample() =
        assertNull(verify(target, null, target, target.copy(displayId = 5)))

    @Test fun aDifferentWindowNeedsItsOwnProof() {
        val replacement = target.copy(windowId = 22)
        assertEquals(replacement, verify(target, replacement, replacement))
    }
}

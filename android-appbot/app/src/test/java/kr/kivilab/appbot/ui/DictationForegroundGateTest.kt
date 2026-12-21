package kr.kivilab.appbot.ui
import org.junit.Assert.*
import org.junit.Test

class DictationForegroundGateTest {
    @Test fun deniedDoesNotRetypeExistingNotice() {
        val q = DictationForegroundGate()
        assertNull(q.start(false, true) { error("hidden start") })
        assertNull(q.start(true, false) { error("no permission") })
        assertNull(q.start(true, true) { false })
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
    }

    @Test fun queuedIsNotActiveAndStopCancelsBeforeRestoring() {
        val q = DictationForegroundGate()
        val t = q.start(true, true) { true }!!
        assertEquals(DictationForegroundGate.Phase.STARTING, q.phase)
        assertTrue(q.ready(t))
        assertTrue(q.stop(t) { assertFalse(q.authorized(t)) })
        assertFalse(q.ready(t))
        assertNull(q.start(true, true) { error("cannot overlap workers") })
        assertTrue(q.finished(t) { true })
    }

    @Test fun staleCleanupCannotRetypeNextActiveSession() {
        val q = DictationForegroundGate()
        val old = q.start(true, true) { true }!!
        assertTrue(q.finished(old) { true })
        val next = q.start(true, true) { true }!!
        assertTrue(q.ready(next))
        assertFalse(q.finished(old) { error("stale cleanup") })
        assertTrue(q.authorized(next))
    }

    @Test fun failedRestoreStillEndsOffAndReportsFailure() {
        val q = DictationForegroundGate()
        val t = q.start(true, true) { true }!!
        assertFalse(q.finished(t) { false })
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
        assertFalse(q.authorized(t))
        assertNotNull(q.start(true, true) { true })
    }

    @Test fun throwingRestoreEndsOffAndNextStartIsClean() {
        val q = DictationForegroundGate()
        val t = q.start(true, true) { true }!!
        assertFalse(q.finished(t) { throw IllegalStateException("startForeground failed") })
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
        assertNotNull(q.start(true, true) { true })
    }

    @Test fun doubleFinishIsRejected() {
        val q = DictationForegroundGate()
        val t = q.start(true, true) { true }!!
        assertTrue(q.finished(t) { true })
        assertFalse(q.finished(t) { error("second finish must not restore") })
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
    }
}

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

    @Test fun failedRestoreKeepsNextStartDisabled() {
        val q = DictationForegroundGate()
        val t = q.start(true, true) { true }!!
        assertFalse(q.finished(t) { false })
        assertNull(q.start(true, true) { error("MCP-only restore pending") })
        assertTrue(q.finished(t) { true })
        assertNotNull(q.start(true, true) { true })
    }
    @Test fun transientRestoreFailureRecoversWithoutReopeningAudio() {
        val q = DictationForegroundGate()
        val token = q.start(true, true) { true }!!
        val work = java.util.ArrayDeque<() -> Unit>()
        var attempts = 0
        var completed = 0
        q.finishAfterWorkerRelease(token, { true }, { work.add(it) },
            { ++attempts == 2 }, { completed++ })
        assertEquals(DictationForegroundGate.Phase.STOPPING, q.phase)
        assertFalse(q.authorized(token))
        assertEquals(1, work.size)
        work.removeFirst().invoke()
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
        assertEquals(1, completed)
        assertNotSame(token, q.start(true, true) { true })
    }

    @Test fun cleanupRetryIsBoundedAndStopsWithItsService() {
        val q = DictationForegroundGate()
        val token = q.start(true, true) { true }!!
        val work = java.util.ArrayDeque<() -> Unit>()
        var attempts = 0
        q.finishAfterWorkerRelease(token, { true }, { work.add(it) },
            { attempts++; false }, { error("not restored") })
        while (work.isNotEmpty()) work.removeFirst().invoke()
        assertEquals(3, attempts)
        assertFalse(q.authorized(token))
        q.finishAfterWorkerRelease(token, { false }, { error("service replaced") },
            { error("touched new service") }, { error("not restored") })
    }

    @Test fun exhaustedRestoreNeverLeavesTheGateStopping() {
        val q = DictationForegroundGate()
        val token = q.start(true, true) { true }!!
        val work = java.util.ArrayDeque<() -> Unit>()
        q.finishAfterWorkerRelease(token, { true }, { work.add(it) }, { false }, { error("not restored") })
        while (work.isNotEmpty()) work.removeFirst().invoke()
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
        assertFalse(q.authorized(token))
        assertNotNull(q.start(true, true) { true })
    }

    @Test fun exhaustedOrThrowingRestoreGivesUpExactlyOnce() {
        val q = DictationForegroundGate()
        val token = q.start(true, true) { true }!!
        val work = java.util.ArrayDeque<() -> Unit>()
        var gaveUp = 0
        q.finishAfterWorkerRelease(token, { true }, { work.add(it) },
            { throw IllegalStateException("startForeground refused") }, { error("not restored") }, { gaveUp++ })
        while (work.isNotEmpty()) work.removeFirst().invoke()
        assertEquals(1, gaveUp)
        assertEquals(DictationForegroundGate.Phase.OFF, q.phase)
        assertFalse(q.finished(token) { error("stale token must not restore") })
    }
}

package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class RuntimePolicyTest {
    private class Proc(var alive: Boolean = true) { var killed = false }
    private val started = ArrayList<Proc>()
    private fun slot() = WarmSlot(start = { Proc().also { started.add(it) } }, alive = { it.alive },
        kill = { it.killed = true; it.alive = false })

    @Test fun theRequestIsTheWorkFolderOneNulAndTheCode() {
        assertArrayEquals("/w\u0000print('한')".toByteArray(Charsets.UTF_8), RuntimePolicy.request("/w", "print('한')"))
    }

    @Test fun aWaitingProcessIsHandedOutOnlyOnce() {
        val slot = slot()
        slot.fill(true)
        slot.fill(true)
        assertEquals("filling twice keeps one process", 1, started.size)
        assertSame(started[0], slot.take())
        assertNull(slot.take())
        slot.fill(true)
        assertNotSame(started[0], slot.take())
    }

    @Test fun aDeadWaitingProcessIsThrownAwaySoTheCallStartsNormally() {
        val slot = slot()
        slot.fill(true)
        started[0].alive = false
        assertNull(slot.take())
        assertTrue(started[0].killed)
    }

    @Test fun whenNotAllowedTheWaitingProcessIsGivenBack() {
        val slot = slot()
        slot.fill(true)
        slot.fill(false)
        assertTrue(started[0].killed)
        assertNull(slot.peek())
        assertEquals(1, started.size)
    }

    @Test(timeout = 10_000) fun aDropDuringASlowStartReturnsAtOnceAndTheProcessStillEndsUpKilled() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val made = Proc()
        val slot = WarmSlot(start = { entered.countDown(); release.await(); made }, alive = { it.alive },
            kill = { it.killed = true; it.alive = false })
        val filling = Thread { slot.fill(true) }.also { it.start() }
        entered.await()
        slot.drop() // would hang here until the timeout if the start held the lock
        assertNull(slot.take())
        assertFalse(made.killed)
        release.countDown()
        filling.join()
        assertTrue(made.killed)
        assertNull(slot.peek())
    }

    @Test fun waitingNeedsTheSwitchTheServiceAndNoPressure() {
        assertTrue(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = false, enabled = true, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = false, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = false, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = true, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = false, lowMemory = true))
    }

    @Test fun aMissingWaitingProcessIsLookedForAgainLessAndLessOften() {
        assertEquals(10_000L, RuntimePolicy.nextCheckDelay(5_000L))
        assertEquals(300_000L, RuntimePolicy.nextCheckDelay(200_000L))
        assertEquals(300_000L, RuntimePolicy.nextCheckDelay(300_000L))
    }

    @Test fun theStatusSaysWhyNothingWaits() {
        fun why(installed: Boolean = true, enabled: Boolean = true, up: Boolean = true, save: Boolean = false,
                low: Boolean = false, starting: Boolean = false, error: String? = null) =
            RuntimePolicy.waitingReason(installed, enabled, up, save, low, starting, error)
        assertEquals("switched off", why(enabled = false))
        assertEquals("battery saver", why(save = true))
        assertEquals("low memory", why(low = true))
        assertEquals("starting", why(starting = true, error = "old"))
        assertEquals("python3 exited 70", why(error = "python3 exited 70"))
        assertNull(why())
    }

    @Test fun hidingTheUiIsNotMemoryPressure() {
        assertFalse(RuntimePolicy.isMemoryPressure(5))
        assertFalse(RuntimePolicy.isMemoryPressure(20))
        for (level in listOf(10, 15, 40, 60, 80)) assertTrue("$level", RuntimePolicy.isMemoryPressure(level))
    }
}

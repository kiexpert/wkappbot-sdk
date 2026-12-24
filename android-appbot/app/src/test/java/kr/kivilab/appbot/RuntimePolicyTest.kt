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

    @Test fun waitingNeedsTheSwitchTheServiceAndNoPressure() {
        assertTrue(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = false, enabled = true, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = false, serviceUp = true, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = false, powerSave = false, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = true, lowMemory = false))
        assertFalse(RuntimePolicy.mayWait(installed = true, enabled = true, serviceUp = true, powerSave = false, lowMemory = true))
    }

    @Test fun hidingTheUiIsNotMemoryPressure() {
        assertFalse(RuntimePolicy.isMemoryPressure(5))
        assertFalse(RuntimePolicy.isMemoryPressure(20))
        for (level in listOf(10, 15, 40, 60, 80)) assertTrue("$level", RuntimePolicy.isMemoryPressure(level))
    }
}

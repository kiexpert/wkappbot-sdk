package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ShellWaitTest {
    /** Ends [afterMs] after it was made. */
    private class Ending(private val afterMs: Long) : Process() {
        private val ends = System.nanoTime() + afterMs * 1_000_000
        override fun isAlive() = System.nanoTime() < ends
        override fun exitValue() = if (isAlive()) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int = 0
        override fun destroy() {}
        override fun getOutputStream() = java.io.ByteArrayOutputStream()
        override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
    }

    @Test fun aShortRunIsSeenToEndLongBeforeAHundredMilliseconds() {
        val best = (1..5).minOf {
            val began = System.nanoTime()
            assertTrue(ShellTool.waitForExit(Ending(15), 30))
            (System.nanoTime() - began) / 1_000_000
        }
        assertTrue("$best ms", best in 15..60)
    }

    @Test fun aRunThatDoesNotEndTimesOut() {
        assertFalse(ShellTool.waitForExit(Ending(60_000), 1))
    }
}

package kr.kivilab.appbot

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A timed-out agy run ends what it started too, not only the program itself. */
class AgyRuntimeKillTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun kill(pid: Int) { ProcessBuilder("kill", "-9", "$pid").start().waitFor() }

    private fun alive(args: String): Boolean = (File("/proc").list() ?: emptyArray()).any { pid ->
        pid.toIntOrNull() != null &&
            runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim() == args }.getOrDefault(false)
    }

    @Test fun aTimeoutEndsTheChildrenToo() {
        val r = AgyRuntime.run(listOf("/bin/sh", "-c", "sleep 4731 & sleep 4732; echo late"), tmp.root, tmp.root, 700, kill = ::kill)
        assertTrue(r.timedOut)
        assertFalse(alive("sleep 4731")); assertFalse(alive("sleep 4732"))
    }

    @Test fun aRunThatFinishesKeepsItsAnswer() {
        val r = AgyRuntime.run(listOf("/bin/sh", "-c", "echo hello; exit 3"), tmp.root, tmp.root, 10_000, kill = ::kill)
        assertFalse(r.timedOut); assertTrue(r.exit == 3); assertTrue(r.output.contains("hello"))
    }
}

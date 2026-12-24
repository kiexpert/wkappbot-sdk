package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The shell choice, the self-check and the process runner, with the build machine's own /bin/sh standing in. */
class PhoneShellTest {
    private val sh = File("/bin/sh")
    private val tmp: File = Files.createTempDirectory("shell-test").toFile()
    private fun kill(pid: Int) { ProcessBuilder("kill", "-9", pid.toString()).start().waitFor() }
    private val env = mapOf<String, String?>("LC_ALL" to "C.UTF-8")
    private fun run(source: String, ms: Long = 10_000) = ShellProcess.run(listOf(sh.path, "-c", source), tmp, env, ms, ::kill)
    private fun running(args: String) = (File("/proc").list() ?: emptyArray()).count { pid ->
        runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim() == args }.getOrDefault(false)
    }

    @Test fun belowAndroid14TheSystemShellStaysWithoutAnError() {
        val c = PhoneShell.choose(33, sh) { fail("no check below 34"); null }
        assertEquals(PhoneShell.SYSTEM, c.name)
        assertEquals(PhoneShell.SYSTEM_PATH, c.path)
        assertTrue(c.reason!!.contains("33"))
    }

    @Test fun anApkWithoutTheShellKeepsTheSystemShell() {
        val c = PhoneShell.choose(34, File(tmp, "libwksh.so")) { null }
        assertEquals(PhoneShell.SYSTEM, c.name)
        assertNotNull(c.reason)
    }

    @Test fun aFailedSelfCheckKeepsTheSystemShellAndNamesTheRow() {
        val c = PhoneShell.choose(34, sh) { "byte copy" }
        assertEquals(PhoneShell.SYSTEM, c.name)
        assertEquals("self-check failed: byte copy", c.reason)
        val thrown = PhoneShell.choose(36, sh) { throw java.io.IOException("x") }
        assertEquals("self-check failed: IOException", thrown.reason)
    }

    @Test fun aPassingShellIsChosen() {
        val c = PhoneShell.choose(34, sh) { PhoneShell.selfCheck(it, tmp, env, ::kill, "/bin/cat") }
        assertNull(c.reason)
        assertTrue(c.isWksh)
        assertEquals(sh.path, c.path)
    }

    @Test fun theSelfCheckNamesAShellThatLosesBytes() {
        val lossy = File(tmp, "lossy").apply {
            writeText("#!/bin/sh\ncase \"\$2\" in 'cat in > out') printf x > out ;; *) exec /bin/sh \"\$@\" ;; esac\n")
            setExecutable(true)
        }
        assertEquals("byte copy", PhoneShell.selfCheck(lossy, tmp, env, ::kill, "/bin/cat"))
    }

    @Test fun exitCodeOutputAndClosedStdin() {
        val r = run("cat; echo out; echo err >&2; exit 7")
        assertEquals(7, r.exitCode); assertEquals("out\n", r.stdout); assertEquals("err\n", r.stderr); assertFalse(r.timedOut)
    }

    @Test fun moreThanTheCapIsDrainedAndMarked() {
        val r = run("head -c 5000000 /dev/zero; echo done >&2")
        assertEquals(0, r.exitCode); assertTrue(r.stdoutTruncated)
        assertEquals(ShellProcess.CAP_BYTES, r.stdout.length); assertEquals("done\n", r.stderr)
    }

    @Test fun theTimeLimitKillsEveryProcessOfTheCall() {
        val r = run("sleep 4711 | sleep 4711 & (sleep 4711; echo) ; env -i sleep 4711", 1500)
        assertTrue(r.timedOut); assertEquals(-1, r.exitCode)
        assertEquals(0, running("sleep 4711"))
    }

    @Test fun aBackgroundJobDoesNotOutliveItsCallOrEatItsOutput() {
        val r = run("sleep 4712 & echo started")
        assertFalse(r.timedOut); assertEquals("started\n", r.stdout)
        assertEquals(0, running("sleep 4712"))
    }

    @Test fun aSetsidThatLosesTheExitStatusIsNotUsed() {
        val forks = File(tmp, "forking-setsid").apply { writeText("#!/bin/sh\n\"$@\" &\nexit 0\n"); setExecutable(true) }
        assertFalse(ShellProcess.passesStatus(forks.path))
        val execs = File(tmp, "exec-setsid").apply { writeText("#!/bin/sh\nexec \"$@\"\n"); setExecutable(true) }
        assertTrue(ShellProcess.passesStatus(execs.path))
    }

    @Test fun theEnvironmentKeepsSystemBinAndSetsHomeAndTmp() {
        val e = PhoneShell.environment(File("/h"), File("/c"), "/lib/app", "/lib/app/libwksh.so", "/system/bin:/vendor/bin")
        assertEquals("/h", e["HOME"]); assertEquals("/c", e["TMPDIR"])
        assertEquals("/system/bin:/vendor/bin:/lib/app", e["PATH"])
        assertTrue(e.containsKey("BASH_ENV") && e["BASH_ENV"] == null)
        assertEquals("/system/bin:/x", PhoneShell.environment(File("/h"), File("/c"), "/x", "/x/s", null)["PATH"])
    }
}

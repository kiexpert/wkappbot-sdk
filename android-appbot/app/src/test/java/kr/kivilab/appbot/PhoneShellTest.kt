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
    private val bin = File(tmp, "bin").apply {
        mkdirs()
        File(this, "nohup").apply { writeText("#!/bin/sh\nWKSH_KEEP=1 exec /usr/bin/nohup \"$@\"\n"); setExecutable(true) }
    }
    private val env = mapOf<String, String?>("LC_ALL" to "C.UTF-8", "PATH" to bin.path + ":" + System.getenv("PATH"))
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
        assertEquals(7, r.getInt("exitCode")); assertEquals("out\n", r.getString("stdout")); assertEquals("err\n", r.getString("stderr")); assertFalse(r.getBoolean("timedOut"))
    }

    @Test fun moreThanTheCapIsDrainedAndMarked() {
        val r = run("head -c 5000000 /dev/zero; echo done >&2")
        assertEquals(0, r.getInt("exitCode")); assertTrue(r.getBoolean("stdoutTruncated"))
        assertEquals(ShellProcess.CAP_BYTES, r.getString("stdout").length); assertEquals("done\n", r.getString("stderr"))
    }

    @Test fun theTimeLimitKillsEveryProcessOfTheCall() {
        val r = run("sleep 4711 | sleep 4711 & (sleep 4711; echo) ; env -i sleep 4711", 1500)
        assertTrue(r.getBoolean("timedOut")); assertEquals(-1, r.getInt("exitCode"))
        assertEquals(0, running("sleep 4711"))
    }

    @Test fun aBackgroundJobDoesNotOutliveItsCallOrEatItsOutput() {
        val r = run("sleep 4712 & echo started")
        assertFalse(r.getBoolean("timedOut")); assertEquals("started\n", r.getString("stdout"))
        assertEquals(0, running("sleep 4712"))
    }

    @Test fun setsidAndNohupJobsOutliveTheirCall() {
        for (job in listOf("setsid sleep 4713 >/dev/null 2>&1 & echo started", "nohup sleep 4714 >/dev/null 2>&1 & echo started",
                "nohup sh -c 'sleep 4715; :' >/dev/null 2>&1 & echo started")) {
            assertEquals(job, "started\n", run(job).getString("stdout"))
        }
        Thread.sleep(300)
        try {
            assertEquals(1, running("sleep 4713")); assertEquals(1, running("sleep 4714")); assertEquals(1, running("sleep 4715"))
        } finally {
            (File("/proc").list() ?: emptyArray()).mapNotNull { it.toIntOrNull() }.forEach { pid ->
                if (runCatching { File("/proc/$pid/cmdline").readText().contains(Regex("sleep.471[345]")) }.getOrDefault(false)) kill(pid)
            }
        }
    }

    @Test fun aDetachedJobSurvivesTheTimeLimitAndDoesNotHoldTheCallBack() {
        val began = System.nanoTime()
        val r = run("nohup sleep 4716 & sleep 4717 & echo started")
        assertEquals("started\n", r.getString("stdout"))
        assertTrue((System.nanoTime() - began) / 1_000_000 < 4_000)
        assertTrue(run("setsid sleep 4718 >/dev/null 2>&1 & sleep 4719", 1000).getBoolean("timedOut"))
        Thread.sleep(300)
        try {
            assertEquals(1, running("sleep 4716")); assertEquals(0, running("sleep 4717"))
            assertEquals(1, running("sleep 4718")); assertEquals(0, running("sleep 4719"))
        } finally {
            (File("/proc").list() ?: emptyArray()).mapNotNull { it.toIntOrNull() }.forEach { pid ->
                if (runCatching { File("/proc/$pid/cmdline").readText().contains(Regex("sleep.471[68]")) }.getOrDefault(false)) kill(pid)
            }
        }
    }

    @Test fun aSetsidThatLosesTheExitStatusIsNotUsed() {
        val forks = File(tmp, "forking-setsid").apply { writeText("#!/bin/sh\n\"$@\" &\nexit 0\n"); setExecutable(true) }
        assertFalse(ShellProcess.passesStatus(forks.path))
        val execs = File(tmp, "exec-setsid").apply { writeText("#!/bin/sh\nexec \"$@\"\n"); setExecutable(true) }
        assertTrue(ShellProcess.passesStatus(execs.path))
    }

    @Test fun theEnvironmentKeepsSystemBinAndSetsHomeAndTmp() {
        val path = PhoneShell.path(File("/b"), "/system/bin:/vendor/bin", "/lib/app")
        assertEquals("/b:/system/bin:/vendor/bin:/lib/app", path)
        assertEquals("/b:/system/bin:/x", PhoneShell.path(File("/b"), null, "/x"))
        val e = PhoneShell.environment(File("/h"), File("/c"), path, "/lib/app/libwksh.so")
        assertEquals("/h", e["HOME"]); assertEquals("/c", e["TMPDIR"]); assertEquals(path, e["PATH"])
        assertTrue(e.containsKey("BASH_ENV") && e["BASH_ENV"] == null)
    }

    @Test fun nohupAndWkappbotPointAtTheInstalledApk() {
        val bin = File(tmp, "shell-bin")
        for (apk in listOf("first", "updated")) {
            PhoneShell.linkPrograms(bin, File(tmp, apk))
            assertEquals(File(tmp, "$apk/libwknohup.so").toPath(), Files.readSymbolicLink(File(bin, "nohup").toPath()))
            assertEquals(File(tmp, "$apk/libwkcli.so").toPath(), Files.readSymbolicLink(File(bin, "wkappbot").toPath()))
            assertEquals(File(tmp, "$apk/libwkhippo.so").toPath(), Files.readSymbolicLink(File(bin, "wkhippo").toPath()))
        }
    }

    /** As on Android, where every child ignores SIGHUP already: that alone keeps nothing. */
    @Test fun aChildThatOnlyIgnoresHangupEndsWithItsCall() {
        assertEquals("started\n", run("trap '' HUP; sleep 4720 & echo started").getString("stdout"))
        assertEquals(0, running("sleep 4720"))
    }
}

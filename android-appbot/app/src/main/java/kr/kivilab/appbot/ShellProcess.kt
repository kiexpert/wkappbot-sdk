package kr.kivilab.appbot

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * One command as one process tree (no Android types, so the JVM unit tests run it): stdin closed, stdout and stderr drained and capped.
 * When the call ends, at its time limit or on its own, what it started ends with it -- except work detached on purpose: a `setsid` job (its
 * own session) or a `nohup` job (ignores SIGHUP). The tree is found by a per-call marker in the environment and by the call's own process
 * group (`setsid`, when the system has one). [collect] is the one place a command's output is gathered, also for python3 and node.
 */
object ShellProcess {
    const val MARKER = "WKSH_CALL"
    const val CAP_BYTES = 64 * 1024
    private const val DRAIN_MS = 2000L

    private class Capture(private val stream: InputStream) : Thread("shell-drain") {
        private val kept = ByteArrayOutputStream()
        @Volatile private var truncated = false
        init { isDaemon = true }
        override fun run() {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    synchronized(kept) {
                        val take = minOf(n, CAP_BYTES - kept.size())
                        kept.write(buf, 0, take)
                        if (take < n) truncated = true
                    }
                }
            } catch (_: java.io.IOException) {
                // the stream was closed under us: keep what was read
            }
        }
        fun text(): Pair<String, Boolean> = synchronized(kept) { String(kept.toByteArray(), Charsets.UTF_8) to truncated }
    }

    /**
     * Process.waitFor(time, unit) looks only every 100 ms on Android, which would hide what a waiting python3 saves;
     * this looks after 1 ms and then less often, up to every 10 ms.
     */
    fun waitForExit(process: Process, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var pause = 1L
        while (process.isAlive) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(pause)
            pause = minOf(pause * 2, 10L)
        }
        return true
    }

    /**
     * Waits for a started process (its stdin already closed) and gives the capped result. [end] runs once the process has finished,
     * timed out or the wait was interrupted, before the last output is awaited. A process still holding the pipes after that (a detached
     * job) is not waited for, and its later output is still drained so that it never blocks.
     */
    fun collect(process: Process, timeoutMs: Long, end: () -> Unit = {}): JSONObject {
        val out = Capture(process.inputStream)
        val err = Capture(process.errorStream)
        var finished = false
        try {
            out.start(); err.start()
            finished = waitForExit(process, timeoutMs)
        } finally {
            end()
            if (!finished) process.destroyForcibly()
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_MS)
        for (capture in listOf(out, err)) capture.join(maxOf(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())))
        val (stdout, outCut) = out.text()
        val (stderr, errCut) = err.text()
        val exit = if (finished) process.exitValue() else -1
        return JSONObject()
            .put("ok", finished && exit == 0)
            .put("exitCode", exit)
            .put("timedOut", !finished)
            .put("stdout", stdout).put("stdoutTruncated", outCut)
            .put("stderr", stderr).put("stderrTruncated", errCut)
    }

    /**
     * The system's setsid, only when it hands the program's exit status back. A child that already leads its process group makes some
     * versions fork and return 0 at once (seen on Android 11); such a child has a group of its own anyway.
     */
    private val SETSID: String? by lazy {
        listOf("/system/bin/setsid", "/usr/bin/setsid").firstOrNull { File(it).canExecute() }?.takeIf { passesStatus(it) }
    }

    internal fun passesStatus(setsid: String): Boolean = runCatching {
        val sh = if (File("/system/bin/sh").canExecute()) "/system/bin/sh" else "/bin/sh"
        val probe = ProcessBuilder(setsid, sh, "-c", "exit 7").start()
        probe.outputStream.close()
        probe.waitFor(5, TimeUnit.SECONDS) && probe.exitValue() == 7
    }.getOrDefault(false)

    /** The process id: Java 9's pid() on a JVM, the field of the same name on Android. */
    private fun pidOf(process: Process): Int? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Long).toInt()
    }.recoverCatching {
        process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process)
    }.getOrNull()

    /** Runs [argv] in [dir]; [env] entries override the inherited environment and a null value removes one. */
    fun run(argv: List<String>, dir: File, env: Map<String, String?>, timeoutMs: Long, kill: (Int) -> Unit): JSONObject {
        val marker = UUID.randomUUID().toString()
        val wrapper = SETSID
        val builder = ProcessBuilder(if (wrapper != null) listOf(wrapper) + argv else argv).directory(dir)
        for ((k, v) in env) if (v == null) builder.environment().remove(k) else builder.environment()[k] = v
        builder.environment()[MARKER] = marker
        val process = builder.start()
        // setsid makes the program the leader of a new session, numbered like the program; else the call stays in this app's session
        val session = if (wrapper != null) pidOf(process) else stat("self")?.session
        runCatching { process.outputStream.close() } // no stdin for this tool
        return collect(process, timeoutMs) { killTree(marker, session, kill) }
    }

    private class Stat(val state: String, val group: Int, val session: Int)

    private fun stat(pid: String): Stat? = runCatching {
        val text = File("/proc/$pid/stat").readText()
        // "pid (comm) state ppid pgrp session ...": comm may hold spaces and parentheses, so read after the last one.
        val fields = text.substring(text.lastIndexOf(')') + 1).trim().split(' ')
        Stat(fields[0], fields[2].toInt(), fields[3].toInt())
    }.getOrNull()

    private class Seen(val pid: Int, val group: Int, val marked: Boolean, val detached: Boolean)

    private fun ignoresHangup(pid: Int): Boolean = runCatching {
        val mask = File("/proc/$pid/status").readLines().first { it.startsWith("SigIgn:") }.substringAfter(':').trim()
        mask.takeLast(1).toInt(16) and 1 == 1
    }.getOrDefault(false)

    /** Still on its way to detaching: `nohup` or `setsid` itself, seen before it has done so. */
    private fun detaching(pid: Int): Boolean = runCatching {
        File("/proc/$pid/cmdline").readText().split('\u0000').take(2).any { it.substringAfterLast('/') in setOf("nohup", "setsid") }
    }.getOrDefault(false)

    /** Every process whose state this uid may read. */
    private fun processes(marker: String, session: Int?): List<Seen> {
        val wanted = "$MARKER=$marker"
        return (File("/proc").list() ?: emptyArray()).mapNotNull { name ->
            val pid = name.toIntOrNull() ?: return@mapNotNull null
            val s = stat(name) ?: return@mapNotNull null
            if (s.state == "Z") return@mapNotNull null
            val marked = runCatching { File("/proc/$pid/environ").readText().split('\u0000').contains(wanted) }.getOrDefault(false)
            Seen(pid, s.group, marked, (session != null && s.session != session) || ignoresHangup(pid) || detaching(pid))
        }
    }

    /** Kills the call's processes until none is left (a fork may race the first pass); detached ones stay. */
    private fun killTree(marker: String, session: Int?, kill: (Int) -> Unit) {
        val mine = stat("self")?.group
        val groups = HashSet<Int>()
        repeat(20) {
            val all = processes(marker, session)
            all.filter { it.marked && !it.detached && it.group != mine }.forEach { groups.add(it.group) }
            val doomed = all.filter { !it.detached && (it.marked || it.group in groups) }
            if (doomed.isEmpty()) return
            doomed.forEach { runCatching { kill(it.pid) } }
            Thread.sleep(10)
        }
    }
}

package kr.kivilab.appbot

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * One shell call as one process tree (no Android types, so the JVM unit tests run it): stdin closed, stdout and stderr drained and capped,
 * and nothing the call started survives it. The tree is found by a per-call marker in the environment and by the call's own process group
 * (`setsid`, when the system has one), so the time limit and the end of the call kill background jobs and pipelines too.
 */
object ShellProcess {
    const val MARKER = "WKSH_CALL"
    const val CAP_BYTES = 64 * 1024

    class Result(val exitCode: Int, val timedOut: Boolean, val stdout: String, val stdoutTruncated: Boolean,
                 val stderr: String, val stderrTruncated: Boolean)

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

    /** Runs [argv] in [dir]; [env] entries override the inherited environment and a null value removes one. */
    fun run(argv: List<String>, dir: File, env: Map<String, String?>, timeoutMs: Long, kill: (Int) -> Unit): Result {
        val marker = UUID.randomUUID().toString()
        val builder = ProcessBuilder(SETSID?.let { listOf(it) + argv } ?: argv).directory(dir)
        for ((k, v) in env) if (v == null) builder.environment().remove(k) else builder.environment()[k] = v
        builder.environment()[MARKER] = marker
        val process = builder.start()
        val out = Capture(process.inputStream)
        val err = Capture(process.errorStream)
        var finished = false
        try {
            runCatching { process.outputStream.close() } // no stdin for this tool
            out.start(); err.start()
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            killTree(marker, kill)
            if (!finished) process.destroyForcibly()
        }
        out.join(2000); err.join(2000)
        val (stdout, outCut) = out.text()
        val (stderr, errCut) = err.text()
        val exit = if (finished) process.exitValue() else -1
        return Result(exit, !finished, stdout, outCut, stderr, errCut)
    }

    /** (process group, has the marker) of every process whose state this uid may read. */
    private fun processes(marker: String): List<Triple<Int, Int, Boolean>> {
        val wanted = "$MARKER=$marker"
        return (File("/proc").list() ?: emptyArray()).mapNotNull { name ->
            val pid = name.toIntOrNull() ?: return@mapNotNull null
            val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return@mapNotNull null
            // "pid (comm) state ppid pgrp ...": comm may hold spaces and parentheses, so read after the last one.
            val fields = stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')
            val group = fields.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            if (fields[0] == "Z") return@mapNotNull null
            val marked = runCatching { File("/proc/$pid/environ").readText().split('\u0000').contains(wanted) }.getOrDefault(false)
            Triple(pid, group, marked)
        }
    }

    private fun ownGroup(): Int = runCatching {
        val stat = File("/proc/self/stat").readText()
        stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')[2].toInt()
    }.getOrDefault(-1)

    /** Kills the call's processes until none is left (a fork may race the first pass). */
    internal fun killTree(marker: String, kill: (Int) -> Unit) {
        val mine = ownGroup()
        val groups = HashSet<Int>()
        repeat(20) {
            val all = processes(marker)
            all.filter { it.third && it.second != mine }.forEach { groups.add(it.second) }
            val doomed = all.filter { it.third || it.second in groups }
            if (doomed.isEmpty()) return
            doomed.forEach { runCatching { kill(it.first) } }
            Thread.sleep(10)
        }
    }
}

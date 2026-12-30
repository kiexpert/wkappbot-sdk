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
 * own session) or a `nohup` job (marked by the app's `nohup`, [KEEP]: an Android app ignores SIGHUP anyway, so the signal tells nothing). The tree is found by a per-call marker in the environment and by the call's own process
 * group (`setsid`, when the system has one). [collect] is the one place a command's output is gathered, also for python3 and node.
 */
object ShellProcess {
    const val MARKER = "WKSH_CALL"
    const val KEEP = "WKSH_KEEP=1"
    const val CAP_BYTES = 64 * 1024
    private const val DRAIN_MS = 2000L
    /** How long a process still on its way (mid-exec, or a forked shell that has not exec'd) is looked at again before the cleanup ends. */
    private const val SETTLE_MS = 500L
    private const val KILL_MS = 1000L

    /** The parts of /proc the cleanup reads; the tests give their own. */
    internal interface Proc {
        fun pids(): List<Int>
        fun read(pid: Int, file: String): String?
    }

    private object SystemProc : Proc {
        override fun pids() = (File("/proc").list() ?: emptyArray()).mapNotNull { it.toIntOrNull() }
        override fun read(pid: Int, file: String) = runCatching { File("/proc/$pid/$file").readText() }.getOrNull()
    }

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
        fun bytes(): Pair<ByteArray, Boolean> = synchronized(kept) { kept.toByteArray() to truncated }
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
     * job) is not waited for, and its later output is still drained so that it never blocks. With [exact], a stream that is
     * not UTF-8 also comes as its bytes (`stdoutBase64`, `stderrBase64`), since its text has characters replaced.
     */
    fun collect(process: Process, timeoutMs: Long, exact: Boolean = false, end: () -> Unit = {}): JSONObject {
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
        val (outBytes, outCut) = out.bytes()
        val (errBytes, errCut) = err.bytes()
        val stdout = String(outBytes, Charsets.UTF_8)
        val stderr = String(errBytes, Charsets.UTF_8)
        val exit = if (finished) process.exitValue() else -1
        return JSONObject()
            .put("ok", finished && exit == 0)
            .put("exitCode", exit)
            .put("timedOut", !finished)
            .put("stdout", stdout).put("stdoutTruncated", outCut)
            .put("stderr", stderr).put("stderrTruncated", errCut)
            .also { answer ->
                fun keep(key: String, text: String, bytes: ByteArray) {
                    if (exact && !text.toByteArray(Charsets.UTF_8).contentEquals(bytes))
                        answer.put(key, java.util.Base64.getEncoder().encodeToString(bytes))
                }
                keep("stdoutBase64", stdout, outBytes)
                keep("stderrBase64", stderr, errBytes)
            }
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
    internal fun pidOf(process: Process): Int? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Long).toInt()
    }.recoverCatching {
        process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process)
    }.getOrNull()

    /** Runs [argv] in [dir]; [env] entries override the inherited environment and a null value removes one. */
    fun run(argv: List<String>, dir: File, env: Map<String, String?>, timeoutMs: Long, kill: (Int) -> Unit,
            started: (Process) -> Unit = {}, exact: Boolean = false): JSONObject {
        val marker = UUID.randomUUID().toString()
        val wrapper = SETSID
        val builder = ProcessBuilder(if (wrapper != null) listOf(wrapper) + argv else argv).directory(dir)
        for ((k, v) in env) if (v == null) builder.environment().remove(k) else builder.environment()[k] = v
        builder.environment()[MARKER] = marker
        val process = builder.start()
        started(process)
        // setsid makes the program the leader of a new session, numbered like the program; else the call stays in this app's session
        val own = stat(runCatching { File("/proc/self/stat").readText() }.getOrNull())
        val child = pidOf(process)
        val born = child?.let { stat(runCatching { File("/proc/$it/stat").readText() }.getOrNull())?.started } ?: 0L
        val call = Call(marker, if (wrapper != null) child else own?.session, wrapper != null && child != null, own?.group, child,
            argv.joinToString("") { it + "\u0000" }, born)
        runCatching { process.outputStream.close() } // no stdin for this tool
        return collect(process, timeoutMs, exact) { killTree(call, kill) }
    }

    /** Ends everything a process started elsewhere left running, found by the [MARKER] its environment was given. */
    internal fun endMarked(process: Process, argv: List<String>, marker: String, kill: (Int) -> Unit) {
        val own = stat(runCatching { File("/proc/self/stat").readText() }.getOrNull())
        val child = pidOf(process)
        val born = child?.let { stat(runCatching { File("/proc/$it/stat").readText() }.getOrNull())?.started } ?: Long.MAX_VALUE
        killTree(Call(marker, null, false, own?.group, child, argv.joinToString("") { it + "\u0000" }, born), kill)
    }

    /**
     * One call as the cleanup knows it: [ownSession] says [session] holds this call alone, [child] is the shell's pid, [shellLine]
     * its command line as /proc shows it, [born] its start time.
     */
    internal class Call(val marker: String, val session: Int?, val ownSession: Boolean, val appGroup: Int?, val child: Int?,
                        val shellLine: String, val born: Long)

    private class Stat(val state: String, val parent: Int, val group: Int, val session: Int, val started: Long)

    private fun stat(text: String?): Stat? = runCatching {
        // "pid (comm) state ppid pgrp session ... starttime ...": comm may hold spaces and parentheses, so read after the last one.
        val fields = text!!.substring(text.lastIndexOf(')') + 1).trim().split(' ')
        Stat(fields[0], fields[1].toInt(), fields[2].toInt(), fields[3].toInt(), fields.getOrNull(19)?.toLong() ?: Long.MAX_VALUE)
    }.getOrNull()

    private class Seen(val pid: Int, val parent: Int, val group: Int, val session: Int, val started: Long, val marked: Boolean,
                       val detached: Boolean, val blank: Boolean, val shellCopy: Boolean)

    /**
     * One process, or null when it is gone. The order of the reads matters: a job may detach between them. The command line comes
     * first: while it still names `nohup` or `setsid` the job is on its way; once it shows the job's own program, the marker and the
     * session read after it are already the new ones. A process in the middle of `exec` reads as empty: that says nothing about it.
     */
    private fun look(proc: Proc, pid: Int, call: Call): Seen? {
        val rawLine = proc.read(pid, "cmdline")
        val rawEnv = proc.read(pid, "environ")
        val s = stat(proc.read(pid, "stat")) ?: return null
        if (s.state == "Z") return null
        val line = rawLine.orEmpty()
        val env = rawEnv.orEmpty().split('\u0000')
        val detaching = line.split('\u0000').take(2).any { it.substringAfterLast('/') in setOf("nohup", "setsid") }
        val detached = detaching || KEEP in env || (call.session != null && s.session != call.session)
        return Seen(pid, s.parent, s.group, s.session, s.started, "$MARKER=${call.marker}" in env, detached,
            rawLine == "" || rawEnv == "", pid != call.child && line == call.shellLine)
    }

    /** Kills the call's processes until two looks in a row find none (a fork or an exec may race one); detached ones stay. */
    internal fun killTree(call: Call, kill: (Int) -> Unit, proc: Proc = SystemProc) {
        val groups = HashSet<Int>()
        val start = System.nanoTime()
        fun since() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        var clean = 0
        do {
            val all = proc.pids().mapNotNull { look(proc, it, call) }
            val parents = all.mapTo(HashSet()) { it.parent }
            fun member(p: Seen) = p.marked || (call.ownSession && p.session == call.session)
            all.filter { member(it) && !it.detached && it.group != call.appGroup }.forEach { groups.add(it.group) }
            // still on their way, so not to be judged yet: anything born in this call that reads empty, and a forked shell
            // without children, which may be about to exec `setsid` or `nohup`
            val settling = if (since() >= SETTLE_MS) emptyList() else all.filter {
                !it.detached && it.started >= call.born && (it.blank || (it.shellCopy && it.pid !in parents))
            }
            val doomed = all.filter { !it.detached && (member(it) || it.group in groups) && it !in settling }
            clean = if (doomed.isEmpty() && settling.isEmpty()) clean + 1 else 0
            if (clean == 2) return
            doomed.forEach { runCatching { kill(it.pid) } }
            Thread.sleep(10)
        } while (since() < KILL_MS)
    }
}

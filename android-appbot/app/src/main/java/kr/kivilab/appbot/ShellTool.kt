package kr.kivilab.appbot

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * wkappbot_cli "sh <cmd>" (owner 2026-12-08 parity item 2): runs one command through the device's
 * own /system/bin/sh (toybox-backed on current Android), as the app's own uid -- the app sandbox
 * already bounds what that uid can touch; this adds no new privilege, only a shell-shaped way to
 * use what a11y_* already implicitly has. 10s timeout, 64 KiB cap per stream, every call logged
 * (the command text, never its output).
 */
object ShellTool {
    private const val TIMEOUT_SEC = 10L
    private const val CAP_BYTES = 64 * 1024

    private fun readCapped(stream: InputStream, cap: Int): Pair<String, Boolean> {
        val buf = ByteArray(cap)
        var total = 0
        while (total < cap) {
            val n = stream.read(buf, total, cap - total)
            if (n < 0) break
            total += n
        }
        // Anything still unread beyond the cap is drained and discarded so the child process never
        // blocks on a full pipe while we have already stopped reading into our buffer.
        val truncated = stream.read() != -1
        if (truncated) { val drain = ByteArray(8192); while (stream.read(drain) >= 0) {} }
        return String(buf, 0, total, Charsets.UTF_8) to truncated
    }

    /** [prefix] is fixed host text run before [cmd] (the exec bash shim); only [cmd] is logged and was seen by the harness. */
    fun run(ctx: Context, cmd: String, dir: java.io.File = ctx.filesDir, prefix: String = "", timeoutSec: Long = TIMEOUT_SEC,
            env: Map<String, String> = emptyMap()): String {
        if (cmd.isBlank()) return JSONObject().put("ok", false).put("error", "usage: sh <command>").toString()
        Log.i("AppBotShell", "wkappbot_cli sh: $cmd")
        val process = try {
            ProcessBuilder("/system/bin/sh", "-c", prefix + cmd)
                .directory(dir)
                .redirectErrorStream(false)
                .apply { environment().putAll(env) }
                .start()
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "could not start shell: ${e.message}").toString()
        }
        process.outputStream.close() // no stdin for this tool
        return collect(process, timeoutSec).toString()
    }

    /**
     * Process.waitFor(time, unit) looks only every 100 ms on Android, which would hide what a waiting python3 saves;
     * this looks after 1 ms and then less often, up to every 10 ms.
     */
    fun waitForExit(process: Process, timeoutSec: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
        var pause = 1L
        while (process.isAlive) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(pause)
            pause = minOf(pause * 2, 10L)
        }
        return true
    }

    /** Waits for a started process (its stdin already closed) and gives the capped result. */
    fun collect(process: Process, timeoutSec: Long): JSONObject {
        val stdoutHolder = arrayOf("" to false)
        val stderrHolder = arrayOf("" to false)
        val outThread = Thread { stdoutHolder[0] = readCapped(process.inputStream, CAP_BYTES) }
        val errThread = Thread { stderrHolder[0] = readCapped(process.errorStream, CAP_BYTES) }
        outThread.start(); errThread.start()
        val finished = waitForExit(process, timeoutSec)
        if (!finished) process.destroyForcibly()
        outThread.join(2000); errThread.join(2000)
        val (stdout, outTrunc) = stdoutHolder[0]
        val (stderr, errTrunc) = stderrHolder[0]
        val exit = if (finished) process.exitValue() else -1
        val timedOut = !finished
        return JSONObject()
            .put("ok", finished && exit == 0)
            .put("exitCode", exit)
            .put("timedOut", timedOut)
            .put("stdout", stdout).put("stdoutTruncated", outTrunc)
            .put("stderr", stderr).put("stderrTruncated", errTrunc)
    }
}

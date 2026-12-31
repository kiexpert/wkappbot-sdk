package kr.kivilab.appbot

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * wkappbot_cli "sh <cmd>" (owner 2026-12-08 parity item 2) and the shell under "exec bash -c": one command in one process tree, as the app's
 * own uid -- the app sandbox already bounds what that uid can touch; this adds no new privilege, only a shell-shaped way to use what a11y_*
 * already implicitly has. "sh" runs on the device's /system/bin/sh with a 10s limit; "exec" runs on the shell [shell] chose. 64 KiB cap per
 * stream, every call logged (the command text, never its output).
 */
object ShellTool {
    private const val TIMEOUT_SEC = 10L

    @Volatile private var chosen: PhoneShell.Choice? = null

    private fun kill(pid: Int) = android.os.Process.killProcess(pid)

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libwksh.so")

    private fun path(ctx: Context, inherited: String?): String {
        val shipped = ctx.applicationInfo.nativeLibraryDir
        return PhoneShell.path(PhoneShell.linkPrograms(File(ctx.filesDir, "shell-bin"), File(shipped)), inherited, shipped)
    }

    private fun environment(ctx: Context, shellPath: String, inherited: String? = null) =
        PhoneShell.environment(ExecTool.home(ctx.filesDir), ctx.cacheDir, path(ctx, inherited ?: System.getenv("PATH")), shellPath)

    /**
     * What a command-line agent the app starts (agy) gets: exec's own PATH, SHELL and TMPDIR, plus `bash` and `wkappbot`
     * in that PATH. Not the python3 / node folder: exec has the harness read the code they run, and an agent's own shell
     * would not. `wkappbot` is only the bridge to [CliBroker] (read-only skill catalogue verbs), not an interpreter.
     */
    fun childEnvironment(ctx: Context): Map<String, String?> {
        val shell = shell(ctx)
        val env = environment(ctx, shell.path)
        PhoneShell.linkShell(File(ctx.filesDir, "shell-bin"), shell.path)
        // A command-line agent the app starts never carries the Owner Git token variables.
        return ExecGhAuth.processEnvironment(env + CliBroker.environment(ctx) + HippoBroker.environment(ctx))
    }

    /** The exec shell of this app start; the first caller runs the self-check (McpServer does so when it starts). */
    fun shell(ctx: Context): PhoneShell.Choice = chosen ?: synchronized(this) {
        chosen ?: PhoneShell.choose(Build.VERSION.SDK_INT, binary(ctx)) { file ->
            PhoneShell.selfCheck(file, ctx.cacheDir, environment(ctx, file.path), ::kill)
        }.also {
            chosen = it
            Log.i("AppBotShell", "exec shell: ${it.name}${it.reason?.let { r -> " ($r)" }.orEmpty()}")
        }
    }

    /** What core_status reports. */
    fun status(ctx: Context): JSONObject = shell(ctx).let { JSONObject().put("name", it.name).put("reason", it.reason ?: JSONObject.NULL) }

    /** [prefix] is fixed host text run before [cmd] (the exec bash shim); only [cmd] is logged and was seen by the harness. */
    fun run(ctx: Context, cmd: String, dir: File = ctx.filesDir, prefix: String = "", timeoutSec: Long = TIMEOUT_SEC,
            shell: PhoneShell.Choice? = null, runtimes: Map<String, String> = emptyMap(), exact: Boolean = false,
            started: (Process) -> Unit = {}): String {
        if (cmd.isBlank()) return JSONObject().put("ok", false).put("error", "usage: sh <command>").toString()
        Log.i("AppBotShell", "wkappbot_cli sh: $cmd")
        val path = shell?.path ?: PhoneShell.SYSTEM_PATH
        // "sh" keeps the app's own environment but for HOME and `nohup`; exec adds python3 and node ([runtimes]) under its own HOME and TMPDIR.
        // Both get WKAPPBOT_CLI_SOCKET: the `wkappbot` link in PATH talks to CliBroker (read-only skill catalogue verbs).
        // No shell ever gets GH_TOKEN / GITHUB_TOKEN: both are removed from the child's environment ([ExecGhAuth.processEnvironment]).
        val base: Map<String, String?> = (if (shell == null) mapOf("HOME" to ExecTool.home(ctx.filesDir).path, "PATH" to path(ctx, System.getenv("PATH"))) else runtimes + environment(ctx, path, runtimes["PATH"])) + CliBroker.environment(ctx) + HippoBroker.environment(ctx)
        val env = ExecGhAuth.processEnvironment(base)
        return try {
            ShellProcess.run(listOf(path, "-c", prefix + cmd), dir, env, timeoutSec * 1000, ::kill, started, exact).toString()
        } catch (e: java.io.IOException) {
            JSONObject().put("ok", false).put("error", "could not start shell: ${e.message}").toString()
        } finally {
            HippoCallers.release(env[HippoBroker.TOKEN])
        }
    }

    /**
     * Runs one program with its arguments directly ([program] is an absolute path: a bundled tool's link in runtimes/bin),
     * under exec's environment: the same HOME, TMPDIR, PATH (runtimes/bin first), work folder and timeout. Nothing is
     * logged here: the caller writes the audit line (the subcommand summary only, never an argument value).
     *
     * [ghToken] is the one secret this launcher accepts, and only the bundled gh caller passes it ([ExecTool.runBundled]):
     * the child holds a placeholder and the token is added to its requests outside it ([ExecGhSocket]). Every other launch leaves
     * it null and has GH_TOKEN / GITHUB_TOKEN removed ([ExecGhAuth.ghEnvironment]).
     */
    fun runProgram(ctx: Context, program: String, args: List<String>, dir: File, timeoutSec: Long = TIMEOUT_SEC,
                   started: (Process) -> Unit = {}, ghToken: String? = null): String {
        val shell = shell(ctx)
        val runtimes = runCatching { RuntimeHost.environment(ctx, dir) }.getOrDefault(emptyMap())
        val base: Map<String, String?> = runtimes + environment(ctx, shell.path, runtimes["PATH"]) + CliBroker.environment(ctx) + HippoBroker.environment(ctx)
        var env = ExecGhAuth.ghEnvironment(base, ghToken?.let { ExecGhAuth.PLACEHOLDER })
        val private = ghToken?.let { File(ctx.cacheDir, "gh-" + java.util.UUID.randomUUID()) }
        if (private != null) env = ExecGhHome.isolate(env, private)
        var socket: ExecGhSocket? = null
        return try {
            if (ghToken != null) socket = ExecGhSocket(ghToken, private!!.apply { mkdirs() }, !ExecGhAuth.writes(args)).also { ExecGhHome.point(private, it.path) }
            val out = ShellProcess.run(listOf(program) + args, dir, env, timeoutSec * 1000, ::kill, { child ->
                socket?.expect(ShellProcess.pidOf(child))
                started(child)
            })
            (if (ghToken != null) ExecGhAuth.mask(out, ghToken) else out).toString()
        } catch (e: java.io.IOException) {
            JSONObject().put("ok", false).put("error", "could not start ${program.substringAfterLast('/')}: ${e.message}").toString()
        } finally {
            socket?.close()
            private?.deleteRecursively()
            HippoCallers.release(base[HippoBroker.TOKEN])
        }
    }

    fun waitForExit(process: Process, timeoutSec: Long): Boolean = ShellProcess.waitForExit(process, timeoutSec * 1000)

    /** Waits for a started process (its stdin already closed) and gives the capped result. */
    fun collect(process: Process, timeoutSec: Long): JSONObject = ShellProcess.collect(process, timeoutSec * 1000)
}

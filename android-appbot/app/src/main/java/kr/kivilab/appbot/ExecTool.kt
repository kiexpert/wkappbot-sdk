package kr.kivilab.appbot

import android.content.Context
import android.os.Environment
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * `wkappbot_cli ["exec", "bash", "-c", "<command>"]`: the owner's "run bash on the phone" order (2026-12-10).
 *
 * - bash / sh run on the APK's own shell (libwksh.so) when [ShellTool.shell] chose it, else on the device's /system/bin/sh; the answer's
 *   `shell` says which one ran (`shellReason` why not the APK's). `bash` is a shell function defined for the call (the app cannot execve a
 *   file it writes into its own data dir on current Android, so a PATH shim file would not run) that hands its arguments to the same shell.
 * - The work folder is Documents when this build can write it (the direct build with all-files access), else `work` in the app's own
 *   files folder; the answer always says which one it used (`workDir`). HOME is [home] and TMPDIR the app's cache, on either shell.
 * - EVERY command line passes the harness first (CoreCommandGate on the exact command text, in McpServer.runCli); a refused command never starts.
 * - Only `-c <command text>` is accepted. A script FILE would hide its content from the harness, so it is refused rather than run unseen.
 * - `python3 -c <code>` and `node -e <code>` run in the runtimes packaged in the APK (RuntimeHost), directly or inside
 *   `exec bash -c`. A script file runs only as the exact text that was read once and judged by the harness.
 * - pwsh / npm / npx are not installed on the phone: they answer unsupported, they never fall through to an app launch.
 * - Any other `exec <package-or-label>` is still the app launcher (unchanged).
 */
object ExecTool {
    sealed class Parsed {
        class Run(val command: String) : Parsed()
        class Refuse(val message: String) : Parsed()
        class Code(val runtime: Runtime, val code: String) : Parsed()
        class Script(val runtime: Runtime, val path: String) : Parsed()
    }

    private val SHELLS = setOf("bash", "sh")
    private val RUNTIMES = mapOf("python3" to Runtime.PYTHON, "python" to Runtime.PYTHON, "node" to Runtime.NODE)
    private val NOT_INSTALLED = setOf("pwsh", "powershell", "py", "npm", "npx")
    const val TIMEOUT_SEC = 30L
    /** The harness judges at most this much text (CoreCommandGate), so a longer script file cannot be judged. */
    const val MAX_SCRIPT_BYTES = 8192

    /** The shell function that stands in for a `bash` binary inside the command on /system/bin/sh. */
    const val SHIM = "bash() { /system/bin/sh \"\$@\"; }; "

    /** null: not an interpreter call (an app launch or something else); otherwise run it or refuse it with a message. */
    fun parse(argv: List<String>): Parsed? {
        if (argv.size < 2 || !argv[0].equals("exec", ignoreCase = true)) return null
        val interp = argv[1].lowercase()
        if (interp in NOT_INSTALLED) return Parsed.Refuse("exec $interp: $interp is not installed on the phone yet (supported now: exec bash -c, python3 -c, node -e); nothing was run")
        RUNTIMES[interp]?.let { return parseRuntime(it, argv.drop(2)) }
        if (interp !in SHELLS) return null
        val rest = argv.drop(2)
        if (rest.firstOrNull() != "-c") return Parsed.Refuse("usage: exec bash -c \"<command>\" (a script file is refused: its content would skip the harness; pass the text with -c)")
        val cmd = rest.drop(1).joinToString(" ")
        if (cmd.isBlank()) return Parsed.Refuse("usage: exec bash -c \"<command>\"")
        return Parsed.Run(cmd)
    }

    private fun flags(runtime: Runtime) = if (runtime == Runtime.PYTHON) listOf("-c") else listOf("-e", "--eval")

    private fun parseRuntime(runtime: Runtime, rest: List<String>): Parsed {
        val flag = flags(runtime).first()
        val usage = "usage: exec ${runtime.command} $flag \"<code>\" or exec ${runtime.command} <script file>; nothing was run"
        val first = rest.firstOrNull() ?: return Parsed.Refuse(usage)
        if (first in flags(runtime)) {
            val code = rest.drop(1).joinToString(" ")
            return if (code.isBlank()) Parsed.Refuse(usage) else Parsed.Code(runtime, code)
        }
        return if (first.startsWith("-") || rest.size != 1) Parsed.Refuse(usage) else Parsed.Script(runtime, first)
    }

    /**
     * Reads a script file ONCE; the returned text is both what the harness judges and what runs, so a file changed in
     * between changes nothing. Too long, unreadable or not UTF-8 text is refused.
     */
    fun load(script: Parsed.Script, workDir: File, appData: File? = null, home: File? = null): Parsed {
        fun refuse(why: String) = Parsed.Refuse("exec ${script.runtime.command}: $why; nothing was run")
        val file = File(script.path).let { if (it.isAbsolute) it else File(workDir, script.path) }
        // the app's own data (tokens live there) is not a script: its text would come back in the answer
        fun inside(folder: File) = file.canonicalPath.startsWith(folder.canonicalPath + File.separator)
        if (appData != null && inside(appData) && !inside(workDir) && !(home != null && inside(home))) return refuse("the app's private files are not scripts")
        if (!file.isFile) return refuse("no such script file")
        val buffer = ByteArray(MAX_SCRIPT_BYTES + 1)
        var size = 0
        try {
            file.inputStream().use { input ->
                while (size < buffer.size) {
                    val n = input.read(buffer, size, buffer.size - size)
                    if (n < 0) break
                    size += n
                }
            }
        } catch (_: java.io.IOException) {
            return refuse("the script file could not be read")
        }
        if (size > MAX_SCRIPT_BYTES) return refuse("the script is longer than $MAX_SCRIPT_BYTES bytes, more than the harness can judge")
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buffer, 0, size)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            return refuse("the script is not UTF-8 text")
        }
        if (text.isBlank() || '\u0000' in text) return refuse("the script is empty or not text")
        return Parsed.Code(script.runtime, text)
    }

    /** The argv the harness judges for runtime code: the full code text, whether it came from -c / -e or a file. */
    fun guardedArgv(code: Parsed.Code): List<String> = listOf("exec", code.runtime.command, flags(code.runtime).first(), code.code)

    /** Documents when this build can write it, else `work` under the app's files folder (the same rule as runtimes/wkplaces.c). */
    fun workDir(ctx: Context): File {
        val docs = runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS) }.getOrNull()
        return pickWorkDir(docs, ctx.filesDir)
    }

    fun pickWorkDir(documents: File?, files: File): File =
        if (documents != null && documents.isDirectory && documents.canWrite()) documents
        else File(files, "work").apply { mkdirs() }

    /** HOME of everything a command starts (shell, python3, node): the user's own folder under files/work, whatever the work folder is. */
    fun home(files: File): File = File(files, "work/home").apply { mkdirs() }

    /** Runs an already harness-approved command; the answer is ShellTool's JSON plus `workDir`, `shell` and, on /system/bin/sh, `shellReason`. */
    fun run(ctx: Context, command: String, exact: Boolean = false, started: (Process) -> Unit = {}): String {
        val shell = ShellTool.shell(ctx)
        val dir = workDir(ctx)
        // a failed unpack only means python3 and node are missing inside this shell
        val runtimes = runCatching { RuntimeHost.environment(ctx, dir) }.getOrDefault(emptyMap())
        val out = ShellTool.run(ctx, command, dir = dir, prefix = if (shell.isWksh) PhoneShell.shim(shell.path) else SHIM,
            timeoutSec = TIMEOUT_SEC, shell = shell, runtimes = runtimes, exact = exact, started = started)
        return runCatching {
            val answer = JSONObject(out).put("workDir", dir.path).put("shell", shell.name)
            shell.reason?.let { answer.put("shellReason", it) }
            answer.toString()
        }.getOrDefault(out)
    }

    /** Runs already harness-approved python / node code. */
    fun run(ctx: Context, code: Parsed.Code): JSONObject {
        val dir = workDir(ctx)
        Log.i("AppBotShell", "wkappbot_cli ${code.runtime.command}: ${code.code.length} characters")
        return RuntimeHost.execute(ctx, code.runtime, code.code, dir, TIMEOUT_SEC).put("workDir", dir.path)
    }
}

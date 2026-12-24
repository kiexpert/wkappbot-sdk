package kr.kivilab.appbot

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import java.io.File

/**
 * `wkappbot_cli ["exec", "bash", "-c", "<command>"]`: the owner's "run bash on the phone" order (2026-12-10).
 *
 * - bash / sh run on the APK's own shell (libwksh.so) when [ShellTool.shell] chose it, else on the device's /system/bin/sh; the answer's
 *   `shell` says which one ran (`shellReason` why not the APK's). `bash` is a shell function defined for the call (the app cannot execve a
 *   file it writes into its own data dir on current Android, so a PATH shim file would not run) that hands its arguments to the same shell.
 * - With the APK's shell the work folder is the app's own files folder. With /system/bin/sh it is Documents when this build can write it (the
 *   direct build with all-files access), else the files folder. The answer always says which one it used (`workDir`).
 * - EVERY command line passes the harness first (CoreCommandGate on the exact command text, in McpServer.runCli); a refused command never starts.
 * - Only `-c <command text>` is accepted. A script FILE would hide its content from the harness, so it is refused rather than run unseen.
 * - python / pwsh / npm / node are not installed on the phone: they answer unsupported, they never fall through to an app launch.
 * - Any other `exec <package-or-label>` is still the app launcher (unchanged).
 */
object ExecTool {
    sealed class Parsed {
        class Run(val command: String) : Parsed()
        class Refuse(val message: String) : Parsed()
    }

    private val SHELLS = setOf("bash", "sh")
    private val NOT_INSTALLED = setOf("pwsh", "powershell", "python", "python3", "py", "npm", "node", "npx")
    const val TIMEOUT_SEC = 30L

    /** The shell function that stands in for a `bash` binary inside the command on /system/bin/sh. */
    const val SHIM = "bash() { /system/bin/sh \"\$@\"; }; "

    /** null: not an interpreter call (an app launch or something else); otherwise run it or refuse it with a message. */
    fun parse(argv: List<String>): Parsed? {
        if (argv.size < 2 || !argv[0].equals("exec", ignoreCase = true)) return null
        val interp = argv[1].lowercase()
        if (interp in NOT_INSTALLED) return Parsed.Refuse("exec $interp: $interp is not installed on the phone yet (supported now: exec bash -c \"<command>\"); nothing was run")
        if (interp !in SHELLS) return null
        val rest = argv.drop(2)
        if (rest.firstOrNull() != "-c") return Parsed.Refuse("usage: exec bash -c \"<command>\" (a script file is refused: its content would skip the harness; pass the text with -c)")
        val cmd = rest.drop(1).joinToString(" ")
        if (cmd.isBlank()) return Parsed.Refuse("usage: exec bash -c \"<command>\"")
        return Parsed.Run(cmd)
    }

    /** Documents when this build can write it, else the app's own files folder. */
    fun workDir(ctx: Context): File {
        val docs = runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS) }.getOrNull()
        return if (docs != null && docs.isDirectory && docs.canWrite()) docs else ctx.filesDir
    }

    /** Runs an already harness-approved command; the answer is ShellTool's JSON plus `workDir`, `shell` and, on /system/bin/sh, `shellReason`. */
    fun run(ctx: Context, command: String): String {
        val shell = ShellTool.shell(ctx)
        val dir = if (shell.isWksh) ctx.filesDir else workDir(ctx)
        val out = ShellTool.run(ctx, command, dir = dir, prefix = if (shell.isWksh) PhoneShell.shim(shell.path) else SHIM, timeoutSec = TIMEOUT_SEC, shell = shell)
        return runCatching {
            val answer = JSONObject(out).put("workDir", dir.path).put("shell", shell.name)
            shell.reason?.let { answer.put("shellReason", it) }
            answer.toString()
        }.getOrDefault(out)
    }
}

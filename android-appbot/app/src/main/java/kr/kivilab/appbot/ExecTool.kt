package kr.kivilab.appbot

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * `wkappbot_cli ["exec", "bash", "-c", "<command>"]`: the owner's "run bash on the phone" order (2026-12-10).
 *
 * - bash / sh run on the APK's own shell (libwksh.so) when [ShellTool.shell] chose it, else on the device's /system/bin/sh; the answer's
 *   `shell` says which one ran (`shellReason` why not the APK's). `bash` is a shell function defined for the call (the app cannot execve a
 *   file it writes into its own data dir on current Android, so a PATH shim file would not run) that hands its arguments to the same shell.
 * - The default work folder is `work` under HOME, a private folder of the app; the answer always says which folder it used (`workDir`).
 *   Documents is reached only when a command names it. HOME is [home] and TMPDIR the app's cache, on either shell.
 * - EVERY command line passes the harness first (CoreCommandGate on the exact command text, in McpServer.runCli); a refused command never starts.
 * - Only `-c <command text>` is accepted. A script FILE would hide its content from the harness, so it is refused rather than run unseen.
 * - `python3 -c <code>` and `node -e <code>` run in the runtimes packaged in the APK (RuntimeHost), directly or inside
 *   `exec bash -c`. A script file (`exec node FILE ARGS`) runs only as the exact text that was read once and judged by the
 *   harness, with its arguments judged on the same command line. A file named inside `exec bash -c` is not read by the
 *   harness, so the launchers refuse it there.
 * - pwsh / npm / npx are not installed on the phone: they answer unsupported, they never fall through to an app launch.
 * - `exec gh [args...]`: the bundled GitHub CLI (`runtimes/bin/gh` -> `libwkguard.sh.so` -> `libwkt_gh.so`) is looked up
 *   before `$HOME/bin` and `$HOME/.local/bin` ([DIRECT_BUNDLED], [bin]). The harness judges the line as a plain `gh ...`
 *   command (the gh risk floor, [CoreCommandGate.ghRefusal]) before it runs; the audit line names the subcommand only.
 *   The saved Owner Git token is added to the requests of the gh child, and only of it, outside that process
 *   ([ExecGhAuth], [OwnerGitWorkspace.execGhAuth]); no shell, python3, node or other program gets either variable.
 *   `gh auth token` / `--show-token` / `git-credential` and the auth subcommands that write a credential to disk are
 *   refused before the token is resolved ([ExecGhAuth.argsRefusal]).
 * - `exec wkhippo [args...]`: the bundled read-only session reader (`runtimes/bin/wkhippo` -> `libwkhippo.so`, the
 *   phone's stand-in for the desktop PowerShell wkhippo, [HippoBroker]): `help`, `stats`, `list`, `search` over the
 *   app's own recorded session files, and nothing else. It is judged as a plain `wkhippo ...` line like gh; no token,
 *   no sign-in, no write.
 * - `exec <tool> [args...]` for the other bundled tools (rg, jq, kubectl, ssh, ...): the same road, with no token.
 * - Any other `exec <name> [args...]`: a program the user put in `$HOME/bin` (then `$HOME/.local/bin`) runs when one
 *   is there — `<name>.wasm` with the packaged node and the WASI shim (`wasm/run_wasi_shim.js`), else `<name>.js` /
 *   `<name>.mjs` through the node script road above ([bin]). Only a single name is looked up (letters, digits, `.`,
 *   `_`, `-`); a path is refused. With no such file it is still the app launcher (`exec <package-or-label>`), unchanged.
 */
object ExecTool {
    sealed class Parsed {
        class Run(val command: String) : Parsed()
        class Refuse(val message: String) : Parsed()
        /**
         * [args] and [file] are set only for a script file: its arguments and its absolute path (what __filename names).
         * [modules]: the local files a node script requires, each judged on its own and run from the judged bytes.
         */
        class Code(val runtime: Runtime, val code: String, val args: List<String> = emptyList(), val file: String? = null,
                   val modules: List<ExecModules.Module> = emptyList()) : Parsed()
        class Script(val runtime: Runtime, val path: String, val args: List<String> = emptyList()) : Parsed()
        /**
         * A `<name>.wasm` program from `$HOME/bin` or `$HOME/.local/bin`: [args] the guest's arguments, [sha256] the first 12 hex of the module's
         * digest (for the audit line), [code] the node program the harness judges and runs (the WASI shim + one call).
         */
        class Wasm(val name: String, val args: List<String>, val sha256: String, val code: String) : Parsed()
        /**
         * A bundled small tool from the APK's runtimes bin ([name], e.g. `gh`; [args] the program's arguments): run by its
         * link in the native library folder through the tool's own guard (runtimes/wkguard-tool.sh).
         */
        class Bundled(val name: String, val args: List<String>) : Parsed() {
            /** Set only by the caller that holds the owner's GitHub approval ([ExecGhAuth.ownerGate]). */
            var withSignIn = false
        }
    }

    private val SHELLS = setOf("bash", "sh")
    private val RUNTIMES = mapOf("python3" to Runtime.PYTHON, "python" to Runtime.PYTHON, "node" to Runtime.NODE)
    private val NOT_INSTALLED = setOf("pwsh", "powershell", "py", "npm", "npx")
    const val TIMEOUT_SEC = 30L
    /** The harness judges at most this much text (CoreCommandGate), so a longer script file cannot be judged. */
    const val MAX_SCRIPT_BYTES = 8192
    /** A name in `$HOME/bin` or `$HOME/.local/bin`: one file name, never a path. */
    private val BIN_NAME = Regex("[A-Za-z0-9._-]+")
    /** Where `exec <name>` looks for a program, in this order: HOME/bin, then the XDG folder HOME/.local/bin. */
    private val BIN_FOLDERS = listOf("bin", ".local/bin")
    private val BIN_EXTS = listOf("wasm", "js", "mjs")
    /**
     * The bundled small tools `exec <name>` runs by name: every link of `runtimes/bin`. Each runs through the same link,
     * and so the same guard, as from a shell's PATH. tools-ci.py fails when a linked name is missing here.
     */
    val DIRECT_BUNDLED: Set<String> = setOf("gh", "wkhippo", "jq", "rg", "yq", "fd", "fzf", "kubectl", "openssl", "ssh", "scp",
        "ssh-keygen", "zip", "less", "xz", "unxz", "xzcat", "zstd", "unzstd", "zstdcat", "sqlite3")
    /** A wasm module larger than this is refused: its digest alone would read the whole file. */
    const val MAX_WASM_BYTES = 16 * 1024 * 1024
    /** The WASI preview1 JS shim, staged from scripts/dictation-native/wasm/run_wasi_shim.js (app/build.gradle.kts). */
    const val WASM_SHIM_ASSET = "wasm/run_wasi_shim.js"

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
        val usage = "usage: exec ${runtime.command} $flag \"<code>\" or exec ${runtime.command} <script file> [arguments]; nothing was run"
        val first = rest.firstOrNull() ?: return Parsed.Refuse(usage)
        if (first in flags(runtime)) {
            val code = rest.drop(1).joinToString(" ")
            return if (code.isBlank()) Parsed.Refuse(usage) else Parsed.Code(runtime, code)
        }
        // A flag before the file would be read as an option of the runtime, so only the file name may come first.
        if (first.startsWith("-")) return Parsed.Refuse(usage)
        val args = rest.drop(1)
        if (args.any { '\u0000' in it || '\u0001' in it }) return Parsed.Refuse("an argument of the script has a control character; nothing was run")
        return Parsed.Script(runtime, first, args)
    }

    /** The one text the launcher receives for the arguments: each one is preceded by ^A, so an empty argument survives. */
    fun encodeArgs(args: List<String>): String = args.joinToString("") { "\u0001$it" }

    /** One file read ONCE: its UTF-8 text, or why it cannot be judged. Shared by the script and by every module it loads. */
    sealed class Read {
        class Text(val text: String) : Read()
        class Refused(val why: String) : Read()
    }

    fun readOnce(file: File, workDir: File, appData: File? = null, home: File? = null): Read {
        // the app's own data (tokens live there) is not a script: its text would come back in the answer
        fun inside(folder: File) = file.canonicalPath.startsWith(folder.canonicalPath + File.separator)
        if (appData != null && inside(appData) && !inside(workDir) && !(home != null && inside(home))) return Read.Refused("the app's private files are not scripts")
        if (!file.isFile) return Read.Refused("no such script file")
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
            return Read.Refused("the script file could not be read")
        }
        if (size > MAX_SCRIPT_BYTES) return Read.Refused("the script is longer than $MAX_SCRIPT_BYTES bytes, more than the harness can judge")
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buffer, 0, size)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            return Read.Refused("the script is not UTF-8 text")
        }
        if (text.isBlank() || '\u0000' in text) return Read.Refused("the script is empty or not text")
        return Read.Text(text)
    }

    /**
     * Reads a script file ONCE; the returned text is both what the harness judges and what runs, so a file changed in
     * between changes nothing. Its local modules (node only) are read the same way; python cannot import a local file here.
     */
    fun load(script: Parsed.Script, workDir: File, appData: File? = null, home: File? = null): Parsed {
        val file = File(script.path).let { if (it.isAbsolute) it else File(workDir, script.path) }
        val read = readOnce(file, workDir, appData, home)
        if (read is Read.Refused) return Parsed.Refuse("exec ${script.runtime.command}: ${read.why}; nothing was run")
        val text = (read as Read.Text).text
        val modules = if (script.runtime != Runtime.NODE) ExecModules.Collected.Ok(emptyList())
            else ExecModules.collect(file.canonicalPath, text, workDir, appData, home)
        return when (modules) {
            is ExecModules.Collected.Refused -> Parsed.Refuse("exec ${script.runtime.command}: ${modules.why}; nothing was run")
            is ExecModules.Collected.Ok -> Parsed.Code(script.runtime, text, script.args, file.canonicalPath, modules.modules)
        }
    }

    /** The argv the harness judges for runtime code: the full code text, then the script's arguments (if any). */
    fun guardedArgv(code: Parsed.Code): List<String> =
        listOf("exec", code.runtime.command, flags(code.runtime).first(), code.code) + code.args

    /** The argv the harness judges for a wasm program in `$HOME/bin` or `$HOME/.local/bin`: the node program it will run (the arguments are in its text). */
    fun guardedWasmArgv(wasm: Parsed.Wasm): List<String> = listOf("exec", Runtime.NODE.command, "-e", wasm.code)

    /**
     * `exec <name> [args...]` for a bundled tool ([bundled]: the names this build ships in runtimes/bin and [DIRECT_BUNDLED]
     * allows), else for a program the user put in `$HOME/bin` or `$HOME/.local/bin` (XDG), called only when [parse] left
     * the name alone (not a shell, a runtime, or a name that is not installed). The order is: bundled tool, then
     * `$HOME/bin` `<name>.wasm` (with [shim], the text of `wasm/run_wasi_shim.js`), `.js`, `.mjs` (through the node
     * script road, [Parsed.Script]); then the same three in `$HOME/.local/bin`; then the app launcher.
     *
     * Only one name is taken: a path (`/`, `\`) or `.`/`..` is refused; a name that is not `[A-Za-z0-9._-]+` is not
     * looked up at all (an app label such as a Korean one stays the app launcher). A link that leaves its bin folder is
     * refused. null when there is no such file: the caller keeps its own fallback (app launch).
     */
    fun bin(argv: List<String>, home: File, bundled: Set<String> = emptySet(), shim: () -> String?): Parsed? {
        if (argv.size < 2 || !argv[0].equals("exec", ignoreCase = true)) return null
        val name = argv[1]
        if ('/' in name || '\\' in name || name == "." || name == ".." || '\u0000' in name)
            return Parsed.Refuse("exec $name: exec looks up one name in \$HOME/bin or \$HOME/.local/bin, not a path; nothing was run")
        // The verbs [parse] owns (shells, runtimes, the names that are not installed) never reach the bin lookup.
        if (name.lowercase() in SHELLS || name.lowercase() in RUNTIMES || name.lowercase() in NOT_INSTALLED) return null
        if (!BIN_NAME.matches(name)) return null
        val args = argv.drop(2)
        // Bundled tool first: a $HOME/bin program of the same name does not shadow it.
        if (name in bundled) {
            if (args.any { '\u0000' in it || '\u0001' in it })
                return Parsed.Refuse("an argument of $name has a control character; nothing was run")
            return Parsed.Bundled(name, args)
        }
        for (dir in BIN_FOLDERS) {
            val folder = File(home, dir)
            val realFolder = runCatching { folder.canonicalFile }.getOrNull() ?: continue
            if (!realFolder.isDirectory) continue
            for (ext in BIN_EXTS) {
                val file = File(folder, "$name.$ext")
                if (!file.isFile) continue
                val real = runCatching { file.canonicalFile }.getOrNull()
                    ?: return Parsed.Refuse("exec $name: $name.$ext cannot be resolved; nothing was run")
                if (real.parentFile != realFolder)
                    return Parsed.Refuse("exec $name: $name.$ext points outside \$HOME/$dir; nothing was run")
                if (args.any { '\u0000' in it || '\u0001' in it })
                    return Parsed.Refuse("an argument of $name has a control character; nothing was run")
                if (ext != "wasm") return Parsed.Script(Runtime.NODE, real.path, args)
                if (real.length() == 0L || real.length() > MAX_WASM_BYTES)
                    return Parsed.Refuse("exec $name: $name.wasm is empty or larger than $MAX_WASM_BYTES bytes; nothing was run")
                val program = shim() ?: return Parsed.Refuse("exec $name: this build has no WASI shim ($WASM_SHIM_ASSET); nothing was run")
                return Parsed.Wasm(name, args, sha256(real).take(12), wasmProgram(program, name, args, dir))
            }
        }
        return null
    }

    /**
     * The command line the harness reads for a bundled tool: its own name and arguments as a plain command (`gh pr list`),
     * never `wkappbot exec gh ...`, so the gh risk floor sees `gh` as the command (as a typed `gh` line does). A word
     * outside the plain set is single-quoted the same way [CoreCommandGate.cliLine] quotes it.
     */
    fun bundledLine(b: Parsed.Bundled): String = (listOf(b.name) + CommandPayload.maskBundled(b.name, b.args)).joinToString(" ") { word ->
        if (word.isNotEmpty() && word.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_-./:" }) word
        else "'" + word.replace("'", "'\\''") + "'"
    }

    /**
     * The audit summary of a bundled call: the tool and its subcommand words only — no option, value, repo or token.
     * `wkhippo`, `kubectl` and `openssl` keep their verb only, and the other tools none: their words are argument values
     * (a search query, a pattern, a host, an SQL text).
     */
    fun bundledSummary(b: Parsed.Bundled): String {
        val words = when (b.name) { "gh" -> 2; "wkhippo", "kubectl", "openssl" -> 1; else -> 0 }
        val sub = b.args.takeWhile { !it.startsWith("-") }.take(words)
            .filter { it.length <= 32 && it.all { c -> c.isLetterOrDigit() || c in "-_" } }
        return (listOf(b.name) + sub).joinToString(" ")
    }

    /** The node program for `<folder>/<name>.wasm` (folder `bin` or `.local/bin` under HOME): the WASI shim text, then one call that runs the file and exits with its code. */
    fun wasmProgram(shim: String, name: String, args: List<String>, folder: String = "bin"): String =
        shim.trimEnd() + "\n;wkWasiRun(process.env.HOME + ${jsText("/$folder/$name.wasm")}, ${jsText(name)}, " +
            "[${args.joinToString(",") { jsText(it) }}])" +
            ".then((c) => { process.exitCode = c }, (e) => { process.stderr.write(\"wk wasm: \" + (e && e.message || e) + \"\\n\"); process.exitCode = 99 });\n"

    /** A JS string literal; the name is [BIN_NAME] and a control character was refused before this. */
    private fun jsText(s: String): String = buildString {
        append('"')
        for (ch in s) when {
            ch == '\\' -> append("\\\\")
            ch == '"' -> append("\\\"")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch < ' ' -> append("\\u%04x".format(ch.code))
            else -> append(ch)
        }
        append('"')
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** The default work folder: a private folder under HOME. Documents is used only when a command names it. */
    fun workDir(ctx: Context): File = pickWorkDir(ctx.filesDir)

    fun pickWorkDir(files: File): File = File(home(files), "work").apply { mkdirs() }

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
        return RuntimeHost.execute(ctx, code.runtime, code.code, dir, TIMEOUT_SEC, code.args, code.file, code.modules).put("workDir", dir.path)
    }

    /**
     * Runs a harness-approved bundled tool (`exec gh ...`): the runtimes bin link (files/runtimes/bin/<name>, a link to the
     * guard in the native library folder) with exec's own HOME, TMPDIR and PATH, in the work folder. The audit line names
     * the tool and its subcommand only — never an option value or a token.
     *
     * For the bundled gh only: a credential dump or credential-writing auth subcommand is refused before anything else;
     * otherwise the saved Owner Git token is resolved (renewing once when due) and passed to THIS child's environment
     * alone ([ShellTool.runProgram] `ghToken`). With no Owner Git sign-in in the build the token is null and gh runs as
     * before; a missing or expired sign-in answers a fixed code instead of running gh without a token.
     */
    fun runBundled(ctx: Context, b: Parsed.Bundled): JSONObject {
        val dir = workDir(ctx)
        val program = RuntimeHost.bundledTool(ctx, b.name)
            ?: return JSONObject().put("ok", false)
                .put("error", "exec ${b.name}: the bundled ${b.name} is not in this build; nothing was run")
        var ghToken: String? = null
        if (b.name == "gh") {
            ExecGhAuth.argsRefusal(b.args)?.let { return ExecGhAuth.credentialAnswer(it) }
            if (!ExecGhAuth.informational(b.args)) if (b.withSignIn && ExecGhAuth.mayCarryToken(b.args)) when (val auth = OwnerGitWorkspace.execGhAuth(ctx)) {
                is ExecGhAuth.Result.Refused -> return ExecGhAuth.refusalAnswer(auth)
                is ExecGhAuth.Result.Granted -> ghToken = auth.token
                ExecGhAuth.Result.Off -> ghToken = null
            }
            if (ghToken != null) ExecGhAuth.writeRefusal(b.args)?.let { return ExecGhAuth.credentialAnswer(it) }
        }
        Log.i("AppBotShell", "wkappbot_cli exec ${bundledSummary(b)} (${b.args.size} args)")
        val out = ShellTool.runProgram(ctx, program.path, b.args, dir, TIMEOUT_SEC, ghToken = ghToken)
        return runCatching { JSONObject(out).put("workDir", dir.path).put("bundled", b.name) }
            .getOrElse { JSONObject().put("ok", false).put("error", out) }
    }

    /** Runs a harness-approved `<name>.wasm` from `$HOME/bin` or `$HOME/.local/bin` in the packaged node ([Parsed.Wasm.code]). The audit line names the module and its sha256 prefix. */
    fun runWasm(ctx: Context, wasm: Parsed.Wasm): JSONObject {
        val dir = workDir(ctx)
        Log.i("AppBotShell", "wkappbot_cli exec wasm ${wasm.name}: sha256=${wasm.sha256} ${wasm.args.size} args")
        val result = RuntimeHost.execute(ctx, Runtime.NODE, wasm.code, dir, TIMEOUT_SEC).put("workDir", dir.path)
            .put("wasm", wasm.name).put("sha256", wasm.sha256)
        // `wkhush --speak` (opt-in): the hook lines on stderr go to the existing SpeakTool TTS path. A run without
        // --speak comes back untouched (WkhushSpeakBridge.active is false and afterWasm returns the same result).
        val out = WkhushSpeakBridge.afterWasm(wasm.name, wasm.args, result,
            isSpeaking = { SpeakTool.isSpeaking() },
            speak = { a -> SpeakTool.call(ctx, "speak", a) })
        if (WkhushSpeakBridge.active(wasm.name, wasm.args)) {
            out.optJSONObject("wkhushSpeak")?.let { s ->
                Log.i("AppBotShell", "wkhush --speak: events=${s.optInt("events")} spoken=${s.optInt("spoken")} " +
                    "skipped=${s.optInt("skipped")} failed=${s.optInt("failed")} selfEcho=${s.optBoolean("selfEcho")}")
            }
        }
        return out
    }
}

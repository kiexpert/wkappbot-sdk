package kr.kivilab.appbot

import android.content.Context
import kr.kivilab.appbot.guard.LiteShellGate
import org.json.JSONObject
import java.io.File

/** Defense in depth for existing command paths, not a sandbox or a shell execution API. */
internal object CoreCommandGate {
    private const val VERSION_COMMAND = "wkappbot version"
    // An 8192-byte script (ExecTool.MAX_SCRIPT_BYTES) grows up to four times when its quotes are written into one line.
    private const val MAX_BYTES = 48 * 1024
    private const val LONG_TIMEOUT_MS = 8_000L

    internal fun cliLine(argv: List<String>, shell: String?): String =
        shell ?: (listOf("wkappbot") + argv).joinToString(" ") { word ->
            if (word.isNotEmpty() && word.all { it in 'a'..'z' || it in 'A'..'Z' ||
                    it in '0'..'9' || it in "_-./:" }) word
            else "'" + word.replace("'", "'\\''") + "'"
        }

    /**
     * A speed bump in front of `exec` / `sh`: text that names the app's own data is refused. It reads text only, so a
     * name built at run time passes; the work folder and ordinary folders with similar names are not touched.
     */
    internal fun namesPrivateData(line: String, packageName: String): Boolean {
        val pkg = Regex.escape(packageName)
        val dataDir = Regex("/data/(?:data|user(?:_de)?/[0-9]+)/$pkg(?![A-Za-z0-9_.])(?!/(?:files/(?:work|runtimes)|cache/wkrt-tmp)(?![A-Za-z0-9_-]))")
        // Android projects have folders of these names: only a way up to them counts, or the app's own path above.
        // A way up is `../name`, or a path that begins with the name on a line that also goes up (`cd ..; cat name/x`).
        val upward = Regex("\\.\\./(?:shared_prefs|databases)(?![A-Za-z0-9_.-])")
        val goesUp = Regex("(?<![A-Za-z0-9_.])\\.\\.(?![A-Za-z0-9_.])")
        val begins = Regex("(?:^|[\\s\"'=<>(;&|])(?:\\./)?(?:shared_prefs|databases)(?![A-Za-z0-9_.-])")
        return dataDir.containsMatchIn(line) || upward.containsMatchIn(line) ||
            (goesUp.containsMatchIn(line) && begins.containsMatchIn(line))
    }

    /**
     * Why a command may not run, or null. The one judgement for `exec` over MCP and for a program python3 asks the app
     * to start: [shellText] is the text a shell or runtime would get, [line] the line the harness judges, and [start] the
     * folder it starts in (the work folder for `exec`, the files folder for `sh`).
     */
    fun refusal(ctx: Context, line: String, shellText: String?, start: File = ExecTool.workDir(ctx),
                allowDeniedOpen: Boolean = false): String? =
        (shellText?.let { text ->
            privatePathRefusal {
                if (namesPrivateData(text, ctx.packageName)) PrivatePaths.Verdict.MATCH
                else PrivatePaths.verdict(text, start, ExecTool.home(ctx.filesDir), ctx.filesDir,
                    PrivatePaths.WalkBudget(allowDeniedOpen = allowDeniedOpen))
            }
        }) ?: validate(ctx, line)?.let { UNVERIFIED }

    private const val UNVERIFIED = "WKAppBot harness refused the command or could not verify it."

    internal fun privatePathRefusal(check: () -> PrivatePaths.Verdict): String? = try {
        when (check()) {
            PrivatePaths.Verdict.CLEAR -> null
            PrivatePaths.Verdict.MATCH -> "WKAppBot harness refused the command: it names the app's private data."
            PrivatePaths.Verdict.LIMIT -> "WKAppBot harness refused the command: wildcard directory scan limit exceeded; narrow the path."
            PrivatePaths.Verdict.UNVERIFIED -> UNVERIFIED
        }
    } catch (_: Throwable) { UNVERIFIED }

    /**
     * The private-data verdict of [names]. A check that throws, an Error too (a class that failed to load), refuses with a
     * sentence: the request thread must answer, never die.
     */
    internal fun privateRefusal(names: () -> Boolean): String? = try {
        if (names()) "WKAppBot harness refused the command: it names the app's private data." else null
    } catch (e: Throwable) {
        UNVERIFIED
    }

    /** The longest comment GitHub takes is 65536 characters; its gh line with quotes written out stays under this. */
    private const val MAX_GH_BYTES = 512 * 1024

    /**
     * Why a gh line may not run, or null. The JS risk floor judges it at every length, because only it holds the gh
     * classes (deleting a repository or ref, forcing a ref); the shell hook then runs its other checks.
     */
    fun ghRefusal(ctx: Context, line: String): String? {
        if ('\u0000' in line || line.toByteArray(Charsets.UTF_8).size > MAX_GH_BYTES) {
            return "WKAppBot harness refused the command or could not verify it."
        }
        LongCommandGate.refusal({ ctx.assets.open(LongCommandGate.ASSET) }, line, ctx.filesDir.path, LONG_TIMEOUT_MS)
            ?.let { return "WKAppBot harness refused the command: $it" }
        return try {
            LiteShellGate.evaluate(ctx.cacheDir, asset(ctx), companion(ctx), line, ctx.filesDir, true)
                ?.let { "WKAppBot harness refused the command or could not verify it." }
        } catch (_: Exception) {
            "WKAppBot harness refused the command or could not verify it."
        }
    }

    private fun asset(ctx: Context) = LiteShellGate.Asset { ctx.assets.open("wkharness-lite.sh") }
    private fun companion(ctx: Context) = LiteShellGate.Asset { ctx.assets.open(LiteShellGate.COMPANION) }

    fun validate(ctx: Context, line: String, hook: LiteShellGate.Asset = asset(ctx)): String? {
        if (line.isBlank() || '\u0000' in line || line.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return "invalid command"
        }
        return try {
            // Over 1024 bytes the shell reader cannot read a command in time: the same harness rules judge that part in
            // QuickJS, and the hook still runs every other check on the command.
            val long = line.toByteArray(Charsets.UTF_8).size > LongCommandGate.LIMIT
            val refused = if (long) {
                LongCommandGate.refusal({ ctx.assets.open(LongCommandGate.ASSET) }, line, ctx.filesDir.path, LONG_TIMEOUT_MS)
            } else null
            refused ?: LiteShellGate.evaluate(ctx.cacheDir, hook, companion(ctx), line, ctx.filesDir, long)
        } catch (_: Exception) {
            "preflight unavailable"
        }
    }

    fun readVersion(ctx: Context): String? =
        read(ctx, VERSION_COMMAND, asset(ctx)) {
            CoreHost.callTool(ctx, "core_status", "{}")
        }

    /** The same helper is used by the Settings UI and by emulator instrumentation. */
    internal fun read(ctx: Context, command: String, hook: LiteShellGate.Asset,
                      callCore: () -> String?): String? {
        if (validate(ctx, command, hook) != null || command != VERSION_COMMAND) return null
        return runCatching {
            val reply = JSONObject(callCore() ?: return null)
            if (reply.optBoolean("isError", true)) return null
            val content = reply.getJSONArray("content").getJSONObject(0).getString("text")
            JSONObject(content).getString("coreVersion")
                .takeIf { it.matches(Regex("[0-9]+([.][0-9]+){2,3}")) }
        }.getOrNull()
    }
}

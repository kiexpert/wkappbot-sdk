package kr.kivilab.appbot

/**
 * Argument lists, model alias map, verdicts and masking for the Antigravity CLI on the phone (pure Kotlin, no Android import).
 * The binary starts through the system dynamic linker: a direct start prints nothing here (measured 1.6.4). The one-shot run always uses
 * `--mode plan`; `--dangerously-skip-permissions` is never passed. The sign-in URL and the one-time code never reach a log or an AI.
 */
internal object AgyCommand {
    const val LINKER = "/system/bin/linker64"
    /** The line AgentCliNotices already reads as a needs_login notice for model `agy`. Carries no URL and no code. */
    const val NEEDS_LOGIN_LINE = "AGENT-CLI agy needs-login"
    private const val GOOGLE_INIT = "ERROR: logging before google.Init"
    private val URL = Regex("https?://\\S+")
    private val CODE = Regex("(?i)\\b(code|one-time code)[=: ]+\\S+")
    private val CODE_SHAPE = Regex("\\b[A-Z0-9]{4}-[A-Z0-9]{4}\\b")
    private val NOT_SIGNED_IN = Regex("(?i)not (signed|logged) in|login required|sign-in required")

    enum class Kind { VERSION, STATUS, SIGN_IN, ONE_SHOT }
    enum class Verdict { OK, NEEDS_LOGIN, FAILED }

    private val MODELS = HashMap<String, String>().apply {
        listOf("agy-pro", "pro", "gemini-pro").forEach { put(it, "Gemini 3.8 Flash (High)") }
        put("agy-pro-low", "Gemini 3.8 Flash (Medium)")
        listOf("agy", "agy-flash", "flash", "gemini-flash").forEach { put(it, "Gemini 3.8 Flash (Medium)") }
        put("agy-flash-high", "Gemini 3.8 Flash (High)")
        listOf("agy-gemini-flash-lite", "lite", "light", "agy-mini", "agy-flash-low", "mini").forEach { put(it, "Gemini 3.8 Flash (Low)") }
        listOf("agy-gpt", "agy-gpt-oss").forEach { put(it, "GPT-OSS 120B (Medium)") }
        put("agy-sonnet", "Claude Sonnet 4.6 (Thinking)")
        put("agy-opus", "Claude Opus 4.6 (Thinking)")
    }

    /** An alias from the agy model table maps to its display name; any other model name passes through unchanged. */
    fun mapModel(model: String): String = MODELS[model.trim().lowercase()] ?: model.trim()

    /** agy renames its models without notice and then refuses the old name with the list of the names it knows. This picks
     * from that list: the same family (Claude: Opus or Sonnet too) with the same effort, else that family's first. Null: no such refusal or family. */
    fun replacement(model: String, output: String): String? {
        if (!output.contains("invalid model selection")) return null
        val known = output.substringAfter("Available models:", "").lines().dropWhile { it.isBlank() }
            .takeWhile { it.isNotBlank() }.map { it.trim() }
        val words = mapModel(model).split(' ')
        val family = words.take(if (words[0] == "Claude") 2 else 1).joinToString(" ") + " "
        val same = known.filter { it.startsWith(family) }
        return same.firstOrNull { it.endsWith(" " + words.last()) } ?: same.firstOrNull()
    }

    /** Only `agy` and `agy-*` run the local CLI; the bare words (pro, flash, mini, lite) stay on the paired-AI path, so no peer name is hijacked. */
    fun isLocal(model: String): Boolean = model.trim().lowercase().let { it == "agy" || it.startsWith("agy-") }

    fun versionArgs(binary: String): List<String> = listOf(LINKER, binary, "--version")

    fun statusArgs(binary: String): List<String> = listOf(LINKER, binary, "login", "--status")

    /** Read-only `antigravity usage --json` (agy 1.6.4 has this subcommand: "Show account quota usage"). The global
     * `--log-file` flag comes before the subcommand so this read does not add a file to the agy log folder. */
    fun usageArgs(binary: String, logFile: String): List<String> = listOf(LINKER, binary, "--log-file", logFile, "usage", "--json")

    /** Prints the sign-in URL, then waits for the authorization code on stdin. */
    fun signInArgs(binary: String): List<String> = listOf(LINKER, binary, "login", "--no-browser")

    /** One line under every brief, so agy does not hunt for what its PATH does not have. */
    const val SHELL_NOTE = "(This phone's shell has no python3 or node: do not look for them.)"

    fun oneShotArgs(binary: String, model: String, prompt: String, addDirs: List<String> = emptyList()): List<String> =
        listOf(LINKER, binary, "-p", prompt, "--model", mapModel(model), "--output-format", "text", "--mode", "plan") +
            addDirs.flatMap { listOf("--add-dir", it) }

    /** Status: 0 signed in, 1 not signed in. Others: 0 is ok; a not-signed-in text is needs-login; anything else failed. */
    fun verdict(kind: Kind, exitCode: Int, output: String): Verdict = when {
        kind == Kind.STATUS -> when (exitCode) { 0 -> Verdict.OK; 1 -> Verdict.NEEDS_LOGIN; else -> Verdict.FAILED }
        exitCode == 0 -> Verdict.OK
        NOT_SIGNED_IN.containsMatchIn(output) -> Verdict.NEEDS_LOGIN
        else -> Verdict.FAILED
    }

    /** What the caller and the log get: the needs-login line alone, or the output without the google.Init line and with URL and code masked. */
    fun reply(v: Verdict, output: String): String =
        if (v == Verdict.NEEDS_LOGIN) NEEDS_LOGIN_LINE else mask(output.lines().filterNot { it.startsWith(GOOGLE_INIT) }.joinToString("\n"))

    /** Masks every sign-in address and every one-time code (a `code ...` pair or an XXXX-XXXX shape). */
    fun mask(text: String): String =
        CODE_SHAPE.replace(CODE.replace(URL.replace(text, "[login-url]")) { "${it.groupValues[1]}=[code]" }, "[code]")
}

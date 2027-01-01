package kr.kivilab.appbot

/**
 * Argument lists, model aliases, verdicts and masking for the standalone Claude Code CLI on the phone
 * (`@anthropic-ai/claude-code`, the `claude` program). Pure Kotlin, no Android import.
 *
 * Like agy, the binary starts through the system dynamic linker (a file the app wrote cannot be executed directly),
 * and one one-shot always runs in read-only plan mode: `--dangerously-skip-permissions` and `bypassPermissions` are
 * never passed. A sign-in address, API key, bearer token or one-time code never reaches a log, a sector answer or an AI.
 */
internal object ClaudeCommand {
    const val LINKER = "/system/bin/linker64"
    /** The line AgentCliNotices already reads as a needs-login notice for model `claude`. Carries no URL and no key. */
    const val NEEDS_LOGIN_LINE = "AGENT-CLI claude needs-login"
    /** Credential variables a model CLI child must never inherit from the app's own environment. */
    val CREDENTIAL_ENV = listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_API_KEY_OLD", "CLAUDE_CODE_OAUTH_TOKEN", "CLAUDE_CODE_API_KEY")
    private val ALIASES = setOf("claude-sonnet", "claude-opus", "claude-haiku")
    /** A full dated Claude model id (`claude-sonnet-5`, `claude-opus-4-8`, `claude-haiku-4-5-20251001`); an unknown word after `claude-` is not local. */
    private val FULL_ID = Regex("claude-(sonnet|opus|haiku|fable)-[0-9][0-9a-z.-]*")
    private val URL = Regex("https?://\\S+")
    private val BEARER = Regex("(?i)\\bBearer\\s+\\S+")
    private val JWT = Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
    private val KEY = Regex("\\bsk-ant-[A-Za-z0-9_-]+")
    private val CODE = Regex("(?i)(code_verifier|refresh_token|access_token|id_token|session_?key|code|state|token|api[_-]?key|key)=[^\\s&\"']+")
    private val CODE_SHAPE = Regex("\\b[A-Z0-9]{4}-[A-Z0-9]{4}\\b")
    private val NOT_SIGNED_IN = Regex("(?i)not (signed|logged) in|login required|sign-in required|please run /login|/login to (sign|log) in|invalid api key|authentication (error|failed)|oauth token[^\\n]*expired")

    enum class Verdict { OK, NEEDS_LOGIN, FAILED }

    /**
     * `claude-sonnet` maps to the CLI alias `sonnet`, `claude-opus` to `opus`, `claude-haiku` to `haiku`; a full Claude
     * model id (`claude-sonnet-5`) passes through unchanged. Bare `claude` returns null: no `--model` flag is passed and
     * the CLI picks its own default, so no model id is hardcoded here to drift (see skill `claude-family-model-ids`).
     */
    fun mapModel(model: String): String? {
        val trimmed = model.trim()
        val lower = trimmed.lowercase()
        return when {
            lower == "claude" -> null
            lower == "claude-sonnet" -> "sonnet"
            lower == "claude-opus" -> "opus"
            lower == "claude-haiku" -> "haiku"
            FULL_ID.matches(lower) -> trimmed
            else -> null
        }
    }

    /**
     * Only the named aliases (`claude`, `claude-sonnet`, `claude-opus`, `claude-haiku`) and full Claude ids run the local
     * CLI. The bare tier words (sonnet, opus, haiku), unknown `claude-*` names and a dangling `claude-` stay on the
     * paired-AI path, so no peer name is hijacked and no typo silently falls to the CLI default.
     */
    fun isLocal(model: String): Boolean {
        val m = model.trim().lowercase()
        return m == "claude" || m in ALIASES || FULL_ID.matches(m)
    }

    /** A brief that starts with `-` would be read as a CLI option next to `--print`; such a brief is refused. */
    fun optionSafeBrief(brief: String): Boolean = brief.isNotEmpty() && brief[0] != '-'

    /** The child environment with every Anthropic/Claude credential variable removed (null values are removed by the runner). */
    fun cleanEnv(env: Map<String, String?>): Map<String, String?> = env + CREDENTIAL_ENV.associateWith { null }

    fun versionArgs(binary: String): List<String> = listOf(LINKER, binary, "--version")

    /**
     * `claude --print BRIEF --output-format text --permission-mode plan [--model M] [--add-dir D]`. The brief travels as
     * one argument (no shell); `--permission-mode plan` is the CLI's read-only mode, the same intent as agy's
     * `--mode plan`. `--dangerously-skip-permissions` never appears.
     */
    fun oneShotArgs(binary: String, model: String, prompt: String, addDirs: List<String> = emptyList()): List<String> =
        listOf(LINKER, binary, "--print", prompt, "--output-format", "text", "--permission-mode", "plan") +
            (mapModel(model)?.let { listOf("--model", it) } ?: emptyList()) +
            addDirs.flatMap { listOf("--add-dir", it) }

    /** Exit 0 is ok; a not-signed-in text is needs-login; anything else is failed. */
    fun verdict(exitCode: Int, output: String): Verdict = when {
        exitCode == 0 -> Verdict.OK
        NOT_SIGNED_IN.containsMatchIn(output) -> Verdict.NEEDS_LOGIN
        else -> Verdict.FAILED
    }

    /** What the caller and the log get: the needs-login line alone, or the output with every secret masked. */
    fun reply(v: Verdict, output: String): String = if (v == Verdict.NEEDS_LOGIN) NEEDS_LOGIN_LINE else mask(output)

    /** Masks every sign-in address, bearer token, JWT, Anthropic API key and code/state/token/verifier pair. */
    fun mask(text: String): String {
        var out = URL.replace(text, "[login-url]")
        out = BEARER.replace(out, "Bearer [token]")
        out = JWT.replace(out, "[token]")
        out = KEY.replace(out, "[api-key]")
        out = CODE.replace(out) { "${it.groupValues[1]}=[code]" }
        return CODE_SHAPE.replace(out, "[code]")
    }
}

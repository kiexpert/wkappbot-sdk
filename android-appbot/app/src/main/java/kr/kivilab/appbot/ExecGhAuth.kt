package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Owner Git → bundled `exec gh` credential bridge, the pure rules (no Android type, so the JVM tests judge them).
 *
 * The saved Owner Git token is never written to a gh config file, a hosts file or any other file. It reaches exactly
 * one place: the environment of the bundled gh process itself, as `GH_TOKEN` / `GITHUB_TOKEN` in that child's own
 * environment map ([ghEnvironment]). Every other launch (shells, python3, node, wasm, other programs) removes both
 * variables ([processEnvironment], [clear]), so a general shell can never read the token with `env` / `printenv` and
 * an inherited value cannot reach any child either. Because the gh process does carry the token, the subcommands
 * that would print or store a credential are refused before the token is resolved ([argsRefusal]).
 */
internal object ExecGhAuth {
    const val GH_TOKEN = "GH_TOKEN"
    const val GITHUB_TOKEN = "GITHUB_TOKEN"
    /** The error code when no Owner Git sign-in is saved on the phone. */
    const val NOT_ENROLLED = "not_enrolled"

    /** What the bridge decided for one `exec gh` run. A [Refused] never holds a token or the arguments. */
    sealed class Result {
        /** This build has no Owner Git GitHub sign-in (debug / emulator): gh runs unauthenticated, as before. */
        data object Off : Result()
        class Granted(val token: String) : Result()
        class Refused(val code: String, val message: String) : Result()
    }

    /** The arguments that need no credential at all (`--version`, `--help`, `help ...`, `version`): gh runs with no token. */
    fun informational(args: List<String>): Boolean {
        if (args.any { it == "--help" || it == "--version" }) return true
        val verb = args.getOrNull(verbIndex(args))?.lowercase()
        return verb == "help" || verb == "version"
    }

    // Verified on gh 2.102: at the top level `-h` (like `--hostname`) takes the host value (`gh -h github.com auth status`).
    private val TOP_VALUE_FLAGS = setOf("-R", "--repo", "-h", "--hostname")
    private val AUTH_VALUE_FLAGS = setOf("-h", "--hostname", "-u", "--user")

    /** Index of the command word, skipping leading global flags; a top-level `-R/--repo/--hostname` takes a value. */
    private fun verbIndex(args: List<String>): Int {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "--") return i + 1
            if (!a.startsWith("-") || a == "-") return i
            i += if (a in TOP_VALUE_FLAGS) 2 else 1
        }
        return i
    }

    private fun isFalse(value: String) = value.lowercase() in setOf("0", "f", "false")

    /** True for a flag that shows the token: `--show-token`, `--show-token=true`, `-t`, or a short cluster with `t`. */
    private fun showsToken(word: String): Boolean {
        if (word == "--show-token") return true
        if (word.startsWith("--show-token=")) return !isFalse(word.substringAfter('='))
        if (!word.startsWith("-") || word.startsWith("--") || word.length < 2) return false
        return 't' in word.substring(1)
    }

    /**
     * Why these `exec gh` arguments may not run, or null. Only a fixed rule name is returned: the arguments themselves
     * (which may hold a token or a secret) are never echoed back. Refused: the credential dumps the harness gh floor
     * never named (`gh auth token`, `gh auth git-credential`, `gh auth status --show-token|-t`), `gh auth setup-git`
     * (would point the phone's git credential helper at gh), and the auth subcommands that write a credential into gh's
     * plaintext config (`login`, `refresh`) — the token must never land on disk.
     */
    fun argsRefusal(args: List<String>): String? {
        val verb = args.getOrNull(verbIndex(args))?.lowercase()
        if (verb != "auth") return null
        val rest = args.drop(verbIndex(args) + 1)
        if (rest.any { showsToken(it) }) return "gh auth --show-token prints a GitHub credential"
        var j = 0
        while (j < rest.size) {
            val a = rest[j]
            if (a == "--") { j++; break }
            if (!a.startsWith("-") || a == "-") break
            j += if (a in AUTH_VALUE_FLAGS) 2 else 1
        }
        return when (rest.getOrNull(j)?.lowercase()) {
            "token" -> "gh auth token prints a GitHub credential"
            "git-credential" -> "gh auth git-credential hands out a GitHub credential"
            "setup-git" -> "gh auth setup-git changes the phone's git credential helper"
            "login" -> "gh auth login writes a GitHub credential to a plaintext config file"
            "refresh" -> "gh auth refresh writes a GitHub credential to a plaintext config file"
            else -> null
        }
    }

    // The built-in commands that may carry the sign-in. An alias, an extension, config, codespace or any unknown word may not.
    private val TOKEN_VERBS = setOf("api", "cache", "gist", "gpg-key", "issue", "label", "org", "pr", "project", "release",
        "repo", "ruleset", "run", "search", "secret", "ssh-key", "status", "variable", "workflow")

    fun mayCarryToken(args: List<String>): Boolean {
        val verb = args.getOrNull(verbIndex(args))?.lowercase() ?: return false
        if (verb in TOKEN_VERBS) return true
        return verb == "auth" && args.drop(verbIndex(args) + 1).firstOrNull { !it.startsWith("-") }?.lowercase() == "status"
    }

    /** Why these arguments may not run while gh carries the sign-in: deletes, GraphQL mutations and bodies it cannot read. */
    fun writeRefusal(args: List<String>): String? {
        val at = verbIndex(args)
        val verb = args.getOrNull(at)?.lowercase() ?: return null
        if (verb != "api") return if (args.getOrNull(at + 1)?.lowercase() in setOf("delete", "delete-asset"))
            "a delete command does not run with the saved sign-in" else null
        val words = args.drop(at + 1)
        for ((i, word) in words.withIndex()) {
            val method = when {
                word == "--method" -> words.getOrNull(i + 1)
                word.startsWith("--method=") -> word.substringAfter('=')
                word.startsWith("-") && !word.startsWith("--") && 'X' in word ->
                    word.substringAfter('X').removePrefix("=").ifEmpty { words.getOrNull(i + 1).orEmpty() }
                else -> null
            }
            if (method?.trim()?.equals("delete", ignoreCase = true) == true) return "a delete call does not run with the saved sign-in"
        }
        if (words.none { it.trim('/').equals("graphql", ignoreCase = true) }) return null
        if (words.any { it.contains("mutation", ignoreCase = true) }) return "a GraphQL mutation does not run with the saved sign-in"
        if (words.any { it == "--input" || it.startsWith("--input=") || "=@" in it })
            return "a GraphQL call read from a file does not run with the saved sign-in"
        return null
    }

    /** The exact token out of both streams; a stream cut at its cap may end in part of one, which goes too. */
    fun mask(result: JSONObject, token: String): JSONObject {
        for (name in listOf("stdout", "stderr")) {
            var text = result.optString(name).replace(token, "[token]")
            if (result.optBoolean("${name}Truncated")) {
                val part = (token.length - 1 downTo 4).firstOrNull { text.endsWith(token.take(it)) }
                if (part != null) text = text.dropLast(part) + "[token]"
            }
            if (result.has(name)) result.put(name, text)
        }
        if ("executable file not found" in result.optString("stderr"))
            result.put("note", "this gh runs without git or other programs: name the repository with -R owner/name")
        return result
    }

    /** The answer for a refused `exec gh`: fixed rule name only, nothing was run. */
    fun credentialAnswer(why: String): JSONObject =
        JSONObject().put("ok", false).put("error", "gh_credential_refused")
            .put("message", "exec gh refused: $why; nothing was run")

    /** The answer when Owner Git has no usable sign-in: the fixed code and next step, never the token or arguments. */
    fun refusalAnswer(refused: Result.Refused): JSONObject =
        JSONObject().put("ok", false).put("error", refused.code)
            .put("message", "exec gh: ${refused.message} No command was run and no GitHub token was used.")

    /**
     * The environment of one launch: any inherited `GH_TOKEN` / `GITHUB_TOKEN` is removed (a null value in
     * [ShellProcess.run] removes the variable), then [inject] is set. Nothing here changes the app's own environment.
     */
    fun processEnvironment(base: Map<String, String?>, inject: Map<String, String> = emptyMap()): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        out.putAll(base)
        out[GH_TOKEN] = null
        out[GITHUB_TOKEN] = null
        for ((name, value) in inject) out[name] = value
        return out
    }

    /** The bundled gh's environment: the token pair only when the Owner Git bridge granted a token for this run. */
    fun ghEnvironment(base: Map<String, String?>, token: String?): Map<String, String?> =
        processEnvironment(base, if (token == null) emptyMap() else mapOf(GH_TOKEN to token, GITHUB_TOKEN to token))

    /** Removes both token variables from an inherited environment (python3, node, wasm and any other child). */
    fun clear(env: MutableMap<String, String>) {
        env.remove(GH_TOKEN)
        env.remove(GITHUB_TOKEN)
    }
}

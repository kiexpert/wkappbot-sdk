package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Owner Git → bundled `exec gh` credential bridge, the pure rules (no Android type, so the JVM tests judge them).
 *
 * The saved Owner Git token is never written to a gh config file, a hosts file or any other file, and it enters no child:
 * the bundled gh gets [PLACEHOLDER] as `GH_TOKEN` / `GITHUB_TOKEN` in its own environment map ([ghEnvironment]) and the
 * app adds the token to its requests ([ExecGhGateway]). Every other launch (shells, python3, node, wasm, other programs) removes both
 * variables ([processEnvironment], [clear]), so a general shell can never read the token with `env` / `printenv` and
 * an inherited value cannot reach any child either. Because the gh process does carry the token, the subcommands
 * that would print or store a credential are refused before the token is resolved ([argsRefusal]).
 */
internal object ExecGhAuth {
    const val GH_TOKEN = "GH_TOKEN"
    const val GITHUB_TOKEN = "GITHUB_TOKEN"
    /** What the gh child holds instead of the sign-in: it opens nothing anywhere ([ExecGhGateway] drops it). */
    const val PLACEHOLDER = "appbot-adds-the-sign-in"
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
    private val TOKEN_VERBS = setOf("api", "attestation", "cache", "discussion", "gist", "gpg-key", "issue", "label", "org", "pr", "project", "release",
        "repo", "ruleset", "run", "search", "secret", "ssh-key", "status", "variable", "workflow")

    /**
     * `gh event listen`, the one `event` form that carries the sign-in. Both words come first, as the guard requires: gh
     * takes the word after a flag it does not know yet as that flag's value, so a flag between them can select another
     * subcommand (`event subscription` manages the account's subscriptions).
     */
    private fun eventListen(args: List<String>) = args.size >= 2 && args[0] == "event" && args[1] == "listen"

    fun mayCarryToken(args: List<String>): Boolean {
        if (eventListen(args)) return true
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

    /** What the owner's GitHub approval (the gate the github_* tools use) lets one `exec gh` run do. */
    enum class Gate { WITH_SIGN_IN, WITHOUT_SIGN_IN, ASK_OWNER }

    /** With the approval gh gets the sign-in. Without it a read runs signed out and a write asks the owner, as github_* does. */
    fun ownerGate(args: List<String>, approved: Boolean): Gate = when {
        informational(args) -> Gate.WITHOUT_SIGN_IN
        approved -> if (mayCarryToken(args)) Gate.WITH_SIGN_IN else Gate.WITHOUT_SIGN_IN
        writes(args) -> Gate.ASK_OWNER
        else -> Gate.WITHOUT_SIGN_IN
    }

    private val READ_SUBS = setOf("list", "view", "status", "diff", "checks", "watch", "download", "get", "check",
        "item-list", "field-list")

    /** Reading forms whose words do not read under every command: the verb, its subcommand and, in a group, the next word. */
    private val READ_FORMS = setOf("attestation verify", "attestation trusted-root", "release verify", "release verify-asset",
        "repo read-file", "repo read-dir", "repo autolink list", "repo autolink view", "repo deploy-key list",
        "repo gitignore list", "repo gitignore view", "repo license list", "repo license view", "issue artifact list",
        "issue artifact view", "issue artifact download")

    /**
     * For a command that could carry the sign-in: true unless it is known to only read, so an unknown subcommand or form
     * counts as a write. Alias, config, extension and other words outside [TOKEN_VERBS] never carry it and are not writes here.
     */
    fun writes(args: List<String>): Boolean {
        val at = verbIndex(args)
        val verb = args.getOrNull(at)?.lowercase() ?: return false
        val rest = args.drop(at + 1)
        // A write on purpose: it creates a 24 hour subscription on the owner's account, so it needs the owner's approval,
        // and the gateway's read-only mode would refuse the POST that creates it.
        if (eventListen(args)) return true
        if (verb == "api") return apiWrites(rest)
        if (verb == "search" || verb == "status") return false
        if (verb !in TOKEN_VERBS && verb != "auth") return false // never carries the sign-in
        var i = 0
        while (i < rest.size && rest[i].startsWith("-")) {
            i += when {
                rest[i] == "-R" || rest[i] == "--repo" -> 2
                rest[i].startsWith("--repo=") || rest[i].startsWith("-R") -> 1
                else -> return true
            }
        }
        val sub = rest.getOrNull(i)?.lowercase() ?: return false // the bare command only prints its help
        if (sub in READ_SUBS || "$verb $sub" in READ_FORMS) return false
        return "$verb $sub ${rest.getOrNull(i + 1)?.lowercase()}" !in READ_FORMS
    }

    private const val API_VALUE_SHORTS = "XfFHqtp"
    private val API_FIELDS = setOf("--field", "--raw-field", "--input")
    private val API_VALUE_LONGS = API_FIELDS + setOf("--method", "--header", "--jq", "--template", "--preview", "--cache", "--hostname")

    /** `gh api` by what it sends, after its flag forms are normalised: the method given, else POST once it has a body. */
    private fun apiWrites(words: List<String>): Boolean {
        var method: String? = null
        var body = false
        var fromFile = false
        val plain = ArrayList<String>()
        val values = ArrayList<String>()
        fun take(flag: String, value: String) {
            if (flag == "--method" || flag == "X") method = value.trim().uppercase()
            if (flag in API_FIELDS || flag == "f" || flag == "F") {
                body = true
                values.add(value)
                if (flag == "--input" || ((flag == "--field" || flag == "F") && "=@" in value)) fromFile = true
            }
        }
        var i = 0
        while (i < words.size) {
            val w = words[i++]
            if (w.startsWith("--")) {
                val name = w.substringBefore('=')
                if (name in API_VALUE_LONGS) take(name, if ('=' in w) w.substringAfter('=') else words.getOrNull(i++).orEmpty())
            } else if (w.startsWith("-") && w.length > 1) {
                for (at in 1 until w.length) if (w[at] in API_VALUE_SHORTS) {
                    take(w[at].toString(), w.substring(at + 1).removePrefix("=").ifEmpty { words.getOrNull(i++).orEmpty() })
                    break
                }
            } else plain.add(w)
        }
        // A GraphQL query is a POST that reads; a mutation, or a query this cannot see, writes.
        if (plain.any { it.trim('/').equals("graphql", ignoreCase = true) })
            return fromFile || values.any { it.contains("mutation", ignoreCase = true) } || (method != null && method != "POST" && method != "GET")
        return (method ?: if (body) "POST" else "GET") !in setOf("GET", "HEAD")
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
        val err = result.optString("stderr")
        if ("executable file not found" in err)
            result.put("note", "this gh runs without git or other programs: name the repository with -R owner/name")
        else if ("unable to find git executable" in err)
            result.put("note", "this gh runs without git, so gh pr create cannot open a pull request: use " +
                "exec gh api -X POST repos/OWNER/REPO/pulls -f title=... -f head=BRANCH -f base=main -F body=@pr-body.md " +
                "(gh pr list|view|comment and gh api need no git)")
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

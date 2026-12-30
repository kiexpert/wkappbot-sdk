package kr.kivilab.appbot

/**
 * The static gh guard: the gh risk floor read from text alone, with no asset, no engine and no Android type, so the
 * JVM host compiles this file and the JVM unit tests judge it directly.
 *
 * It covers two things the bundled harness hook does not:
 * - a credential dump (`gh auth token`, `gh auth status --show-token|-t`, `gh auth git-credential`), which the
 *   harness gh floor never named;
 * - a gh command hidden in a shell wrapper (`exec bash -c "gh ..."`, `sh ...`, `eval`, `$( )`, backquotes), which
 *   the shell hook does not classify because the gh floor lives in the JS judge only ([CoreCommandGate.shellGhRefusal]
 *   hands each command found here to the full [CoreCommandGate.ghRefusal] as the plain `gh ...` line it is).
 *
 * The risk classes mirror the harness ghClass rule word for word (`gh repo delete`, `gh api` DELETE of a repo, a
 * ref or a branch, a forced ref PATCH). A gh command is only read in command position: `echo "gh repo delete"` and
 * `git commit -m "gh auth token"` are text, not commands. Read as shell words: quotes, escapes, `;` `&&` `||` `|`
 * `&`, newlines, subshell parentheses, `$( )` and backquotes; wrappers `exec`, `command`, `env`, `sudo`, `nohup`,
 * `time`, `timeout`, `nice`, `xargs` and shell `-c`/`-lc`/`eval`.
 *
 * This is a static heuristic, not a shell: a name built at run time (`g=gh; $g auth token`) or written to a file
 * and run later is not seen here.
 */
internal object GhCommandGuard {
    private const val REFUSED = "WKAppBot harness refused the command: "
    private const val MAX_DEPTH = 8
    private const val MAX_TEXT = 1024 * 1024

    private val ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val REPO_URL = Regex("(^|/)repos/[^/]+/[^/]+/?$|/git/refs/|/branches/")
    private val API_REPO = Regex("(^|/)repos/")
    private val SHELLS = setOf("sh", "bash", "zsh", "dash", "ksh")

    /** Why a `gh` argument list may not run (credential dump or the gh risk floor), or null. */
    fun staticRefusal(args: List<String>): String? {
        credentialDump(args)?.let { return REFUSED + it }
        riskFloor(args)?.let { return REFUSED + it }
        return null
    }

    /** Every `gh` command a shell text starts, each as the program's own argument list (without the `gh` word). */
    fun ghCommands(text: String): List<List<String>> {
        val out = mutableListOf<List<String>>()
        collect(text, out, 0)
        return out
    }

    /** The refusal of the first gh command [line] names the static guard knows, or null. */
    fun lineRefusal(line: String): String? {
        for (args in ghCommands(line)) staticRefusal(args)?.let { return it }
        return null
    }

    /** The static refusal of any gh command inside the shell text [text] (what `exec bash -c` / `sh` would run). */
    fun shellRefusal(text: String): String? = lineRefusal(text)

    /** The plain `gh ...` line the harness reads for [args], quoted the same way [ExecTool.bundledLine] quotes. */
    fun ghLine(args: List<String>): String = (listOf("gh") + args).joinToString(" ") { quote(it) }

    private fun quote(word: String): String =
        if (word.isNotEmpty() && word.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_-./:" }) word
        else "'" + word.replace("'", "'\\''") + "'"

    /** The index of the subcommand word: skips top-level options, with `-R/--repo` and `-h/--hostname` taking a value. */
    private fun subIndex(args: List<String>): Int {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "--") return i + 1
            if (!a.startsWith("-") || a == "-") break
            i += if (a in setOf("-R", "--repo", "-h", "--hostname")) 2 else 1
        }
        return i
    }

    /** `gh auth token`, `gh auth git-credential`, `gh auth status --show-token|-t`: prints a GitHub credential. */
    private fun credentialDump(args: List<String>): String? {
        val i = subIndex(args)
        if (args.getOrNull(i)?.lowercase() != "auth") return null
        val rest = args.drop(i + 1)
        val showToken = rest.any { a ->
            a == "--show-token" || a.startsWith("--show-token=") ||
                (a.startsWith("-") && !a.startsWith("--") && a.length > 1 && 't' in a.drop(1))
        }
        var j = 0
        while (j < rest.size && rest[j].startsWith("-")) j += if (rest[j] in setOf("-h", "--hostname")) 2 else 1
        val verb = rest.getOrNull(j)?.lowercase()
        return when (verb) {
            "token" -> "gh auth token prints a GitHub credential"
            "git-credential" -> "gh auth git-credential hands out a GitHub credential"
            "status" -> if (showToken) "gh auth status --show-token prints a GitHub credential" else null
            "login", "logout", "switch", "setup-git", "refresh" -> null
            else -> if (rest.any { it == "--show-token" || it.startsWith("--show-token=") })
                "gh auth --show-token prints a GitHub credential" else null
        }
    }

    /** The harness ghClass rule: deleting a repository or a ref/branch, or force-moving a ref. */
    private fun riskFloor(args: List<String>): String? {
        val i = subIndex(args)
        val sub = args.getOrNull(i) ?: return null
        if (sub == "repo" && args.getOrNull(i + 1) == "delete") return "gh repo delete"
        if (sub != "api") return null
        var method = ""
        var k = i + 1
        while (k < args.size) {
            val a = args[k]
            when {
                a == "-X" || a == "--method" -> method = args.getOrNull(k + 1).orEmpty()
                a.startsWith("-X") && a.length > 2 -> method = a.substring(2)
                a.startsWith("--method=") -> method = a.substring(9)
            }
            k++
        }
        method = method.uppercase()
        val url = args.drop(i + 1).firstOrNull { API_REPO.containsMatchIn(it) } ?: ""
        if (method == "DELETE" && REPO_URL.containsMatchIn(url)) return "gh api delete of a repo or ref"
        if (method == "PATCH" && url.contains("/git/refs/") && args.any { it == "force=true" }) return "gh api forced ref update"
        return null
    }

    /** Shell words and operators of [text]: every simple command is handed to [command], `$( )`/backquotes scanned. */
    private fun collect(text: String, out: MutableList<List<String>>, depth: Int) {
        if (depth > MAX_DEPTH || text.length > MAX_TEXT) return
        val words = mutableListOf<String>()
        val word = StringBuilder()
        var hasWord = false
        var skipNext = false
        var i = 0
        val n = text.length

        fun endWord() {
            if (hasWord) {
                if (!skipNext) words.add(word.toString())
                skipNext = false
                word.setLength(0)
                hasWord = false
            }
        }

        fun endCommand() {
            endWord()
            if (words.isNotEmpty()) {
                command(words.toList(), out, depth)
                words.clear()
            }
        }

        while (i < n) {
            val c = text[i]
            if (c == '\\') {
                if (i + 1 < n) {
                    if (text[i + 1] != '\n') { word.append(text[i + 1]); hasWord = true }
                    i += 2
                } else i++
            } else if (c == '\'') {
                val end = text.indexOf('\'', i + 1)
                val stop = if (end < 0) n else end
                word.append(text, i + 1, stop)
                hasWord = true
                i = if (end < 0) n else end + 1
            } else if (c == '"') {
                hasWord = true
                var j = i + 1
                while (j < n) {
                    val d = text[j]
                    if (d == '\\' && j + 1 < n) {
                        val e = text[j + 1]
                        if (e == '\n') j += 2
                        else {
                            if (e == '"' || e == '\\' || e == '$' || e == '`') word.append(e)
                            else { word.append('\\'); word.append(e) }
                            j += 2
                        }
                    } else if (d == '"') {
                        j++
                        break
                    } else if (d == '$' && j + 1 < n && text[j + 1] == '(') {
                        val close = matchParen(text, j + 1)
                        collect(text.substring(j + 2, if (close < 0) n else close), out, depth + 1)
                        word.append('$')
                        j = if (close < 0) n else close + 1
                    } else if (d == '`') {
                        val close = text.indexOf('`', j + 1)
                        val inner = text.substring(j + 1, if (close < 0) n else close).replace("\\`", "`")
                        collect(inner, out, depth + 1)
                        j = if (close < 0) n else close + 1
                    } else {
                        word.append(d)
                        j++
                    }
                }
                i = j
            } else if (c == '`') {
                val close = text.indexOf('`', i + 1)
                val inner = text.substring(i + 1, if (close < 0) n else close).replace("\\`", "`")
                collect(inner, out, depth + 1)
                hasWord = true
                i = if (close < 0) n else close + 1
            } else if (c == '$' && i + 1 < n && text[i + 1] == '(') {
                val close = matchParen(text, i + 1)
                collect(text.substring(i + 2, if (close < 0) n else close), out, depth + 1)
                hasWord = true
                i = if (close < 0) n else close + 1
            } else if (c == ';' || c == '\n' || c == '&' || c == '|' || c == '(' || c == ')') {
                endCommand()
                if ((c == '&' || c == '|') && i + 1 < n && (text[i + 1] == c || text[i + 1] == '&' || text[i + 1] == '|')) i++
                i++
            } else if (c == '>' || c == '<') {
                // A redirection target is a file name, not a command word (`2>/dev/null` too).
                if (hasWord && word.all { it in '0'..'9' }) { word.setLength(0); hasWord = false }
                else endWord()
                i++
                while (i < n && (text[i] == '>' || text[i] == '<' || text[i] == '&')) i++
                skipNext = true
            } else if (c == ' ' || c == '\t' || c == '\r' || c == '{' || c == '}') {
                endWord()
                i++
            } else {
                word.append(c)
                hasWord = true
                i++
            }
        }
        endCommand()
    }

    /** The matching `)` of the `(` at [open], with quotes and nesting read the way a shell reads them. */
    private fun matchParen(text: String, open: Int): Int {
        var depth = 0
        var quote = '\u0000'
        var i = open
        while (i < text.length) {
            val c = text[i]
            if (quote != '\u0000') {
                if (c == '\\' && quote == '"' && i + 1 < text.length) { i += 2; continue }
                if (c == quote) quote = '\u0000'
            } else if (c == '\'' || c == '"') {
                quote = c
            } else if (c == '\\') {
                i++
            } else if (c == '(') {
                depth++
            } else if (c == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    /** One simple command: drop wrappers and read `gh`, a nested shell's `-c` text or `eval` text. */
    private fun command(input: List<String>, out: MutableList<List<String>>, depth: Int) {
        var h = 0
        while (h < input.size && ASSIGN.matches(input[h])) h++
        var rounds = 0
        while (h < input.size && rounds++ < 16) {
            val head = baseName(input[h])
            if (head == "eval") {
                collect(input.drop(h + 1).joinToString(" "), out, depth + 1)
                return
            }
            if (head in SHELLS) {
                shellTextOf(input, h + 1)?.let { collect(it, out, depth + 1) }
                return
            }
            val next = afterWrapper(input, h, head)
            if (next < 0) return
            if (next == h) break
            h = next
            while (h < input.size && ASSIGN.matches(input[h])) h++
        }
        if (h >= input.size) return
        if (baseName(input[h]) == "gh") out.add(input.drop(h + 1))
    }

    private fun baseName(word: String): String = word.substringAfterLast('/')

    /** The command word after the wrapper [head] at [at], [at] when [head] is no wrapper, -1 when nothing runs. */
    private fun afterWrapper(words: List<String>, at: Int, head: String): Int = when (head) {
        "sudo", "doas" -> skipFlags(words, at + 1, setOf("-u", "-g", "-C", "-p", "-h", "-U", "-r", "-t", "-T"))
        "env" -> envWords(words, at + 1)
        "command" -> commandWords(words, at + 1)
        "exec" -> skipFlags(words, at + 1, setOf("-a"))
        "nohup", "setsid", "builtin", "time", "caffeinate" -> skipFlags(words, at + 1, emptySet())
        "nice", "ionice" -> skipFlags(words, at + 1, setOf("-n", "-c"))
        "timeout" -> {
            val i = skipFlags(words, at + 1, setOf("-s", "-k", "--signal", "--kill-after"))
            if (i < words.size) i + 1 else i
        }
        "xargs" -> skipFlags(words, at + 1, setOf("-I", "-n", "-P", "-L", "-d", "-E", "-s", "-a", "-J"))
        "stdbuf" -> skipFlags(words, at + 1, setOf("-i", "-o", "-e"))
        else -> at
    }

    private fun skipFlags(words: List<String>, from: Int, withValue: Set<String>): Int {
        var i = from
        while (i < words.size && words[i].startsWith("-") && words[i] != "-" && words[i] != "--") {
            i += if (words[i] in withValue) 2 else 1
        }
        if (i < words.size && words[i] == "--") i++
        return i
    }

    /** `command [-p] [-v|-V] ...`: `-v`/`-V` only looks a name up, nothing runs. */
    private fun commandWords(words: List<String>, from: Int): Int {
        var i = from
        var lookup = false
        while (i < words.size && words[i].startsWith("-") && words[i] != "-") {
            if (words[i] == "--") return i + 1
            if (words[i].drop(1).any { it == 'v' || it == 'V' }) lookup = true
            i++
        }
        return if (lookup) -1 else i
    }

    /** `env [-i] [-u NAME] [NAME=VALUE ...] COMMAND`: the first word that is not an option or an assignment. */
    private fun envWords(words: List<String>, from: Int): Int {
        var i = from
        while (i < words.size) {
            val w = words[i]
            if (w == "--") return i + 1
            if (w.startsWith("-") && w.length > 1) {
                i += if (w in setOf("-u", "-C", "-S", "-P")) 2 else 1
                continue
            }
            if (ASSIGN.matches(w)) { i++; continue }
            break
        }
        return i
    }

    /** The command text of `sh`/`bash` after its `-c` (or combined `-lc`, `-xc`, ...) option, or null. */
    private fun shellTextOf(words: List<String>, from: Int): String? {
        var i = from
        while (i < words.size) {
            val w = words[i]
            if (w == "--") return null
            if (w.startsWith("--")) { i++; continue }
            if (w.length > 1 && (w[0] == '-' || w[0] == '+')) {
                if (w == "-o" || w == "+o") { i += 2; continue }
                if (w[0] == '-' && 'c' in w.drop(1)) return words.getOrNull(i + 1)
                i++
                continue
            }
            return null
        }
        return null
    }
}

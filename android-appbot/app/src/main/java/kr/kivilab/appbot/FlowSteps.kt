package kr.kivilab.appbot

import org.json.JSONObject

/** Turns a successful tool call into the command line that does it again. No node refs, no coordinates. */
internal object FlowSteps {
    /** Tool calls that change the screen and can be asked about their target before they run. */
    val TARGETED = setOf("a11y_click", "a11y_type", "a11y_scroll_to")
    private val UNREPLAYABLE = setOf("a11y_tap", "a11y_long_press", "a11y_swipe", "a11y_scroll", "global_action", "ime_type", "ime_key")

    /** `phone:<package>#<name>` as `a11y click|type|scroll-to` take it; null when [word] is not one. */
    fun target(word: String): Pair<String, String>? =
        word.takeIf { it.startsWith("phone:") && '#' in it }?.removePrefix("phone:")?.split('#', limit = 2)
            ?.takeIf { it[0].isNotBlank() && it[1].isNotBlank() }?.let { it[0] to it[1] }

    fun cliTargeted(argv: List<String>) = argv.size >= 3 && argv[0] == "a11y" && argv[1] in setOf("click", "type", "scroll-to") &&
        target(argv[2]) != null

    private val KEY_IN_ADDRESS = Regex("(?i)[?&#](access_token|token|api_?key|key|secret|password|auth|code|sig)=|://[^/?#\\s]*:[^/?#\\s]*@")

    /** Where the typed words sit in a command line, for every form the command line takes; empty when it types nothing. */
    fun typedAt(argv: List<String>): List<Int> {
        if (argv.getOrNull(1)?.lowercase() != "type") return emptyList()
        val from = when (argv[0].lowercase()) {
            // every word but a phone target and the known flags: which of them is the text depends on the form, and a
            // badly written call is recorded too
            "a11y" -> return (2 until argv.size).filter { argv[it] !in PhoneSteps.FLAGS && !argv[it].startsWith("phone:") }
            "browser", "cdp" -> 3
            "ime" -> 2
            else -> return emptyList()
        }
        return (from until argv.size).filter { argv[it] !in PhoneSteps.FLAGS }
    }

    /** The text a call types, for every road that types; null when it types nothing. */
    fun typed(tool: String, args: JSONObject, argv: List<String>): String? =
        if (tool == "a11y_type" || tool == "browser_type" || tool == "ime_type") args.optString("text")
        else typedAt(argv).takeIf { it.isNotEmpty() }?.let { at ->
            // without a phone target the text is the first word: `a11y type <text> [target [package windowId]]`
            if (argv[0].lowercase() == "a11y" && argv.none { it.startsWith("phone:") }) argv[at[0]] else at.joinToString(" ") { argv[it] }
        }

    private val TYPING_IN_COMMAND = Regex("(?i)\\b(?:input\\s+(?:[^\\s;&|]+\\s+)*?text|(?:a11y|ime|browser|cdp)\\s+type)\\s+")

    /** The quote [at] sits inside, or a space. */
    private fun quoteAt(command: String, at: Int): Char {
        var quote = ' '
        var i = 0
        while (i < at) {
            val c = command[i]
            if (c == '\\' && quote != '\'') i++
            else if (quote != ' ') { if (c == quote) quote = ' ' } else if (c == '"' || c == '\'') quote = c
            i++
        }
        return quote
    }

    /** Past the `$(...)` or backtick part that opens at [at]; [at] itself when none opens there. */
    private fun substitutionEnd(command: String, at: Int): Int {
        if (command[at] == '`') return command.indexOf('`', at + 1).let { if (it < 0) command.length else it + 1 }
        if (!command.startsWith("$(", at)) return at
        var depth = 0
        for (i in at + 1 until command.length) {
            if (command[i] == '(') depth++ else if (command[i] == ')' && --depth == 0) return i + 1
        }
        return command.length
    }

    /**
     * The simple command from [from]: where it ends (the next `; & |`, line end, or the quote [outer] that the whole of it sits
     * in) and the substitutions on the way, which are commands of their own.
     */
    private fun typedSegment(command: String, from: Int, outer: Char): Pair<Int, List<IntRange>> {
        val commands = mutableListOf<IntRange>()
        var quote = ' '
        var i = from
        while (i < command.length) {
            val c = command[i]
            val past = if (quote == '\'') i else substitutionEnd(command, i)
            if (past > i) { commands.add(i until past); i = past; continue }
            if (c == '\\' && quote != '\'') i++
            else if (quote != ' ') { if (c == quote) quote = ' ' }
            else if ((outer != ' ' && c == outer) || c in ";&|\n") break
            else if (c == '"' || c == '\'') quote = c
            i++
        }
        return minOf(i, command.length) to commands
    }

    /** A shell command line as it may be recorded, and the words it types. Other commands in it stay readable. */
    fun hideInCommand(command: String): Pair<String, List<String>> {
        val out = StringBuilder()
        val typed = mutableListOf<String>()
        var done = 0
        for (m in TYPING_IN_COMMAND.findAll(command)) {
            val from = m.range.last + 1
            if (from < done) continue
            val (end, commands) = typedSegment(command, from, quoteAt(command, m.range.first))
            if (end == from) continue
            out.append(command, done, from)
            val plain = StringBuilder()
            fun hide(a: Int, b: Int) {
                val part = command.substring(a, b)
                if (part.isBlank()) { out.append(part); return }
                plain.append(part).append(' ')
                out.append(part.takeWhile { it.isWhitespace() }).append("***").append(part.takeLastWhile { it.isWhitespace() })
            }
            var at = from
            for (range in commands) {
                hide(at, range.first)
                // a typing command inside the substitution is hidden the same way
                val open = if (command[range.first] == '`') 1 else 2
                val close = if (range.last > range.first + open - 1 && command[range.last] in ")`") range.last else range.last + 1
                val (inner, words) = hideInCommand(command.substring(range.first + open, close))
                out.append(command, range.first, range.first + open).append(inner).append(command, close, range.last + 1)
                typed += words
                at = range.last + 1
            }
            hide(at, end)
            val words = McpArgs.argvOf(plain.toString()).map { it.trim('"', '\'') }
                .filter { it.isNotEmpty() && it !in PhoneSteps.FLAGS && !it.startsWith("phone:") }
            val verb = m.value.trim().lowercase()
            typed += when {
                verb.startsWith("a11y") -> words.take(1)
                verb.startsWith("browser") || verb.startsWith("cdp") -> words.drop(1) // the first is the selector
                else -> words
            }
            done = end
        }
        out.append(command, done, command.length)
        return out.toString() to typed
    }

    fun browserTyping(tool: String, argv: List<String>) =
        tool == "browser_type" || argv.take(2) == listOf("browser", "type") || argv.take(2) == listOf("cdp", "type")

    /** A field that is secret, or cannot be asked, and text that looks like a key are never written. */
    fun secret(described: JSONObject?, text: String) = described?.optBoolean("password", true) != false || Redact.keyLike(text)

    private fun open(words: List<String>) = words.getOrNull(2).orEmpty().let { url ->
        if (KEY_IN_ADDRESS.containsMatchIn(url) || Redact.string(url) != url)
            FlowBook.Done(null, why = "the address carries what looks like a key")
        else FlowBook.Done(words)
    }

    /** null: the call does not change the screen, so it is no step. [described] is what [TARGETED] calls aimed at. */
    fun of(tool: String, args: JSONObject, argv: List<String>, described: JSONObject?): FlowBook.Done? {
        fun aimed(verb: String, text: String?): FlowBook.Done {
            val pkg = described?.optString("package").orEmpty()
            val name = described?.optString("name").orEmpty()
            if (pkg.isEmpty() || name.isEmpty()) return FlowBook.Done(null, why = described?.optString("why")?.ifEmpty { null }
                ?: "its target has no name to find it by again")
            val words = listOf("a11y", verb, "phone:$pkg#$name") + listOfNotNull(text)
            return FlowBook.Done(words, secret = text != null && verb == "type" && secret(described, text),
                label = described!!.optString("label", name))
        }
        return when {
            tool == "a11y_click" -> aimed("click", null)
            tool == "a11y_type" -> aimed("type", args.optString("text"))
            tool == "a11y_scroll_to" -> aimed("scroll-to", null)
            tool == "app_launch" -> args.optString("packageName").ifEmpty { null }?.let { FlowBook.Done(listOf("app", "launch", it)) }
                ?: FlowBook.Done(null, why = "launch the app by packageName to record it")
            tool == "browser_open" -> open(listOf("browser", "open", args.optString("url")))
            tool == "browser_click" -> FlowBook.Done(listOf("browser", "click", args.optString("selector")))
            tool == "browser_type" -> FlowBook.Done(listOf("browser", "type", args.optString("selector"), args.optString("text")),
                secret = secret(described, args.optString("text")))
            tool in UNREPLAYABLE -> FlowBook.Done(null, why = "$tool aims by position, which does not survive another screen")
            tool != "wkappbot_cli" || argv.size < 3 -> null
            cliTargeted(argv) -> FlowBook.Done(argv, secret = argv[1] == "type" && secret(described, typed(tool, args, argv).orEmpty()),
                label = described?.optString("label", argv[2].substringAfter('#')))
            argv[0] == "app" && argv[1] == "launch" -> FlowBook.Done(argv)
            browserTyping(tool, argv) && argv.size >= 4 -> typed(tool, args, argv)!!.let {
                FlowBook.Done(argv.take(3) + it, secret = secret(described, it))
            }
            argv[0] == "browser" && argv[1] == "open" -> open(argv)
            argv[0] == "browser" && argv[1] == "click" -> FlowBook.Done(argv)
            else -> null
        }
    }
}

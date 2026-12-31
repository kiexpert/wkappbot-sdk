package kr.kivilab.appbot

import java.io.File

/**
 * A command that reads a folder with everything under it, started above the record folder ([PrivatePaths]): the command
 * line is cut into simple commands, `cd` is followed, and each recursive one has its folders resolved.
 */
internal object RecursiveRead {
    private val WRAPPERS = setOf("sudo", "nohup", "setsid", "time", "env", "xargs", "toybox", "busybox", "command", "exec", "nice", "timeout", "stdbuf")
    private val SHELLS = setOf("sh", "bash", "wksh")
    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
    private val SHORT = Regex("-[A-Za-z0-9]+")

    /** [text] has `$HOME`, `~` and `$PWD` already written out; [target] is the record folder's real path. */
    fun fromAbove(text: String, start: File, home: File, target: File, depth: Int = 0, budget: PrivatePaths.WalkBudget = PrivatePaths.WalkBudget()): Boolean {
        var cwd = start
        for (words in commands(text)) {
            var i = 0
            while (i < words.size) {
                val word = words[i]
                val name = word.substringAfterLast('/')
                if (ASSIGNMENT.matches(word) || name in WRAPPERS) i++
                else if (i > 0 && (word.startsWith("-") || word.toDoubleOrNull() != null)) i++ // a wrapper's own flags
                else break
            }
            if (i >= words.size) continue
            val name = words[i].substringAfterLast('/')
            val rest = words.drop(i + 1)
            if (name in SHELLS) {
                val at = rest.indexOfFirst { SHORT.matches(it) && 'c' in it }
                val inner = rest.getOrNull(at + 1)
                if (at >= 0 && inner != null && depth < 3 && fromAbove(inner, cwd, home, target, depth + 1, budget)) return true
                continue
            }
            if (name == "cd") {
                val to = rest.firstOrNull { !it.startsWith("-") }
                cwd = if (to == null) home else PrivatePaths.real(if (to.startsWith("/")) File(to) else File(cwd, to)) ?: cwd
                continue
            }
            val folders = read(name, rest) ?: continue
            val all = if (folders.isEmpty()) listOf(".") else folders
            for (path in all) {
                val found = PrivatePaths.walk(if (path.startsWith("/")) File("/") else cwd, path, budget)
                if (found.mapNotNull(PrivatePaths::real).any { above(it, target) }) return true
            }
        }
        return false
    }

    private fun above(folder: File, target: File) =
        folder.isDirectory && target.path.startsWith(folder.path.trimEnd('/') + "/")

    /** The folders a recursive [name] command with [args] reads (none named: the current one), or null when it is not one. */
    private fun read(name: String, args: List<String>): List<String>? {
        val flags = args.filter { it.startsWith("-") }
        val plain = args.filterNot { it.startsWith("-") }
        fun short(vararg letters: Char) = flags.any { f -> SHORT.matches(f) && letters.any { it in f } }
        // the first plain word is the pattern, unless a flag already named one
        fun afterPattern() = if (flags.any { it == "-e" || it == "-f" || it == "--files" }) plain else plain.drop(1)
        return when (name) {
            "grep", "egrep", "fgrep", "rgrep" -> if (name == "rgrep" || short('r', 'R') ||
                flags.any { it == "--recursive" || it == "--dereference-recursive" }) afterPattern() else null
            "rg" -> afterPattern()
            "find" -> args.takeWhile { !it.startsWith("-") && it != "!" && it != "(" }
            "tar" -> {
                val mode = args.firstOrNull().orEmpty()
                val creates = "--create" in flags || short('c') || (!mode.startsWith("-") && 'c' in mode && mode.all(Char::isLetter))
                if (creates) (if (mode.startsWith("-")) plain else plain.drop(1)) else null
            }
            "cp" -> if (short('r', 'R', 'a') || "--recursive" in flags || "--archive" in flags) plain.dropLast(1) else null
            "zip" -> if (short('r') || "--recurse-paths" in flags) plain.drop(1) else null
            "ls" -> if (short('R') || "--recursive" in flags) plain else null
            else -> null
        }
    }

    /** The simple commands of a shell line, each as its words with quotes and backslashes taken off. */
    private fun commands(text: String): List<List<String>> {
        val out = mutableListOf<MutableList<String>>(mutableListOf())
        val word = StringBuilder()
        var quote: Char? = null
        var started = false
        var redirected = false
        fun end() {
            if (started && !redirected) out.last().add(word.toString())
            if (started) redirected = false
            word.clear()
            started = false
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null else word.append(c)
                c == '\'' || c == '"' -> { quote = c; started = true }
                c == '\\' && i + 1 < text.length -> { word.append(text[++i]); started = true }
                c == ' ' || c == '\t' -> end()
                c == '<' || c == '>' -> { end(); redirected = true }
                c in ";|&\n()`" -> { end(); redirected = false; if (out.last().isNotEmpty()) out.add(mutableListOf()) }
                else -> { word.append(c); started = true }
            }
            i++
        }
        end()
        return out.filter { it.isNotEmpty() }
    }
}

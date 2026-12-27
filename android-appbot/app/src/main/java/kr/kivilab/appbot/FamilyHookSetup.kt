package kr.kivilab.appbot

import java.io.File

/** The paths the setup works on. The caller passes them in, so a unit test can use a temporary folder. */
data class FamilyHookPaths(
    val hookScript: File,      // where wk-family-hook.sh is written
    val shellGate: File,       // the app's wkharness-lite.sh, the gate ExecTool's CoreCommandGate uses
    val workDir: File,         // the sector's own work folder
    val agyHooksJson: File,    // the agy hooks file, normally ~/.gemini/config/hooks.json
    val codexHooksJson: File,  // the codex hooks file, normally ~/.codex/hooks.json
)

sealed interface FamilyHookResult {
    data object Ready : FamilyHookResult
    data class NotReady(val reason: String) : FamilyHookResult
}

/**
 * Writes the phone hook script and merges one PreToolUse entry into each family's hooks file, before a sector starts.
 * Merge only: every entry this setup does not own stays where it is. An unreadable hooks file is left untouched.
 * AgyDispatch must not start a run unless [ensureReady] returns [FamilyHookResult.Ready].
 */
object FamilyHookSetup {
    const val SCRIPT_NAME = "wk-family-hook.sh"
    private const val AGY_KEY = "wkharness"
    private const val AGY_TIMEOUT = 30
    private const val CODEX_TIMEOUT = 20 // the first call of a boot runs the gate twice

    fun ensureReady(paths: FamilyHookPaths, scriptText: String): FamilyHookResult {
        if (scriptText.isBlank()) return FamilyHookResult.NotReady("the hook script text is empty")
        if (!paths.shellGate.isFile || paths.shellGate.length() == 0L) {
            return FamilyHookResult.NotReady("the shell gate is missing or empty: ${paths.shellGate.path}")
        }
        val agyCmd = commandFor("agy", paths)
        val codexCmd = commandFor("codex", paths)
        // Every read and every shape check happens before the first write, so a refusal leaves all files as they were.
        val agyIn = readDoc(paths.agyHooksJson)
            ?: return FamilyHookResult.NotReady("${paths.agyHooksJson.path} is not plain JSON; left untouched")
        val codexIn = readDoc(paths.codexHooksJson)
            ?: return FamilyHookResult.NotReady("${paths.codexHooksJson.path} is not plain JSON; left untouched")
        val agyOut = LinkedHashMap(agyIn).apply { put(AGY_KEY, agyBlock(agyCmd)) }
        val codexOut = mergeCodex(codexIn, codexCmd)
            ?: return FamilyHookResult.NotReady("${paths.codexHooksJson.path} has an unexpected hooks shape; left untouched")
        try {
            writeIfChanged(paths.hookScript, scriptText)
            writeIfChanged(paths.agyHooksJson, MiniJson.write(agyOut) + "\n")
            writeIfChanged(paths.codexHooksJson, MiniJson.write(codexOut) + "\n")
        } catch (e: Exception) {
            return FamilyHookResult.NotReady("a hook file could not be written: ${e.message}")
        }
        return verify(paths, scriptText, agyCmd, codexCmd)
    }

    /** The command a family runs: the script, the family, the mode, the gate and the work folder, all quoted. */
    fun commandFor(family: String, paths: FamilyHookPaths): String =
        "sh \"${paths.hookScript.path}\" $family pre \"${paths.shellGate.path}\" \"${paths.workDir.path}\""

    private fun agyBlock(cmd: String): Map<String, Any?> = mapOf(
        "PreToolUse" to listOf(
            mapOf("matcher" to ".*", "hooks" to listOf(mapOf("type" to "command", "command" to cmd, "timeout" to MiniJson.Num(AGY_TIMEOUT.toString())))),
        ),
    )

    private fun codexGroup(cmd: String): Map<String, Any?> = mapOf(
        "matcher" to ".*",
        "hooks" to listOf(
            mapOf("type" to "command", "command" to cmd, "timeout" to MiniJson.Num(CODEX_TIMEOUT.toString()), "statusMessage" to "wk family hook"),
        ),
    )

    /** Replaces only this setup's own PreToolUse entries; every other event and every foreign entry stays. */
    @Suppress("UNCHECKED_CAST")
    private fun mergeCodex(doc: Map<String, Any?>, cmd: String): Map<String, Any?>? {
        val hooksAny = doc["hooks"]
        if (hooksAny != null && hooksAny !is Map<*, *>) return null
        val hooks = LinkedHashMap((hooksAny as? Map<String, Any?>) ?: emptyMap())
        val preAny = hooks["PreToolUse"]
        if (preAny != null && preAny !is List<*>) return null
        val kept = (preAny as? List<*>).orEmpty().mapNotNull { dropOwned(it) }
        hooks["PreToolUse"] = listOf(codexGroup(cmd)) + kept
        return LinkedHashMap(doc).apply { put("hooks", hooks) }
    }

    /** A group without this setup's entries is kept as it is; a group whose only entry is ours is dropped. */
    private fun dropOwned(group: Any?): Any? {
        if (group !is Map<*, *>) return group
        val entries = group["hooks"] as? List<*> ?: return group
        val rest = entries.filterNot { isOwned(it) }
        if (rest.isEmpty()) return null
        if (rest.size == entries.size) return group
        return LinkedHashMap(group as Map<*, *>).apply { put("hooks", rest) }
    }

    private fun isOwned(entry: Any?): Boolean =
        entry is Map<*, *> && (entry["command"] as? String)?.contains(SCRIPT_NAME) == true

    private fun verify(paths: FamilyHookPaths, scriptText: String, agyCmd: String, codexCmd: String): FamilyHookResult {
        if (readText(paths.hookScript) != scriptText) return FamilyHookResult.NotReady("the hook script did not read back the same")
        val agyEntry = readDoc(paths.agyHooksJson)?.get(AGY_KEY)
        if (agyEntry != agyBlock(agyCmd)) return FamilyHookResult.NotReady("the agy PreToolUse entry did not read back")
        val codexDoc = readDoc(paths.codexHooksJson) ?: return FamilyHookResult.NotReady("the codex hooks file did not read back")
        val pre = (codexDoc["hooks"] as? Map<*, *>)?.get("PreToolUse") as? List<*>
        val wired = pre.orEmpty().any { g -> (g as? Map<*, *>)?.get("hooks").let { hs -> (hs as? List<*>).orEmpty().any { (it as? Map<*, *>)?.get("command") == codexCmd } } }
        if (!wired) return FamilyHookResult.NotReady("the codex PreToolUse entry did not read back")
        return FamilyHookResult.Ready
    }

    /** A missing file is an empty object; a file that is not a plain JSON object gives null. */
    @Suppress("UNCHECKED_CAST")
    private fun readDoc(file: File): Map<String, Any?>? = try {
        if (!file.exists()) LinkedHashMap()
        else {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) LinkedHashMap() else MiniJson.parse(text) as? Map<String, Any?>
        }
    } catch (e: Exception) {
        null
    }

    private fun readText(file: File): String? = try {
        file.readText(Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    private fun writeIfChanged(file: File, text: String) {
        if (file.isFile && file.readText(Charsets.UTF_8) == text) return
        file.parentFile?.mkdirs()
        // A hook file cut short by a crash would leave the family without its gate, so the finished text is renamed into place.
        val part = File(file.path + ".part")
        part.writeText(text, Charsets.UTF_8)
        if (!part.renameTo(file)) {
            part.delete()
            throw java.io.IOException("rename failed: ${file.path}")
        }
    }
}

/** A small JSON reader and writer: objects, arrays, strings, numbers, true, false and null. Enough for the hooks files. */
internal object MiniJson {
    /** A number kept as its own text, so a value read from a file is written back unchanged. */
    data class Num(val raw: String)

    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipWs()
        require(reader.atEnd()) { "trailing text after the JSON value" }
        return value
    }

    fun write(value: Any?): String = StringBuilder().also { emit(value, it, 0) }.toString()

    private fun emit(value: Any?, sb: StringBuilder, depth: Int) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value.toString())
            is Num -> sb.append(value.raw)
            is String -> quote(value, sb)
            is Map<*, *> -> {
                if (value.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(",\n")
                    first = false
                    indent(sb, depth + 1)
                    quote(k as String, sb)
                    sb.append(": ")
                    emit(v, sb, depth + 1)
                }
                sb.append('\n')
                indent(sb, depth)
                sb.append('}')
            }
            is List<*> -> {
                if (value.isEmpty()) { sb.append("[]"); return }
                sb.append("[\n")
                var first = true
                for (v in value) {
                    if (!first) sb.append(",\n")
                    first = false
                    indent(sb, depth + 1)
                    emit(v, sb, depth + 1)
                }
                sb.append('\n')
                indent(sb, depth)
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported JSON value: ${value::class.java.name}")
        }
    }

    private fun indent(sb: StringBuilder, depth: Int) {
        repeat(depth) { sb.append("  ") }
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Reader(private val s: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= s.length

        fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun peek(): Char {
            skipWs()
            require(i < s.length) { "unexpected end of JSON" }
            return s[i]
        }

        fun value(): Any? = when (peek()) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> num()
        }

        private fun word(w: String, v: Any?): Any? {
            require(s.startsWith(w, i)) { "bad literal at $i" }
            i += w.length
            return v
        }

        private fun num(): Num {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            require(i > start) { "bad value at $i" }
            return Num(s.substring(start, i))
        }

        private fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            if (peek() == '}') { i++; return m }
            while (true) {
                require(peek() == '"') { "key expected at $i" }
                val k = str()
                require(peek() == ':') { "colon expected at $i" }
                i++
                m[k] = value()
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> throw IllegalArgumentException("bad object at $i")
                }
            }
        }

        private fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            if (peek() == ']') { i++; return l }
            while (true) {
                l.add(value())
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> throw IllegalArgumentException("bad array at $i")
                }
            }
        }

        private fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c != '\\') { sb.append(c); continue }
                require(i < s.length) { "bad escape" }
                when (val e = s[i++]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'u' -> {
                        require(i + 4 <= s.length) { "bad unicode escape" }
                        sb.append(s.substring(i, i + 4).toInt(16).toChar())
                        i += 4
                    }
                    '"', '\\', '/' -> sb.append(e)
                    else -> throw IllegalArgumentException("bad escape at $i")
                }
            }
        }
    }
}

package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Android's regular expressions refuse a literal brace that is not escaped; the desktop Java of these tests accepts it.
 * So a pattern that passes every test here can stop the app when its object is first used. This reads the app's sources.
 */
class RegexBraceTest {
    private val call = Regex("\\b(?:Regex|Pattern\\.compile)\\s*\\(")
    private val quantifier = Regex("\\{\\d+(?:,\\d*)?\\}")

    /** The text of the string literals that start a pattern at [from]; a Kotlin template counts as one letter. */
    private fun literal(source: String, from: Int): String {
        val out = StringBuilder()
        var i = from
        fun space() { while (i < source.length && source[i].isWhitespace()) i++ }
        fun template(): Boolean {
            if (source[i] != '$' || i + 1 >= source.length) return false
            if (source[i + 1] == '{') {
                var depth = 0
                i++
                do { if (source[i] == '{') depth++ else if (source[i] == '}') depth--; i++ } while (depth > 0 && i < source.length)
            } else if (source[i + 1].isLetter() || source[i + 1] == '_') {
                i++
                while (i < source.length && (source[i].isLetterOrDigit() || source[i] == '_')) i++
            } else return false
            return true
        }
        while (true) {
            space()
            if (source.startsWith("\"\"\"", i)) {
                i += 3
                while (i < source.length && !source.startsWith("\"\"\"", i)) {
                    if (source.startsWith("\${'$'}", i)) { out.append('$'); i += 6 } else if (template()) out.append('x') else out.append(source[i++])
                }
                i += 3
            } else if (i < source.length && source[i] == '"') {
                i++
                while (i < source.length && source[i] != '"') {
                    if (source[i] == '\\') {
                        val c = source[i + 1]
                        if (c == 'u') { out.append('x'); i += 6 } else { out.append(when (c) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> c }); i += 2 }
                    } else if (template()) out.append('x') else out.append(source[i++])
                }
                i++
            } else return out.toString()
            space()
            if (i < source.length && source[i] == '+') i++ else return out.toString()
        }
    }

    /** The place of the first brace Android would refuse, or null. */
    private fun bare(pattern: String): Int? {
        var i = 0
        var inClass = 0
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\\') {
                val next = pattern.getOrNull(i + 1)
                i = if (next != null && next in "pPxN" && pattern.getOrNull(i + 2) == '{') pattern.indexOf('}', i) + 1 else i + 2
                continue
            }
            if (c == '[') inClass++ else if (c == ']' && inClass > 0) inClass-- else if (c == '{' || c == '}') {
                val count = if (c == '{' && inClass == 0) quantifier.find(pattern, i)?.takeIf { it.range.first == i } else null
                if (count == null) return i
                i = count.range.last + 1
                continue
            }
            i++
        }
        return null
    }

    @Test fun theCheckSeesABareBrace() {
        for (p in listOf("\\$\\{HOME}", "a}", "[\\s:{}]+", "x{y", "\\{a}")) assertNotNull(p, bare(p))
        for (p in listOf("\\$\\{HOME\\}", "a{2}", "a{1,}b{2,3}?", "\\p{L}+", "[\\s:\\{\\}]+", "\\{\\d+\\}")) assertNull(p, bare(p))
    }

    @Test fun noPatternOfTheAppHoldsABareBrace() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        var read = 0
        val bad = root.walkTopDown().filter { it.extension == "kt" || it.extension == "java" }.flatMap { file ->
            val source = file.readText()
            call.findAll(source).mapNotNull { m ->
                val pattern = literal(source, m.range.last + 1)
                if (pattern.isNotEmpty()) read++
                bare(pattern)?.let { "${file.name}:${source.take(m.range.first).count { it == '\n' } + 1}: $pattern" }
            }.toList()
        }.toList()
        assertTrue("patterns read: $read", read > 100)
        assertEquals("", bad.joinToString("\n"))
    }
}

package kr.kivilab.appbot

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException

/**
 * Whether a command's words lead into the app's record folder `files/sessions`, or a recursive read starts above it.
 * This is a check of words and no wall. Ordinary files under the work folder, also ones named `sessions`, are not touched.
 */
internal object PrivatePaths {
    private const val PRIVATE = "sessions"
    private const val MAX_BASES = 16
    // One budget for all wildcard expansions in a command, including the recursive check.
    // Literal paths do not enumerate directories. Do not truncate an ordinary 257-file glob.
    private const val MAX_VISITS = 4096
    private class WalkIncomplete : IllegalStateException("Private path traversal incomplete")
    internal class WalkBudget(private val limit: Int = MAX_VISITS) {
        private var visits = 0
        fun visit() { if (visits >= limit) throw WalkIncomplete(); visits++ }
    }
    private val SEPARATORS = Regex("[\\s;&|<>()\"'`,=:\\{\\}]+")
    private val QUOTING = Regex("[\"'\\\\]")
    private val HOME = Regex("\\$\\{HOME\\}|\\\$HOME(?![A-Za-z0-9_])")
    private val PWD = Regex("\\$\\{PWD\\}|\\\$PWD(?![A-Za-z0-9_])")
    private val TILDE = Regex("(?<![^\\s\"'=(:;&|<>])~(?![^/\\s\"');&|<>])")

    /** [start] is the folder the command starts in, [home] its HOME, [files] the app's files folder. */
    fun names(text: String, start: File, home: File, files: File, budget: WalkBudget = WalkBudget()): Boolean {
        return try {
            val target = real(File(files, PRIVATE)) ?: return true
            // twice: as written, and with the quoting a shell would remove taken out
            listOf(text, text.replace(QUOTING, "")).distinct().any { leads(it, start, home, target, budget) } ||
                RecursiveRead.fromAbove(expand(text, start, home), start, home, target, budget = budget)
        } catch (_: WalkIncomplete) { true }
    }

    private fun expand(text: String, start: File, home: File): String =
        text.replace(HOME) { home.path }.replace(PWD) { start.path }.replace(TILDE) { home.path }

    private fun leads(text: String, start: File, home: File, target: File, budget: WalkBudget): Boolean {
        val expanded = expand(text, start, home)
        val bases = listOfNotNull(real(start), real(home)).toMutableList()
        val seen = HashSet<String>() // words already tried from these bases
        for (word in expanded.split(SEPARATORS)) {
            if (word.isEmpty() || word.length > 1024 || !seen.add(word)) continue
            val found = if (word.startsWith("/")) walk(File("/"), word, budget) else bases.flatMap { walk(it, word, budget) }
            for (file in found.mapNotNull(::real)) {
                if (file == target || file.path.startsWith(target.path + File.separator)) return true
                // a folder a word names is a folder a later word may start from (`cd ..`, a path joined in parts)
                if (file.isDirectory && file !in bases && bases.size < MAX_BASES) { bases.add(file); seen.clear() }
            }
        }
        return false
    }

    internal fun real(file: File): File? = runCatching { file.canonicalFile }.getOrNull()

    /** The files [path] means from [base]; a part with `*`, `?` or `[` means every name it matches. */
    internal fun walk(base: File, path: String, budget: WalkBudget = WalkBudget()): List<File> {
        var at = listOf(base)
        for (part in path.split('/')) {
            if (part.isEmpty()) continue
            val pattern = if (part.any { it == '*' || it == '?' || it == '[' }) glob(part) else null
            at = if (pattern == null) at.map { File(it, part) } else {
                val found = ArrayList<File>()
                for (d in at) {
                    budget.visit()
                    try {
                        Files.newDirectoryStream(d.toPath()).use { entries ->
                            for (entry in entries) {
                                budget.visit()
                                val f = entry.toFile()
                                if (pattern.matches(f.name)) found.add(f)
                            }
                        }
                    } catch (_: NoSuchFileException) { /* no matching directory */ }
                    catch (_: NotDirectoryException) { /* ordinary non-directory */ }
                    catch (_: IOException) { throw WalkIncomplete() }
                    catch (_: DirectoryIteratorException) { throw WalkIncomplete() }
                    catch (_: SecurityException) { throw WalkIncomplete() }
                }
                found
            }
        }
        return at
    }

    private fun glob(part: String): Regex? = runCatching {
        Regex(buildString {
            var inClass = false
            for (c in part) when {
                inClass -> { if (c == ']') inClass = false; if (c == '\\') append("\\\\") else append(c) }
                c == '[' -> { inClass = true; append('[') }
                c == '*' -> append(".*")
                c == '?' -> append('.')
                else -> append(Regex.escape(c.toString()))
            }
        }.replace("[!", "[^"))
    }.getOrNull()
}

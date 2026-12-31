package kr.kivilab.appbot

import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.Path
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
    enum class Verdict { CLEAR, MATCH, LIMIT, UNVERIFIED }
    private class WalkIncomplete(val verdict: Verdict) : IllegalStateException("Private path traversal incomplete")
    internal class WalkBudget(private val limit: Int = MAX_VISITS,
                              private val allowDeniedOpen: Boolean = false,
                              private val opener: (Path) -> DirectoryStream<Path> = { Files.newDirectoryStream(it) }) {
        private var visits = 0
        fun visit() { if (visits >= limit) throw WalkIncomplete(Verdict.LIMIT); visits++ }
        fun open(d: File): DirectoryStream<Path>? = try {
            opener(d.toPath())
        } catch (_: NoSuchFileException) { null }
        catch (_: NotDirectoryException) { null }
        catch (_: AccessDeniedException) { if (allowDeniedOpen) null else throw WalkIncomplete(Verdict.UNVERIFIED) }
        catch (_: IOException) { throw WalkIncomplete(Verdict.UNVERIFIED) }
        catch (_: SecurityException) { throw WalkIncomplete(Verdict.UNVERIFIED) }
    }
    private val SEPARATORS = Regex("[\\s;&|<>()\"'`,=:\\{\\}]+")
    private val QUOTING = Regex("[\"'\\\\]")
    private val HOME = Regex("\\$\\{HOME\\}|\\\$HOME(?![A-Za-z0-9_])")
    private val PWD = Regex("\\$\\{PWD\\}|\\\$PWD(?![A-Za-z0-9_])")
    private val TILDE = Regex("(?<![^\\s\"'=(:;&|<>])~(?![^/\\s\"');&|<>])")

    /** [start] is the folder the command starts in, [home] its HOME, [files] the app's files folder. */
    fun names(text: String, start: File, home: File, files: File, budget: WalkBudget = WalkBudget()): Boolean =
        verdict(text, start, home, files, budget) != Verdict.CLEAR

    fun verdict(text: String, start: File, home: File, files: File, budget: WalkBudget = WalkBudget()): Verdict {
        return try {
            val target = real(File(files, PRIVATE)) ?: return Verdict.UNVERIFIED
            val match = listOf(text, text.replace(QUOTING, "")).distinct().any { leads(it, start, home, target, budget) } ||
                RecursiveRead.fromAbove(expand(text, start, home), start, home, target, budget = budget)
            if (match) Verdict.MATCH else Verdict.CLEAR
        } catch (e: WalkIncomplete) { e.verdict }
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
                    val stream = budget.open(d) ?: continue
                    try {
                        stream.use { entries ->
                            for (entry in entries) {
                                budget.visit()
                                val f = entry.toFile()
                                if (pattern.matches(f.name)) found.add(f)
                            }
                        }
                    } catch (_: IOException) { throw WalkIncomplete(Verdict.UNVERIFIED) }
                    catch (_: DirectoryIteratorException) { throw WalkIncomplete(Verdict.UNVERIFIED) }
                    catch (_: SecurityException) { throw WalkIncomplete(Verdict.UNVERIFIED) }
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

package kr.kivilab.appbot

import java.io.File

/**
 * Whether a command's words lead into the app's record folder `files/sessions`, however they spell the way: by name from
 * the folder the command starts in, up with `..`, from `$HOME`, `~` or `$PWD`, after a `cd`, through a link or a pattern.
 *
 * This is a check of words and no wall: a name built while the program runs, or a recursive read of a parent folder,
 * passes it. Ordinary files under the work folder, also ones named `sessions`, are not touched.
 */
internal object PrivatePaths {
    private const val PRIVATE = "sessions"
    private const val MAX_BASES = 16
    private const val MAX_MATCHES = 256
    private val SEPARATORS = Regex("[\\s;&|<>()\"'`,=:{}]+")
    private val QUOTING = Regex("[\"'\\\\]")
    private val HOME = Regex("\\$\\{HOME}|\\\$HOME(?![A-Za-z0-9_])")
    private val PWD = Regex("\\$\\{PWD}|\\\$PWD(?![A-Za-z0-9_])")
    private val TILDE = Regex("(?<![^\\s\"'=(:;&|<>])~(?![^/\\s\"');&|<>])")

    /** [start] is the folder the command starts in, [home] its HOME, [files] the app's files folder. */
    fun names(text: String, start: File, home: File, files: File): Boolean {
        val target = real(File(files, PRIVATE)) ?: return true
        // twice: as written, and with the quoting a shell would remove taken out
        return listOf(text, text.replace(QUOTING, "")).distinct().any { leads(it, start, home, target) }
    }

    private fun leads(text: String, start: File, home: File, target: File): Boolean {
        val expanded = text.replace(HOME) { home.path }.replace(PWD) { start.path }.replace(TILDE) { home.path }
        val bases = listOfNotNull(real(start), real(home)).toMutableList()
        val seen = HashSet<String>() // words already tried from these bases
        for (word in expanded.split(SEPARATORS)) {
            if (word.isEmpty() || word.length > 1024 || !seen.add(word)) continue
            val found = if (word.startsWith("/")) walk(File("/"), word) else bases.flatMap { walk(it, word) }
            for (file in found.mapNotNull(::real)) {
                if (file == target || file.path.startsWith(target.path + File.separator)) return true
                // a folder a word names is a folder a later word may start from (`cd ..`, a path joined in parts)
                if (file.isDirectory && file !in bases && bases.size < MAX_BASES) { bases.add(file); seen.clear() }
            }
        }
        return false
    }

    private fun real(file: File): File? = runCatching { file.canonicalFile }.getOrNull()

    /** The files [path] means from [base]; a part with `*`, `?` or `[` means every name it matches. */
    private fun walk(base: File, path: String): List<File> {
        var at = listOf(base)
        for (part in path.split('/')) {
            if (part.isEmpty()) continue
            val pattern = if (part.any { it == '*' || it == '?' || it == '[' }) glob(part) else null
            at = if (pattern == null) at.map { File(it, part) }
            else at.flatMap { d -> d.list()?.filter(pattern::matches)?.map { File(d, it) }.orEmpty() }.take(MAX_MATCHES)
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

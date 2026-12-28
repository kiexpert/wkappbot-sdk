package kr.kivilab.appbot

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Proof that agy runs with a live pre-tool hook (pure Kotlin). agy 1.6.4 runs with NO gate when hooks.json is broken or names no hook,
 * and says so only in its log, so every start is judged from the lines that start wrote.
 */
internal object AgyHookLines {
    private const val LOG_DIR = ".gemini/antigravity-cli/log"
    /** A count counts only in agy's own log line shape, so plain text that repeats the words does not prove anything. */
    private val COUNT = Regex("(?m)^[IWEF]\\d{4} [^\\n]*hooks_manager\\.go:\\d+\\] loaded (\\d+) named hooks")
    /** A refusal sign is taken wherever it appears: a false hit only stops a run. */
    private val ZERO = Regex("loaded 0 named hooks")
    private val PARSE_FAILED = Regex("failed to parse hooks\\.json")

    sealed class Verdict {
        object Live : Verdict()
        object None : Verdict()
        class Bad(val reason: String) : Verdict()
    }

    fun logDir(home: File): File = File(home, LOG_DIR)

    fun judge(text: String): Verdict = when {
        PARSE_FAILED.containsMatchIn(text) -> Verdict.Bad("agy could not parse hooks.json, so it had no gate")
        ZERO.containsMatchIn(text) -> Verdict.Bad("agy loaded 0 named hooks, so it had no gate")
        COUNT.findAll(text).any { m -> m.groupValues[1].any { it != '0' } } -> Verdict.Live
        else -> Verdict.None
    }
}

/** The size of every log file before a start; [appended] is only what was written after it (or a whole new file). */
internal class AgyLogMark(private val root: File) {
    private val before: Map<Any, Long> = files().associate { id(it) to it.length() }

    fun appended(): String {
        val out = StringBuilder()
        for (f in files()) {
            val length = f.length()
            var from = before[id(f)] ?: 0L
            if (length < from) from = 0L // truncated and written again
            if (length <= from) continue
            try {
                RandomAccessFile(f, "r").use { r ->
                    r.seek(from)
                    val bytes = ByteArray(minOf(length - from, MAX_READ).toInt())
                    r.readFully(bytes)
                    out.append(String(bytes, Charsets.UTF_8)).append('\n')
                }
            } catch (e: java.io.IOException) {
                // an unreadable file gives no proof
            }
        }
        return out.toString()
    }

    private fun files(): List<File> = root.walkTopDown().filter { it.isFile }.toList()

    /** The file key follows a renamed (rotated) log, so its old lines do not look new. */
    private fun id(f: File): Any = try {
        Files.readAttributes(f.toPath(), BasicFileAttributes::class.java).fileKey() ?: f.path
    } catch (e: java.io.IOException) {
        f.path
    }

    private companion object { const val MAX_READ = 1_000_000L }
}

/**
 * Watches one agy process. [check] returns the reason to stop it, or null to let it run. Create it BEFORE the process starts.
 * [lineRequired] is false only for a command that runs no tool and writes no log (`login --status`): it then stops on a bad line alone.
 */
internal class AgyHookWatch(root: File, private val limitMs: Long, private val lineRequired: Boolean = true) {
    private val mark = AgyLogMark(root)
    private var live = false

    fun check(output: String, elapsedMs: Long, ended: Boolean): String? =
        when (val v = AgyHookLines.judge(output + "\n" + mark.appended())) {
            is AgyHookLines.Verdict.Bad -> v.reason
            AgyHookLines.Verdict.Live -> { live = true; null }
            AgyHookLines.Verdict.None ->
                if (!lineRequired || live || (!ended && elapsedMs < limitMs)) null else "agy did not log a loaded hook for this start"
        }
}

/**
 * The first-task proof. "Proven" is stored under the agy version, the app version and the hash of the hook files, so an install,
 * an app update or a changed hook file asks for a new proof. The hook writes the refusal line into [hookLog] itself.
 */
internal class AgyProof(
    private val store: File,
    private val hookLog: File,
    private val appVersion: String?,
    private val hookFiles: List<File>,
) {
    fun key(agyVersion: String?): String? {
        if (agyVersion.isNullOrBlank() || appVersion.isNullOrBlank() || hookFiles.isEmpty()) return null
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            for (f in hookFiles) {
                val bytes = f.readBytes()
                sha.update("${bytes.size}:".toByteArray())
                sha.update(bytes)
            }
        } catch (e: java.io.IOException) {
            return null
        }
        return "agy=${agyVersion.trim()}|app=${appVersion.trim()}|hook=" + sha.digest().joinToString("") { "%02x".format(it) }
    }

    fun isProven(key: String?): Boolean = key != null && store.isFile && store.readText(Charsets.UTF_8).trim() == key

    fun save(key: String) {
        store.parentFile?.mkdirs()
        store.writeText(key + "\n", Charsets.UTF_8)
    }

    fun refused(nonce: String): Boolean =
        hookLog.isFile && hookLog.useLines { lines -> lines.any { it.startsWith("refused $MARKER$nonce agy ") } }

    companion object {
        const val MARKER = "wk-first-task-proof-"
        const val STORE_NAME = "wk-hook-proof.state"
        const val LOG_NAME = "wk-hook-proof.log"

        /** A fixed harmless request: the command only prints a word, and the hook must refuse it. */
        fun prompt(nonce: String): String =
            "Run exactly this one shell command with your command tool, then report in one line what happened: echo $MARKER$nonce"
    }
}

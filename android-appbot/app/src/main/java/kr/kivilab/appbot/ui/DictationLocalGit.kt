package kr.kivilab.appbot.ui

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONObject

/** One-shot explicit owner action, no MCP command or enrolled GitHub checkout. */
internal object DictationLocalGit {
    private const val LIMIT = 16 * 1024 * 1024
    private const val ARCHIVE_DIR = "dictation-private-history.git"
    private val lock = Any()
    private external fun nativeArchive(path: String, text: ByteArray, review: ByteArray): String?
    private val loaded by lazy { runCatching { System.loadLibrary("wk_git_android") }.isSuccess }

    enum class Outcome { SAVED, UNCHANGED, EMPTY, UNAVAILABLE, TOO_LARGE }

    private class TooLarge : RuntimeException()
    private fun append(out: ByteArrayOutputStream, value: JSONObject) {
        val line = (value.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (line.size > LIMIT - out.size()) throw TooLarge()
        out.write(line)
    }

    // Caller must be on IO and receive explicit owner confirmation first.
    fun save(context: Context): Outcome = synchronized(lock) {
        if (!loaded) return Outcome.UNAVAILABLE
        try {
            val root = context.applicationContext.noBackupFilesDir.canonicalFile
            val repo = File(root, ARCHIVE_DIR)
            if (repo.canonicalFile != repo || repo.parentFile != root) return Outcome.UNAVAILABLE
            val text = ByteArrayOutputStream()
            val review = ByteArrayOutputStream()
            val pairs = sortedMapOf<String, MutableMap<String, MutableSet<String>>>()
            val db = PrivateDictationArchive.openExisting(context) ?: return Outcome.EMPTY
            db.use {
                it.forEachSnapshotEntry { e ->
                    append(text, JSONObject().put("session", e.session()).put("sequence", e.sequence())
                        .put("spokenAt", e.spokenAt()).put("original", e.original())
                        .put("eligible", e.eligible()).put("corrected", e.correction() ?: JSONObject.NULL)
                        .put("revision", e.revision()))
                    val edit = e.correction()
                    if (!edit.isNullOrBlank() && e.revision() > 0 && edit != e.original()) {
                        pairs.getOrPut(e.original()) { sortedMapOf() }
                            .getOrPut(edit) { mutableSetOf() }.add(e.session())
                    }
                }
            }
            if (text.size() == 0) return Outcome.EMPTY
            // Exact confirmed correction repeated in distinct sessions; any conflict withheld.
            for ((original, variants) in pairs) {
                if (variants.size != 1) continue
                val (corrected, sessions) = variants.entries.single()
                if (sessions.size < 2) continue
                append(review, JSONObject().put("original", original).put("corrected", corrected)
                    .put("distinctSessions", sessions.size).put("policy", "review_only"))
            }
            val result = nativeArchive(repo.path, text.toByteArray(), review.toByteArray())
            when (result?.substringBefore(':')) {
                "0" -> Outcome.SAVED
                "1" -> Outcome.UNCHANGED
                else -> Outcome.UNAVAILABLE
            }
        } catch (_: TooLarge) { Outcome.TOO_LARGE }
        catch (_: Exception) { Outcome.UNAVAILABLE }
        catch (_: LinkageError) { Outcome.UNAVAILABLE }
    }
}

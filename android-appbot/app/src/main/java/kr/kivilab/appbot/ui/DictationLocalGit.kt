package kr.kivilab.appbot.ui

import android.content.Context
import android.os.CancellationSignal
import android.os.OperationCanceledException
import java.util.concurrent.atomic.AtomicBoolean
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import org.json.JSONObject

/** Explicit owner action only. Local snapshot and streaming Git, never network or raw audio. */
internal object DictationLocalGit {
    private const val ARCHIVE_DIR = "dictation-private-history.git"
    private const val STAGE_PREFIX = ".dictation-stage-"
    private val lock = Any()
    private external fun nativeArchiveFiles(path: String, text: String, review: String): String?
    private val loaded by lazy { runCatching { System.loadLibrary("wk_git_android") }.isSuccess }

    enum class Outcome { SAVED, UNCHANGED, EMPTY, UNAVAILABLE, PAUSE_REQUIRED }
    private class CaptureActive : RuntimeException()

    private fun append(out: OutputStream, value: JSONObject) {
        out.write((value.toString() + "\n").toByteArray(Charsets.UTF_8))
    }
    private fun privateText(path: Path): OutputStream {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE)))
        return BufferedOutputStream(Files.newOutputStream(path, StandardOpenOption.WRITE), 64 * 1024)
    }
    private fun deleteStage(stage: Path) {
        // Files.walk does not follow symlinks, including a replaced stage root.
        Files.walk(stage).use { it.sorted(Comparator.reverseOrder()).forEach { path -> Files.deleteIfExists(path) } }
    }

    // Caller on IO after explicit owner confirmation. Never materialize all rows in RAM.
    // A failed snapshot/publish retains the SQLite original and prior Git ref.
    fun save(context: Context, captureIdle: () -> Boolean): Outcome = synchronized(lock) {
        if (!loaded) return Outcome.UNAVAILABLE
        var stage: Path? = null
        try {
            val root = context.applicationContext.noBackupFilesDir.canonicalFile
            val repo = File(root, ARCHIVE_DIR)
            if (repo.canonicalFile != repo || repo.parentFile != root) return Outcome.UNAVAILABLE
            val source = root.toPath().resolve("dictation-transcript-v1.db")
            if (Files.notExists(source, NOFOLLOW_LINKS)) return Outcome.EMPTY
            if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) return Outcome.UNAVAILABLE
            Files.newDirectoryStream(root.toPath(), "$STAGE_PREFIX*").use { stream ->
                stream.forEach { stale -> deleteStage(stale) }
            }
            val dir = Files.createTempDirectory(root.toPath(), STAGE_PREFIX,
                PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE)))
            stage = dir
            val snapshot = dir.resolve("snapshot.sqlite")
            val copy = PrivateDictationArchive.copyForLocalGit(context, snapshot.toFile())
            if (copy == PrivateDictationArchive.SnapshotResult.UNAVAILABLE) return Outcome.UNAVAILABLE
            val legacy = copy == PrivateDictationArchive.SnapshotResult.UNSUPPORTED
            if (legacy && !captureIdle()) return Outcome.PAUSE_REQUIRED
            val textPath = dir.resolve("transcript.jsonl")
            val reviewPath = dir.resolve("review-candidates.jsonl")
            var hasRows = false
            val snapshotDb = (if (legacy) PrivateDictationArchive.openExisting(context)
                else PrivateDictationArchive.openLocalGitSnapshot(snapshot.toFile())) ?: return Outcome.UNAVAILABLE
            val cancellation = if (legacy) CancellationSignal() else null
            val done = AtomicBoolean(false)
            fun stillSafe() {
                if (legacy && (!captureIdle() || cancellation?.isCanceled == true)) throw CaptureActive()
            }
            // On old SQLite only, cancel even an aggregate query that has not yielded
            // any rows if the owner starts a recording mid-save.
            val watcher = cancellation?.let { signal ->
                Thread({
                    try {
                        while (!done.get()) {
                            if (!runCatching(captureIdle).getOrDefault(false)) { signal.cancel(); break }
                            Thread.sleep(25)
                        }
                    } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                }, "dictation-legacy-snapshot-cancel").apply { isDaemon = true; start() }
            }
            try { snapshotDb.use { db ->
                val write = {
                    stillSafe()
                    privateText(textPath).use { text ->
                        db.forEachImmutableSnapshotEntry(cancellation) { e ->
                            stillSafe()
                            hasRows = true
                            append(text, JSONObject().put("session", e.session()).put("sequence", e.sequence())
                                .put("spokenAt", e.spokenAt()).put("original", e.original())
                                .put("eligible", e.eligible()).put("corrected", e.correction() ?: JSONObject.NULL)
                                .put("revision", e.revision()))
                        }
                    }
                    // SQLite groups the immutable snapshot; no unbounded Kotlin correction map.
                    privateText(reviewPath).use { review ->
                        db.forEachReviewCandidate(cancellation) { candidate ->
                            stillSafe()
                            append(review, JSONObject().put("original", candidate.original()).put("corrected", candidate.corrected())
                                .put("distinctSessions", candidate.distinctSessions()).put("policy", "review_only"))
                        }
                    }
                    stillSafe()
                }
                if (legacy) db.withLegacySnapshot(write) else write()
            }} catch (e: OperationCanceledException) {
                if (legacy && cancellation?.isCanceled == true) throw CaptureActive()
                throw e
            } finally {
                done.set(true); watcher?.interrupt()
                watcher?.join(1000)
            }
            if (!hasRows) return Outcome.EMPTY
            // The read snapshot is closed before Git writes; capture need not wait for compression/ref update.
            when (nativeArchiveFiles(repo.path, textPath.toString(), reviewPath.toString())?.substringBefore(':')) {
                "0" -> Outcome.SAVED
                "1" -> Outcome.UNCHANGED
                else -> Outcome.UNAVAILABLE
            }
        } catch (_: CaptureActive) { Outcome.PAUSE_REQUIRED }
        catch (_: Exception) { Outcome.UNAVAILABLE }
        catch (_: LinkageError) { Outcome.UNAVAILABLE }
        finally { stage?.let { runCatching { deleteStage(it) } } }
    }
}

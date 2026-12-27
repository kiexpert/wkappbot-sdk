package kr.kivilab.appbot.ui

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

private fun changedTime(path: Path): FileTime? =
    try { Files.getAttribute(path, "unix:ctime", NOFOLLOW_LINKS) as? FileTime }
    catch (_: UnsupportedOperationException) { null }
    catch (_: IllegalArgumentException) { null }
    catch (_: IOException) { null }

/** Off-main verification of all pinned streaming-model files, not native engine readiness. */
internal class StreamModelIntegrity(
    private val fileKey: (BasicFileAttributes) -> Any? = { it.fileKey() },
    private val readChangedTime: (Path) -> FileTime? = ::changedTime,
    private val verify: (Path, OfflineWhisperSession.Model) -> Path? =
        { root, model -> OfflineWhisperSession.verifiedModelPath(root, model) { true } },
) {
    enum class FilesState { INVALID_OR_MISSING, VERIFIED, VERIFIED_IDENTITY_UNAVAILABLE }

    private data class Stamp(
        val path: Path, val key: Any?, val size: Long,
        val modified: FileTime, val changed: FileTime?,
    ) {
        val cacheable get() = key != null && changed != null
    }
    private data class Proof(val stamps: List<Stamp>)
    private var cached: Proof? = null

    private fun inspect(root: Path, models: List<OfflineWhisperSession.Model>): Proof? {
        if (models.isEmpty() || models.map { it.sha256 }.toSet().size != models.size ||
            !Files.isDirectory(root, NOFOLLOW_LINKS)) return null
        val stamps = models.map { model ->
            val path = root.resolve(model.sha256 + ".model")
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.size() != model.size) return null
            // A same-size write can restore mtime. Without file key and ctime,
            // never reuse an earlier verification; hash again off-main.
            Stamp(path, fileKey(attrs), attrs.size(), attrs.lastModifiedTime(), readChangedTime(path))
        }
        return Proof(stamps)
    }

    private fun proof(root: Path, models: List<OfflineWhisperSession.Model>): Proof? {
        val before = inspect(root, models) ?: run { cached = null; return null }
        if (before.stamps.all { it.cacheable } && cached == before) return before
        cached = null
        for ((stamp, model) in before.stamps.zip(models)) {
            if (verify(root, model) != stamp.path) return null
        }
        if (inspect(root, models) != before) return null
        if (before.stamps.all { it.cacheable }) cached = before
        return before
    }

    @Synchronized
    fun filesState(root: Path, models: List<OfflineWhisperSession.Model>): FilesState = try {
        val verified = proof(root, models)
        when {
            verified == null -> FilesState.INVALID_OR_MISSING
            verified.stamps.all { it.cacheable } -> FilesState.VERIFIED
            else -> FilesState.VERIFIED_IDENTITY_UNAVAILABLE
        }
    } catch (_: IOException) { cached = null; FilesState.INVALID_OR_MISSING }
    catch (_: SecurityException) { cached = null; FilesState.INVALID_OR_MISSING }

    /** Create only from a complete current proof, and reject replacement during create. */
    @Synchronized
    fun <T> createVerified(
        root: Path, models: List<OfflineWhisperSession.Model>,
        create: (List<Path>) -> T, discard: (T) -> Unit,
    ): T? {
        val verified = try { proof(root, models) }
            catch (_: IOException) { cached = null; return null }
            catch (_: SecurityException) { cached = null; return null }
            ?: return null
        // Fresh digests alone cannot bind a mutable path to JNI on providers
        // lacking a trustworthy file key or ctime. Keep the Whisper fallback.
        if (!verified.stamps.all { it.cacheable } || !matches(root, models, verified)) {
            cached = null
            return null
        }
        val result = create(verified.stamps.map { it.path })
        if (!matches(root, models, verified)) {
            cached = null
            discard(result)
            return null
        }
        return result
    }

    private fun matches(root: Path, models: List<OfflineWhisperSession.Model>, expected: Proof): Boolean =
        try { inspect(root, models) == expected }
        catch (_: IOException) { false }
        catch (_: SecurityException) { false }
}

/** Separate byte proof from native readiness; unavailable identity is not a missing download. */
internal data class LiveModelFiles(
    val words: StreamModelIntegrity.FilesState,
    val speaker: StreamModelIntegrity.FilesState,
    val missing: List<Pair<OfflineWhisperSession.Model, java.net.URI>>,
) {
    val needsCheck get() = words == StreamModelIntegrity.FilesState.INVALID_OR_MISSING ||
        speaker == StreamModelIntegrity.FilesState.INVALID_OR_MISSING
}

/** Only exact invalid/missing bytes are candidates for the existing explicit owner download. */
internal fun missingLiveFiles(root: Path, files: List<Pair<OfflineWhisperSession.Model, java.net.URI>>,
    state: StreamModelIntegrity.FilesState, authorized: () -> Boolean = { true },
): List<Pair<OfflineWhisperSession.Model, java.net.URI>> {
    if (state != StreamModelIntegrity.FilesState.INVALID_OR_MISSING) return emptyList()
    return files.filter { (model, _) ->
        try { OfflineWhisperSession.verifiedModelPath(root, model, authorized) == null }
        catch (_: IOException) { true }
        catch (_: SecurityException) { true }
    }
}

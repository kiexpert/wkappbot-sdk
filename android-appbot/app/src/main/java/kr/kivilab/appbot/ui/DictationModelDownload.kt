package kr.kivilab.appbot.ui

import android.content.Context
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Downloads pinned data files only; no microphone, transcript, device ID or credentials. */
internal object DictationModelDownload {
    private val lock = Mutex()
    private val streamingLock = Mutex()

    /** Default startup: ensure only the models the wkhush-only path uses (the Silero VAD detector). */
    suspend fun prepare(context: Context): Boolean =
        prepareRequired(context, DictationCanaryModels.defaultRequired)

    /** Explicit external-ASR opt-in only: also ensure the pinned whisper.cpp model. */
    suspend fun prepareExternalAsr(context: Context): Boolean =
        prepareRequired(context, DictationCanaryModels.externalAsrRequired)

    private suspend fun prepareRequired(context: Context, required: List<OfflineWhisperSession.Model>): Boolean = withContext(Dispatchers.IO) {
        val check = { coroutineContext.ensureActive() }
        lock.withLock {
            val root = context.noBackupFilesDir.toPath().resolve("offline-models")
            try {
                Files.createDirectories(root)
                Files.isDirectory(root, NOFOLLOW_LINKS) && required.all { model ->
                    when (model) {
                        DictationCanaryModels.asr -> ensure(root, model, DictationCanaryModels.asrSource, check)
                        DictationCanaryModels.vad -> ensure(root, model, DictationCanaryModels.vadSource, check)
                        else -> false
                    }
                }
            } catch (_: IOException) { false }
            catch (_: SecurityException) { false }
        }
    }

    /** Read exact pinned bytes off-main, per group. No downloads or native load. */
    suspend fun liveFiles(context: Context): LiveModelFiles = withContext(Dispatchers.IO) {
        val root = context.noBackupFilesDir.toPath().resolve("offline-models")
        val wordState = DictationStreamEngine.verifiedFiles(context)
        val speakerState = SpeakerEmbeddingEngine.verifiedFiles(context)
        val permitted = { coroutineContext.ensureActive(); true }
        LiveModelFiles(wordState, speakerState,
            missingLiveFiles(root, DictationCanaryModels.stream, wordState, permitted) +
                missingLiveFiles(root, listOf(DictationCanaryModels.speaker), speakerState, permitted))
    }

    /** Bytes received so far for the word model, else null (read by dictation_status). */
    @Volatile var streamingBytes: Long? = null
        private set

    /** Existing owner tap only; unchanged words-first order and separate engine load. */
    suspend fun prepareStreaming(context: Context, progress: (Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        streamingLock.withLock {
            val check = { coroutineContext.ensureActive() }
            val root = context.noBackupFilesDir.toPath().resolve("offline-models")
            val missing = liveFiles(context).missing
            val total = missing.sumOf { it.first.size }.coerceAtLeast(1)
            val words = DictationCanaryModels.stream
            val here = words.filterNot { it in missing }.sumOf { it.first.size }
            var done = 0L
            val transferred = try {
                Files.createDirectories(root)
                missing.all { (model, source) ->
                    val word = words.any { it.first == model }
                    fun report(bytes: Long) {
                        streamingBytes = if (word) here + bytes else null
                        progress((bytes * 100 / total).toInt())
                    }
                    report(done)
                    val ok = lock.withLock { ensure(root, model, source, check) { bytes -> report(done + bytes) } }
                    if (ok) { done += model.size; report(done) }
                    ok
                }
            } catch (_: IOException) { false }
            catch (_: SecurityException) { false }
            finally { streamingBytes = null }
            val verified = liveFiles(context)
            // Words work independently even if the optional speaker download fails.
            if (verified.words == StreamModelIntegrity.FilesState.VERIFIED)
                DictationStreamEngine.load(context.applicationContext)
            if (verified.speaker == StreamModelIntegrity.FilesState.VERIFIED)
                SpeakerEmbeddingEngine.load(context.applicationContext)
            transferred && !verified.needsCheck
        }
    }

    internal fun allowed(url: URI): Boolean {
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        return url.scheme == "https" && url.rawUserInfo == null && (url.port == -1 || url.port == 443) &&
            (host == "huggingface.co" || host.endsWith(".cdn.hf.co") ||
                host == "cas-bridge.xethub.hf.co" || host == "cdn-lfs.huggingface.co")
    }

    private fun ensure(root: Path, model: OfflineWhisperSession.Model, start: URI, check: () -> Unit,
        received: (Long) -> Unit = {}): Boolean {
        val target = root.resolve(model.sha256 + ".model")
        if (Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) == model.size &&
            Files.newInputStream(target, NOFOLLOW_LINKS).use { verify(it, model, null, check) }) return true
        val partial = Files.createTempFile(root, ".model-", ".part")
        try {
            var url = start
            val deadline = System.nanoTime() + 600_000_000_000L // larger pinned model; still bounded and cancellable
            val bounded = {
                check()
                if (System.nanoTime() - deadline >= 0) throw IOException("model download timeout")
            }
            repeat(5) {
                bounded()
                if (!allowed(url)) return false
                val conn = url.toURL().openConnection() as HttpsURLConnection
                try {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 15_000
                    conn.useCaches = false
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    when (conn.responseCode) {
                        301, 302, 303, 307, 308 -> {
                            val location = conn.getHeaderField("Location") ?: return false
                            url = try { url.resolve(location) } catch (_: IllegalArgumentException) { return false }
                        }
                        200 -> {
                            if (conn.contentLengthLong != -1L && conn.contentLengthLong != model.size) return false
                            if (!conn.inputStream.use { input ->
                                FileOutputStream(partial.toFile()).use { out ->
                                    var count = 0L
                                    val counted = object : FilterOutputStream(out) {
                                        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len; received(count) }
                                    }
                                    verify(input, model, counted, bounded).also { if (it) out.fd.sync() }
                                }
                            }) return false
                            bounded()
                            Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
                            return true
                        }
                        else -> return false
                    }
                } finally { conn.disconnect() }
            }
            return false
        } finally { Files.deleteIfExists(partial) }
    }

    internal fun verify(
        input: InputStream,
        model: OfflineWhisperSession.Model,
        out: OutputStream? = null,
        check: () -> Unit = {},
    ): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65_536)
        var remaining = model.size
        while (remaining > 0) {
            check()
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) return false
            hash.update(buffer, 0, count)
            out?.write(buffer, 0, count)
            remaining -= count
        }
        check()
        if (input.read() != -1) return false
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } == model.sha256
    }
}

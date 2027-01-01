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
    private val speakerLock = Mutex()

    /** Shipped dictation startup: ensure only the Silero VAD detector; never the whisper.cpp model. */
    suspend fun prepare(context: Context): Boolean =
        prepareRequired(context, DictationCanaryModels.defaultRequired)

    private suspend fun prepareRequired(context: Context, required: List<OfflineWhisperSession.Model>): Boolean = withContext(Dispatchers.IO) {
        val check = { coroutineContext.ensureActive() }
        lock.withLock {
            val root = context.noBackupFilesDir.toPath().resolve("offline-models")
            try {
                Files.createDirectories(root)
                Files.isDirectory(root, NOFOLLOW_LINKS) && required.all { model ->
                    when (model) {
                        DictationCanaryModels.asr -> false // external ASR model: never downloaded
                        DictationCanaryModels.vad -> ensure(root, model, DictationCanaryModels.vadSource, check)
                        else -> false
                    }
                }
            } catch (_: IOException) { false }
            catch (_: SecurityException) { false }
        }
    }

    /** Speaker print (CAM++, allowed separate analysis) file verification only; caller is off-main. */
    suspend fun speakerFiles(context: Context): StreamModelIntegrity.FilesState = withContext(Dispatchers.IO) {
        SpeakerEmbeddingEngine.verifiedFiles(context)
    }

    /**
     * Existing owner tap only: the separate CAM++ speaker print model. Never fetches a streaming
     * ASR word model and never loads an ASR engine.
     */
    suspend fun prepareSpeaker(context: Context, progress: (Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        speakerLock.withLock {
            val check = { coroutineContext.ensureActive() }
            val root = context.noBackupFilesDir.toPath().resolve("offline-models")
            val model = DictationCanaryModels.speaker
            val state = SpeakerEmbeddingEngine.verifiedFiles(context)
            val missing = if (state == StreamModelIntegrity.FilesState.INVALID_OR_MISSING)
                missingLiveFiles(root, listOf(model), state) { coroutineContext.ensureActive(); true } else emptyList()
            val total = missing.sumOf { it.first.size }.coerceAtLeast(1)
            var done = 0L
            val transferred = if (missing.isEmpty()) true else try {
                progress(0)
                Files.createDirectories(root)
                missing.all { (entry, source) ->
                    val ok = lock.withLock {
                        ensure(root, entry, source, check) { bytes -> progress((((done + bytes) * 100) / total).toInt()) }
                    }
                    if (ok) { done += entry.size; progress(((done * 100) / total).toInt()) }
                    ok
                }
            } catch (_: IOException) { false }
            catch (_: SecurityException) { false }
            if (SpeakerEmbeddingEngine.verifiedFiles(context) == StreamModelIntegrity.FilesState.VERIFIED)
                SpeakerEmbeddingEngine.load(context.applicationContext)
            transferred && SpeakerEmbeddingEngine.verifiedFiles(context) != StreamModelIntegrity.FilesState.INVALID_OR_MISSING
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

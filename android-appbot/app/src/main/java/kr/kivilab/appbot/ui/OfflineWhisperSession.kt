package kr.kivilab.appbot.ui

import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** One speech worker owns decode and close. Stop may be requested concurrently. */
internal class OfflineWhisperSession private constructor(private var handle: Long) : AutoCloseable {
    private val stopLock = Any()
    private var stopped = false

    @Synchronized
    fun decodeReviewOnly(frame: ShortArray, count: Int): OfflineDictationPipeline.Observation {
        if (count !in 1..minOf(frame.size, 288_000)) return OfflineDictationPipeline.Observation.Discard
        val ptr = synchronized(stopLock) { if (stopped) 0L else handle }
        if (ptr == 0L) return OfflineDictationPipeline.Observation.Discard
        val utf8 = WhisperPcmBridge.decode(ptr, frame, count) ?: return OfflineDictationPipeline.Observation.Discard
        val text = try { utf8.decodeToString(throwOnInvalidSequence = true).trim() }
            catch (_: CharacterCodingException) { return OfflineDictationPipeline.Observation.Discard }
            finally { utf8.fill(0) }
        if (text.isBlank() || synchronized(stopLock) { stopped }) return OfflineDictationPipeline.Observation.Discard
        return OfflineDictationPipeline.Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
    }

    fun stop() = synchronized(stopLock) {
        if (stopped) return@synchronized
        stopped = true
        if (handle != 0L) WhisperPcmBridge.cancel(handle)
    }

    override fun close() {
        stop()
        synchronized(this) {
            val ptr = synchronized(stopLock) { handle.also { handle = 0L } }
            if (ptr != 0L) WhisperPcmBridge.close(ptr)
        }
    }

    companion object {
        /** Accepts only an already imported, app-approved digest-addressed model. */
        fun verifiedModelPath(privateModelRoot: Path, approved: Model, authorized: () -> Boolean): Path? {
            val name = privateModelRoot.resolve(approved.sha256 + ".model")
            if (!Files.isDirectory(privateModelRoot, NOFOLLOW_LINKS) ||
                !Files.isRegularFile(name, NOFOLLOW_LINKS) || Files.size(name) != approved.size) return null
            val hash = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(name, NOFOLLOW_LINKS).use { stream ->
                val block = ByteArray(65536)
                var left = approved.size
                while (left > 0 && authorized()) {
                    val count = stream.read(block, 0, minOf(left, block.size.toLong()).toInt())
                    if (count < 1) return null
                    hash.update(block, 0, count)
                    left -= count
                }
                if (left != 0L || stream.read() != -1) return null
            }
            val expected = ByteArray(32) { approved.sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            if (!MessageDigest.isEqual(hash.digest(), expected) || !authorized()) return null
            return name
        }

        /** The directory refers to the app's own noBackupFilesDir child; never a caller URI. */
        fun open(privateModelRoot: Path, approved: Model, authorized: () -> Boolean): OfflineWhisperSession? {
            if (!authorized()) return null
            try {
                val name = verifiedModelPath(privateModelRoot, approved, authorized) ?: return null
                System.loadLibrary("wk_dictation_whisper")
                if (!authorized()) return null
                val ptr = WhisperPcmBridge.open(name.toString())
                if (ptr == 0L) return null
                val session = OfflineWhisperSession(ptr)
                if (!authorized()) { session.close(); return null }
                return session
            } catch (_: IOException) { return null }
            catch (_: LinkageError) { return null }
        }
    }

    /** Only an app-owned, reviewed manifest may construct one. No user-supplied URL or hash. */
    internal class Model(val size: Long, val sha256: String) {
        init { require(size in 1..1_073_741_824 && sha256.matches(Regex("[a-f0-9]{64}"))) }
    }
}

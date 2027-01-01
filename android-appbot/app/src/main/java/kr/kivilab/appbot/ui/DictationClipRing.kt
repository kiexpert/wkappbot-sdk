package kr.kivilab.appbot.ui

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * App-private ring buffer of the audio of the most recent finalized dictation sentences.
 *
 * Only the audio of a sentence already admitted to the private transcript archive is kept, at most
 * [DictationClipFormat.MAX_CLIPS] clips. Everything here is plain JVM code: callers hand in a private
 * directory (the Android wiring uses `noBackupFilesDir/dictation-clips`, which is never part of any
 * backup or device transfer). Nothing in this file opens a socket, logs audio or text, or exposes a
 * public MCP tool. A clip that cannot be encoded or indexed is dropped; the dictation pipeline is
 * never allowed to fail because of it.
 */
internal object DictationClipFormat {
    const val MAX_CLIPS = 100
    const val SAMPLE_RATE_HZ = 16_000
    const val DIR_NAME = "dictation-clips"
    const val INDEX_NAME = "index.json"
    const val M4A = "m4a"
    const val WAV = "wav"
    const val MAX_TEXT_CHARS = 4_000
    /** Generated clip ids and file names: digits, ASCII letters, underscore and hyphen only. */
    const val SAFE_TOKEN = "[A-Za-z0-9_-]{1,80}"
}

/** Metadata of one stored clip. [path] is the file name alone inside the ring directory, never an absolute path. */
internal data class DictationClipMeta(
    val id: String,
    val atMs: Long,
    val durationMs: Long,
    val text: String,
    val bytes: Long,
    val format: String,
    val path: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("at_ms", atMs)
        .put("duration_ms", durationMs)
        .put("text", text)
        .put("bytes", bytes)
        .put("format", format)
        .put("path", path)
}

/** Counts and the newest file name for `dictation_status` and the settings card. Never carries audio or text. */
internal data class DictationClipSummary(
    val count: Int,
    val max: Int,
    val totalBytes: Long,
    val latestPath: String?,
    val latestAtMs: Long?,
    val latestDurationMs: Long?,
    val latestBytes: Long?,
    val latestFormat: String?,
    /** Queue drops and encode failures since this app process started; counts only. */
    val dropped: Long = 0,
    val failed: Long = 0,
    /** Filler-only and non-speech (snore, silence, too short) clips kept out of the ring; counts only. */
    val skippedFiller: Long = 0,
    val skippedNonspeech: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("count", count)
        .put("max", max)
        .put("total_bytes", totalBytes)
        .put("latest_path", latestPath ?: JSONObject.NULL)
        .put("latest_at_ms", latestAtMs ?: JSONObject.NULL)
        .put("latest_duration_ms", latestDurationMs ?: JSONObject.NULL)
        .put("latest_bytes", latestBytes ?: JSONObject.NULL)
        .put("latest_format", latestFormat ?: JSONObject.NULL)
        .put("dropped", dropped)
        .put("failed", failed)
        .put("skipped_filler", skippedFiller)
        .put("skipped_nonspeech", skippedNonspeech)
        .put("scope", "app_private_no_backup")

    companion object {
        fun empty(max: Int = DictationClipFormat.MAX_CLIPS) = DictationClipSummary(0, max, 0L, null, null, null, null, null)
    }
}

/** Process-wide clip counters (no audio, no text). Shown as `clip_ring.dropped`, `failed`, `skipped_filler`, `skipped_nonspeech`. */
internal object DictationClipTelemetry {
    val dropped = AtomicLong(0)
    val failed = AtomicLong(0)
    val skippedFiller = AtomicLong(0)
    val skippedNonspeech = AtomicLong(0)
}

/** One encoder candidate: writes 16-bit mono PCM [count] samples into [out] and returns the byte count, or null. */
internal fun interface DictationClipEncoder {
    fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long?
}

/** 16 kHz mono 16-bit PCM WAV. Pure Kotlin, always available, used when no compressed encoder succeeds. */
internal object WavClipEncoder : DictationClipEncoder {
    override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
        if (count <= 0 || count > pcm.size || sampleRateHz <= 0) return null
        val dataBytes = count.toLong() * 2L
        if (dataBytes > Int.MAX_VALUE - 44) return null
        try {
            FileOutputStream(out).use { stream ->
                val header = ByteArray(44)
                fun putAscii(offset: Int, value: String) {
                    val bytes = value.toByteArray(Charsets.US_ASCII)
                    System.arraycopy(bytes, 0, header, offset, bytes.size)
                }
                fun putIntLe(offset: Int, value: Int) {
                    header[offset] = (value and 0xff).toByte()
                    header[offset + 1] = ((value shr 8) and 0xff).toByte()
                    header[offset + 2] = ((value shr 16) and 0xff).toByte()
                    header[offset + 3] = ((value shr 24) and 0xff).toByte()
                }
                fun putShortLe(offset: Int, value: Int) {
                    header[offset] = (value and 0xff).toByte()
                    header[offset + 1] = ((value shr 8) and 0xff).toByte()
                }
                putAscii(0, "RIFF")
                putIntLe(4, (36L + dataBytes).toInt())
                putAscii(8, "WAVE")
                putAscii(12, "fmt ")
                putIntLe(16, 16)
                putShortLe(20, 1) // PCM
                putShortLe(22, 1) // mono
                putIntLe(24, sampleRateHz)
                putIntLe(28, sampleRateHz * 2)
                putShortLe(32, 2) // block align
                putShortLe(34, 16) // bits per sample
                putAscii(36, "data")
                putIntLe(40, dataBytes.toInt())
                stream.write(header)
                val block = ByteArray(8_192)
                var at = 0
                while (at < count) {
                    val take = minOf((block.size / 2), count - at)
                    for (i in 0 until take) {
                        val sample = pcm[at + i].toInt()
                        block[i * 2] = (sample and 0xff).toByte()
                        block[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
                    }
                    stream.write(block, 0, take * 2)
                    at += take
                }
                stream.flush()
            }
            val written = out.length()
            return if (written == dataBytes + 44L) written else null
        } catch (_: Exception) {
            out.delete()
            return null
        }
    }
}

/**
 * File store for the clip ring. All operations are synchronous and safe to call from an I/O thread;
 * mutations take one process-wide lock so the capture archiver, the settings card and a full delete
 * never interleave their index rewrites.
 */
internal class DictationClipRingStore(
    private val dir: File,
    val maxClips: Int = DictationClipFormat.MAX_CLIPS,
    private val encoders: List<Pair<String, DictationClipEncoder>> = listOf(DictationClipFormat.WAV to WavClipEncoder),
) {
    private val indexFile = File(dir, DictationClipFormat.INDEX_NAME)

    private fun usableDir(create: Boolean): File? {
        return try {
            if (Files.isSymbolicLink(dir.toPath())) return null
            if (!dir.isDirectory) {
                if (!create) return null
                if (!dir.mkdirs() && !dir.isDirectory) return null
            }
            if (Files.isSymbolicLink(dir.toPath())) return null
            dir.canonicalFile
        } catch (_: Exception) {
            null
        }
    }

    /** File name alone inside [dir]; rejects separators, dot names, symlinks and anything escaping [dir]. */
    private fun fileFor(path: String): File? {
        if (!path.matches(Regex("[A-Za-z0-9_.-]{1,120}"))) return null
        if (path == "." || path == ".." || path.startsWith(".") || path.contains("..")) return null
        return try {
            val root = dir.canonicalFile
            val file = File(root, path)
            if (file.canonicalFile.parentFile != root) return null
            if (Files.isSymbolicLink(file.toPath())) return null
            file
        } catch (_: Exception) {
            null
        }
    }

    private fun parse(text: String): List<DictationClipMeta> {
        val out = ArrayList<DictationClipMeta>()
        val clips = JSONObject(text).optJSONArray("clips") ?: return out
        for (i in 0 until clips.length()) {
            val item = clips.optJSONObject(i) ?: continue
            val id = item.optString("id", "")
            val path = item.optString("path", "")
            val format = item.optString("format", "")
            val meta = DictationClipMeta(
                id = id, atMs = item.optLong("at_ms", -1L), durationMs = item.optLong("duration_ms", -1L),
                text = item.optString("text", ""), bytes = item.optLong("bytes", -1L), format = format, path = path)
            if (!id.matches(Regex(DictationClipFormat.SAFE_TOKEN)) || meta.atMs < 0 || meta.durationMs < 0 ||
                meta.bytes < 0 || format !in setOf(DictationClipFormat.M4A, DictationClipFormat.WAV)) continue
            val file = fileFor(path) ?: continue
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            out += meta.copy(bytes = file.length())
        }
        return out
    }

    private fun read(): List<DictationClipMeta> {
        if (!Files.isRegularFile(indexFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return try { parse(indexFile.readText(Charsets.UTF_8)) } catch (_: Exception) { emptyList() }
    }

    private fun writeIndex(clips: List<DictationClipMeta>): Boolean {
        val array = JSONArray()
        clips.forEach { array.put(it.toJson()) }
        val body = JSONObject().put("version", 1).put("max", maxClips).put("clips", array)
        val tmp = File(dir, DictationClipFormat.INDEX_NAME + ".tmp")
        return try {
            if (Files.isSymbolicLink(tmp.toPath())) tmp.delete()
            FileOutputStream(tmp).use { stream ->
                stream.write(body.toString().toByteArray(Charsets.UTF_8))
                stream.flush()
                try { stream.fd.sync() } catch (_: Exception) {}
            }
            if (indexFile.exists() && !indexFile.delete()) { tmp.delete(); return false }
            if (!tmp.renameTo(indexFile)) { tmp.delete(); return false }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun deleteClip(meta: DictationClipMeta): Boolean {
        val file = fileFor(meta.path) ?: return false
        return try { !file.exists() || file.delete() } catch (_: Exception) { false }
    }

    /** Removes files this ring owns that no index entry references (crash leftovers, corrupt index). */
    private fun sweepOrphans(keep: Set<String>) {
        val root = dir.canonicalFile
        val files = root.listFiles() ?: return
        for (file in files) {
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) continue
            val name = file.name
            if (name == DictationClipFormat.INDEX_NAME || name in keep) continue
            if (name == DictationClipFormat.INDEX_NAME + ".tmp" || name.startsWith("clip-") || name.startsWith("index.json.")) {
                if (file.canonicalFile.parentFile == root) runCatching { file.delete() }
            }
        }
    }

    /** The valid entries, oldest first. Read-only: never creates the directory or rewrites the index. */
    fun entries(): List<DictationClipMeta> = synchronized(LOCK) { read() }

    /** Counts, total bytes and newest path; the same snapshot `dictation_status` and the settings card show. */
    fun summary(): DictationClipSummary = synchronized(LOCK) {
        val clips = read()
        val latest = clips.lastOrNull()
        DictationClipSummary(clips.size, maxClips, clips.sumOf { it.bytes }, latest?.path, latest?.atMs,
            latest?.durationMs, latest?.bytes, latest?.format)
    }

    /**
     * Encodes [count] samples of [pcm] (16 kHz mono), stores the newest clip and drops the oldest files
     * and metadata beyond [maxClips]. Returns the stored entry, or null when nothing could be written.
     * [generation] is the process-wide delete generation captured when the sentence was offered: a full
     * delete while the clip waits, encodes or tries its next encoder drops it instead of saving it.
     */
    fun save(id: String, atMs: Long, text: String, pcm: ShortArray, count: Int,
        generation: Long = currentDeleteGeneration()): DictationClipMeta? {
        if (!id.matches(Regex(DictationClipFormat.SAFE_TOKEN)) || atMs < 0 || count <= 0 || count > pcm.size) return null
        if (generation != currentDeleteGeneration()) return null
        val root = usableDir(create = true) ?: return null
        val durationMs = count * 1000L / DictationClipFormat.SAMPLE_RATE_HZ
        val body = text.take(DictationClipFormat.MAX_TEXT_CHARS)
        // Encoding runs outside the shared lock: status, settings and a full delete never wait for an encoder.
        var encoded: DictationClipMeta? = null
        var tempFile: File? = null
        for ((format, encoder) in encoders) {
            if (generation != currentDeleteGeneration()) return null
            val name = baseFor(id, format)
            fileFor(name) ?: continue
            val temp = File(root, name + ".part")
            try {
                if (Files.isSymbolicLink(temp.toPath())) temp.delete()
                runCatching { temp.delete() }
                val bytes = encoder.encode(pcm, count, DictationClipFormat.SAMPLE_RATE_HZ, temp)
                if (bytes == null || bytes <= 0 || !temp.isFile || temp.length() != bytes) {
                    // A null answer leaves no temporary file behind, even when the encoder wrote part of it.
                    runCatching { temp.delete() }
                    continue
                }
                encoded = DictationClipMeta(id, atMs, durationMs, body, bytes, format, name)
                tempFile = temp
                break
            } catch (_: Throwable) {
                runCatching { temp.delete() }
            }
        }
        val meta = encoded ?: return null
        val temp = tempFile ?: return null
        synchronized(LOCK) {
            // A full delete happened while this clip was queued or encoding: drop it and its temporary file.
            if (generation != currentDeleteGeneration()) {
                runCatching { temp.delete() }
                return null
            }
            // The directory or the temporary file may have been removed while encoding (sweepOrphans, deleteAll):
            // that clip is simply dropped, never resurrected after a full delete.
            if (!root.isDirectory || Files.isSymbolicLink(temp.toPath()) || !temp.isFile || temp.length() != meta.bytes) {
                runCatching { temp.delete() }
                return null
            }
            val target = fileFor(meta.path)
            if (target == null) { runCatching { temp.delete() }; return null }
            val current = read().filter { it.id != id && it.path != meta.path }.toMutableList()
            if (target.exists() && !target.delete()) { runCatching { temp.delete() }; return null }
            if (!temp.renameTo(target)) { runCatching { temp.delete() }; return null }
            current += meta
            val kept = current.takeLast(maxClips.coerceAtLeast(1))
            val removed = current.dropLast(kept.size)
            if (!writeIndex(kept)) {
                deleteClip(meta)
                return null
            }
            removed.forEach { deleteClip(it) }
            sweepOrphans(kept.map { it.path }.toSet())
            return meta
        }
    }

    private fun baseFor(id: String, format: String) = "clip-$id.$format"

    /** Deletes every clip, metadata and leftover temporary file this ring owns. Returns deleted file count.
     * Every save offered before this call (queued or encoding) is invalidated by the shared delete generation. */
    fun deleteAll(): Int = synchronized(LOCK) {
        deleteGeneration.incrementAndGet()
        val root = usableDir(create = false) ?: return 0
        var removed = 0
        val files = root.listFiles() ?: return 0
        for (file in files) {
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) continue
            if (file.canonicalFile.parentFile != root) continue
            val name = file.name
            if (name == DictationClipFormat.INDEX_NAME || name == DictationClipFormat.INDEX_NAME + ".tmp" ||
                name.startsWith("clip-") || name.startsWith("index.json.")) {
                if (runCatching { file.delete() }.getOrDefault(false)) removed++
            }
        }
        removed
    }

    companion object {
        /** One lock and one delete generation for every store instance in this app process. */
        private val LOCK = Any()
        private val deleteGeneration = AtomicLong(0)
        fun currentDeleteGeneration(): Long = deleteGeneration.get()
        fun idFor(sequence: Long, spokenAt: Long): String = "s$sequence-$spokenAt"
    }
}

/**
 * Hands finalized sentence audio to the store on one background thread. [offer] runs on the dictation
 * worker and never waits for encoding or disk I/O; it copies the sentence PCM before returning because
 * the caller wipes its own buffer right after. A full queue or any encoder failure only drops a clip.
 *
 * Before anything is copied or queued, [guard] decides whether the clip is a spoken sentence at all:
 * filler-only lines and non-speech (snore, hum, silence, too short) are skipped and counted in
 * [skippedFiller]/[skippedNonspeech] instead of being stored. A guard that throws keeps the clip
 * (fail-open): a guard defect must never drop a real sentence, and it can never reach dictation.
 */
internal class DictationClipArchiver(
    private val store: DictationClipRingStore,
    private val maxPending: Int = 8,
    executor: ExecutorService? = null,
    private val guard: (text: String, pcm: ShortArray, count: Int) -> DictationClipSpeechGuard.Verdict =
        { text, pcm, count -> DictationClipSpeechGuard.evaluate(text, pcm, count) },
) : AutoCloseable {
    private val owned = executor == null
    private val worker: ExecutorService = executor ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "appbot-dictation-clip").also { it.isDaemon = true }
    }
    private val pending = AtomicInteger(0)
    private val savedCount = AtomicLong(0)
    private val droppedCount = AtomicLong(0)
    private val failedCount = AtomicLong(0)
    private val skippedFillerCount = AtomicLong(0)
    private val skippedNonspeechCount = AtomicLong(0)
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    val saved: Long get() = savedCount.get()
    val dropped: Long get() = droppedCount.get()
    val failed: Long get() = failedCount.get()
    val skippedFiller: Long get() = skippedFillerCount.get()
    val skippedNonspeech: Long get() = skippedNonspeechCount.get()

    fun offer(id: String, atMs: Long, text: String, pcm: ShortArray, count: Int) {
        if (closed.get() || count <= 0 || count > pcm.size) return
        // Filler and non-speech clips are rejected before the PCM copy and before a queue slot is taken.
        val verdict = try { guard(text, pcm, count) } catch (_: Throwable) {
            DictationClipSpeechGuard.Verdict.KEEP
        }
        if (verdict != DictationClipSpeechGuard.Verdict.KEEP) {
            if (verdict == DictationClipSpeechGuard.Verdict.SKIP_FILLER) {
                skippedFillerCount.incrementAndGet()
                DictationClipTelemetry.skippedFiller.incrementAndGet()
            } else {
                skippedNonspeechCount.incrementAndGet()
                DictationClipTelemetry.skippedNonspeech.incrementAndGet()
            }
            return
        }
        if (pending.incrementAndGet() > maxPending) {
            pending.decrementAndGet()
            droppedCount.incrementAndGet()
            DictationClipTelemetry.dropped.incrementAndGet()
            return
        }
        val copy = try { pcm.copyOf(count) } catch (_: Throwable) {
            pending.decrementAndGet(); droppedCount.incrementAndGet()
            DictationClipTelemetry.dropped.incrementAndGet()
            return
        }
        // Captured at enqueue time: a full delete after this point invalidates this queued clip too.
        val generation = DictationClipRingStore.currentDeleteGeneration()
        try {
            worker.execute {
                try {
                    val meta = store.save(id, atMs, text, copy, copy.size, generation)
                    if (meta != null) {
                        savedCount.incrementAndGet()
                    } else {
                        failedCount.incrementAndGet()
                        DictationClipTelemetry.failed.incrementAndGet()
                    }
                } catch (_: Throwable) {
                    failedCount.incrementAndGet()
                    DictationClipTelemetry.failed.incrementAndGet()
                } finally {
                    copy.fill(0)
                    pending.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            copy.fill(0)
            pending.decrementAndGet()
            droppedCount.incrementAndGet()
            DictationClipTelemetry.dropped.incrementAndGet()
        }
    }

    /** Stops accepting clips and waits briefly for queued saves; never throws and never blocks long. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (owned) {
            worker.shutdown()
            try { worker.awaitTermination(1_500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (!worker.isTerminated) worker.shutdownNow()
        }
    }
}

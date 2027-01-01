package kr.kivilab.appbot.ui

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.file.Files

/**
 * Android wiring for the local-only dictation clip ring. The ring directory lives under
 * `noBackupFilesDir`, so it is app-private and excluded from Auto Backup and device transfer by
 * Android itself. A symlinked or redirected directory is refused instead of followed.
 */
internal object AndroidDictationClipRing {
    /** The canonical ring directory under `noBackupFilesDir`, or null when the path is unsafe. */
    fun directory(context: Context): File? {
        return try {
            val root = context.applicationContext.noBackupFilesDir
            val candidate = File(root, DictationClipFormat.DIR_NAME)
            if (Files.isSymbolicLink(candidate.toPath())) return null
            val canonicalRoot = root.canonicalFile
            val canonicalDir = candidate.canonicalFile
            if (canonicalDir.parentFile != canonicalRoot || canonicalDir.name != DictationClipFormat.DIR_NAME) return null
            canonicalDir
        } catch (_: Exception) {
            null
        }
    }

    /** Store with the built-in AAC/M4A encoder first and the pure Kotlin WAV writer as the fallback. */
    fun open(context: Context): DictationClipRingStore? = directory(context)?.let {
        DictationClipRingStore(it, encoders = listOf(
            DictationClipFormat.M4A to MediaCodecM4aClipEncoder,
            DictationClipFormat.WAV to WavClipEncoder,
        ))
    }

    fun openArchiver(context: Context): DictationClipArchiver? = open(context)?.let { DictationClipArchiver(it) }

    /** Read-only summary for `dictation_status` and the settings card. Never creates a directory. */
    fun readSummary(context: Context): DictationClipSummary = runCatching {
        val stored = open(context)?.summary() ?: DictationClipSummary.empty()
        stored.copy(dropped = DictationClipTelemetry.dropped.get(), failed = DictationClipTelemetry.failed.get(),
            skippedFiller = DictationClipTelemetry.skippedFiller.get(),
            skippedNonspeech = DictationClipTelemetry.skippedNonspeech.get())
    }.getOrNull() ?: DictationClipSummary.empty()

    /** Owner-requested full delete from the settings card. */
    fun deleteAll(context: Context): Int = runCatching { open(context)?.deleteAll() ?: 0 }.getOrDefault(0)
}

/**
 * AAC-LC in an MP4 (M4A) container through the platform encoder, 32 kbps at 16 kHz mono (~4 KB/s,
 * about eight times smaller than WAV). The repository ships no MP3 encoder, so this is the smallest
 * zero-APK-growth compressed option; any failure returns null so the ring falls back to WAV.
 */
internal object MediaCodecM4aClipEncoder : DictationClipEncoder {
    private const val TIMEOUT_US = 10_000L
    private const val BIT_RATE = 32_000
    private const val MAX_LOOPS = 8_000
    // A stalled vendor encoder must never hold the single clip worker: past this the clip falls back to WAV.
    private const val ENCODE_DEADLINE_NANOS = 3_000_000_000L

    override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
        if (count <= 0 || count > pcm.size || sampleRateHz <= 0) return null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRateHz, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = c
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val info = MediaCodec.BufferInfo()
            var offset = 0
            var inputDone = false
            var outputDone = false
            var track = -1
            var started = false
            var loops = 0
            val deadline = System.nanoTime() + ENCODE_DEADLINE_NANOS
            while (!outputDone) {
                if (++loops > MAX_LOOPS || System.nanoTime() > deadline) return null
                if (!inputDone) {
                    val inIndex = c.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = c.getInputBuffer(inIndex) ?: return null
                        buffer.clear()
                        val remaining = count - offset
                        val capacitySamples = buffer.remaining() / 2
                        if (remaining <= 0) {
                            c.queueInputBuffer(inIndex, 0, 0, offset * 1_000_000L / sampleRateHz,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else if (capacitySamples > 0) {
                            val take = minOf(remaining, capacitySamples)
                            for (i in 0 until take) {
                                val sample = pcm[offset + i].toInt()
                                buffer.put((sample and 0xff).toByte())
                                buffer.put(((sample shr 8) and 0xff).toByte())
                            }
                            c.queueInputBuffer(inIndex, 0, take * 2, offset * 1_000_000L / sampleRateHz, 0)
                            offset += take
                        } else {
                            return null
                        }
                    }
                }
                val outIndex = c.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (started) return null
                    track = m.addTrack(c.outputFormat)
                    m.start()
                    started = true
                } else if (outIndex >= 0) {
                    val encoded = c.getOutputBuffer(outIndex)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && encoded != null) {
                        if (!started || track < 0) return null
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        m.writeSampleData(track, encoded, info)
                    }
                    c.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            if (!started) return null
            m.stop()
            val written = out.length()
            return if (written > 0) written else null
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
        }
    }
}

package kr.kivilab.appbot

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `media_pcm_probe`: the on-device MediaCodec PCM helper for local audio benchmarks (call recordings).
 *
 * What it does: opens ONE local audio file read-only through [MediaExtractor] + [MediaCodec], downmixes
 * and resamples the decoded PCM in memory to 16 kHz mono 16-bit chunks, and answers with aggregate
 * numbers only (duration, RMS/energy, syllable-boundary rhythm, theta-PLL and Rank15 summary).
 *
 * Privacy and safety:
 *  - default OFF: only the owner's switch in the AppBot app turns it on ([setOwnerEnabled]); no tool can.
 *  - `media_audio` runtime permission is checked before any audio is touched.
 *  - the response never carries a file name, path, phone number, speaker name or audio byte; errors are
 *    fixed codes only (exception text is never echoed because it can contain the path).
 *  - read-only, memory only: no file is written, nothing is logged, no network code exists here.
 *  - [extractLocal] is the in-process entry point for a local benchmark that wants the PCM chunks
 *    themselves: they go to a callback in the app's memory (or a local pipe the caller owns), never out.
 */
internal object MediaCodecPcmProbe {
    private const val TOOL = PcmProbePolicy.TOOL

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun int(desc: String, min: Int, max: Int) =
        JSONObject().put("type", "integer").put("description", desc).put("minimum", min).put("maximum", max)

    private val SCHEMA: JSONObject = JSONObject()
        .put("list", JSONObject().put("type", "boolean")
            .put("description", "true: list audio ids from MediaStore Audio (id, durationMs, sizeBytes only; no names or paths)"))
        .put("id", int("MediaStore audio id from list:true (read-only)", 1, Int.MAX_VALUE))
        .put("path", str("Absolute local path of one audio file, read-only; never echoed back"))
        .put("limit", int("list:true rows, default 100, max 500", 1, PcmProbePolicy.MAX_LIST_LIMIT))
        .put("maxSeconds", int("Decode at most this many seconds, default 600, max 7200", 1, PcmProbePolicy.MAX_SECONDS_LIMIT))

    private const val DESCRIPTION =
        "On-device only (default OFF: owner switch in the AppBot app plus the media_audio permission). " +
            "Decodes ONE local audio file (for example a call recording) read-only through Android MediaCodec " +
            "and returns aggregate numbers only: duration, RMS/energy, syllable-boundary rhythm, theta-PLL and " +
            "Rank15 summary. Never returns file names, paths, phone numbers, speaker names or audio bytes; " +
            "writes no file, logs nothing and sends nothing off the phone. " +
            "Selector (exactly one): list:true lists anonymous audio ids with durationMs and sizeBytes only; " +
            "id probes one audio id from that list; path probes one absolute local file path."

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(Triple(TOOL, DESCRIPTION, SCHEMA))
    val NAMES: Set<String> = setOf(TOOL)

    /** Owner switch, default OFF. Only the AppBot settings screen calls [setOwnerEnabled]. */
    fun ownerEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PcmProbePolicy.PREFS, Context.MODE_PRIVATE).getBoolean(PcmProbePolicy.KEY_ENABLED, false)

    fun setOwnerEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PcmProbePolicy.PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(PcmProbePolicy.KEY_ENABLED, enabled).apply()
    }

    private fun audioPermissionGranted(ctx: Context): Boolean {
        val p = DevicePerms.resolve("media_audio") ?: return true
        return ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    }

    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)

    private fun privacy() = JSONObject()
        .put("fileNameReturned", false)
        .put("pathReturned", false)
        .put("phoneNumberOrNameReturned", false)
        .put("audioBytesReturned", 0)
        .put("networkUsed", false)
        .put("fileWritten", false)

    fun call(ctx: Context, name: String, a: JSONObject): String? {
        if (name != TOOL) return null
        return try {
            run(ctx, a).toString()
        } catch (e: Exception) {
            fail("probe_failed").toString()
        }
    }

    private fun run(ctx: Context, a: JSONObject): JSONObject {
        if (!ownerEnabled(ctx)) return fail("owner_opt_in_off").put("message", PcmProbePolicy.ownerOff().message)
        if (!audioPermissionGranted(ctx)) return JSONObject().put("ok", false)
            .put("needsPermission", JSONArray(listOf("media_audio"))).put("error", "call perm_request for: media_audio")

        val list = when (val v = a.opt("list")) {
            null -> false
            is Boolean -> v
            else -> return fail("invalid_arguments")
        }
        val hasId = a.has("id") && !a.isNull("id")
        val hasPath = a.has("path") && !a.isNull("path")
        val selected = (if (list) 1 else 0) + (if (hasId) 1 else 0) + (if (hasPath) 1 else 0)
        if (selected != 1) return fail("invalid_arguments")
        if (list) return listAudio(ctx, PcmProbePolicy.listLimit(a.opt("limit")))

        val maxSeconds = PcmProbePolicy.maxSeconds(a.opt("maxSeconds"))
        if (hasId) {
            val number = a.opt("id") as? Number ?: return fail("invalid_arguments")
            val id = number.toLong()
            PcmProbePolicy.validateId(id)?.let { return fail(it.code) }
            return decode(ctx, null, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id), maxSeconds, null)
        }
        val path = a.opt("path") as? String ?: return fail("invalid_arguments")
        PcmProbePolicy.validatePath(path)?.let { return fail(it.code) }
        return decode(ctx, path, null, maxSeconds, null)
    }

    /**
     * In-process, memory-only entry point for a local caller (no MCP response bytes): decodes [path]
     * read-only through MediaCodec and hands each 100 ms chunk of 16 kHz mono 16-bit PCM to [sink].
     * The array is reused by the decoder, so copy it if it is kept beyond the callback. Same owner
     * switch and media_audio permission gates as the MCP tool. Returns the aggregate JSON.
     */
    fun extractLocal(ctx: Context, path: String, maxSeconds: Int = PcmProbePolicy.DEFAULT_MAX_SECONDS,
                     sink: (ShortArray, Int) -> Unit): JSONObject {
        if (!ownerEnabled(ctx)) return fail("owner_opt_in_off").put("message", PcmProbePolicy.ownerOff().message)
        if (!audioPermissionGranted(ctx)) return JSONObject().put("ok", false)
            .put("needsPermission", JSONArray(listOf("media_audio"))).put("error", "call perm_request for: media_audio")
        PcmProbePolicy.validatePath(path)?.let { return fail(it.code) }
        return try {
            decode(ctx, path, null, maxSeconds.coerceIn(1, PcmProbePolicy.MAX_SECONDS_LIMIT), sink)
        } catch (e: Exception) {
            fail("probe_failed")
        }
    }

    private fun listAudio(ctx: Context, limit: Int): JSONObject {
        val out = JSONArray()
        try {
            val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.Audio.AudioColumns.DURATION, MediaStore.MediaColumns.SIZE)
            val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC LIMIT $limit"
            val c = ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, null, null, sort)
            if (c != null) {
                try {
                    val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.DURATION)
                    val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    while (c.moveToNext()) {
                        out.put(JSONObject()
                            .put("id", c.getLong(idCol))
                            .put("durationMs", if (c.isNull(durCol)) 0L else c.getLong(durCol))
                            .put("sizeBytes", if (c.isNull(sizeCol)) 0L else c.getLong(sizeCol)))
                    }
                } finally {
                    c.close()
                }
            }
        } catch (e: Exception) {
            return fail("list_failed")
        }
        return JSONObject().put("ok", true).put("mode", "list").put("count", out.length())
            .put("entries", out).put("privacy", privacy())
    }

    private fun decode(ctx: Context, path: String?, uri: Uri?, maxSeconds: Int,
                       localSink: ((ShortArray, Int) -> Unit)?): JSONObject {
        if (path != null) {
            val f = File(path)
            if (!f.isFile || !f.canRead()) return fail("file_unreadable")
            if (f.length() > PcmProbePolicy.MAX_INPUT_BYTES) return fail("file_too_large")
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                if (uri != null) extractor.setDataSource(ctx, uri, null)
                else if (path != null) extractor.setDataSource(path)
                else return fail("invalid_arguments")
            } catch (e: Exception) {
                return fail("file_unreadable")
            }

            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = try { extractor.getTrackFormat(i) } catch (e: Exception) { null } ?: continue
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = f
                    break
                }
            }
            val format = trackFormat ?: return fail("no_audio_track")
            if (trackIndex < 0) return fail("no_audio_track")
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return fail("no_audio_track")

            val srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            val srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
            if (srcRate !in PcmProbePolicy.MIN_SOURCE_RATE..PcmProbePolicy.MAX_SOURCE_RATE) return fail("unsupported_audio")
            if (srcChannels !in 1..PcmProbePolicy.MAX_CHANNELS) return fail("unsupported_audio")
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

            // Rank15 summary runs on a stride when the file is long so at most ~60k 512-point FFTs are done.
            val estFrames = if (durationUs > 0L) (durationUs / 10_000L).toInt() else 0
            val stride = if (estFrames > 60_000) maxOf(1, estFrames / 60_000) else 1

            val aggregator = PcmAggregator(rank15Stride = stride)
            var produced16 = 0L
            val maxSamples16k = maxSeconds.toLong() * PcmResampler16k.TARGET_RATE
            val chunkSink: (ShortArray, Int) -> Unit = { s, n ->
                produced16 += n
                aggregator.feed(s, n)
                localSink?.invoke(s, n)
            }

            var outRate = srcRate
            var outChannels = srcChannels
            var outFloat = false
            var resampler: PcmResampler16k? = null
            val scratch = ShortArray(8192)

            codec = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) { return fail("unsupported_audio") }
            try {
                codec.configure(format, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                return fail("unsupported_audio")
            }

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var truncated = false
            val startedAt = System.currentTimeMillis()

            while (!outputEos) {
                if (System.currentTimeMillis() - startedAt > PcmProbePolicy.MAX_WALL_MS) return fail("timeout")
                if (!inputEos) {
                    val inIndex = codec.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf == null) {
                            inputEos = true
                        } else {
                            inBuf.clear()
                            val size = try { extractor.readSampleData(inBuf, 0) } catch (e: Exception) { -1 }
                            if (size < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                try { extractor.advance() } catch (e: Exception) { /* end of samples */ }
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        val r = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else outRate
                        val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else outChannels
                        val enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        if (r in PcmProbePolicy.MIN_SOURCE_RATE..PcmProbePolicy.MAX_SOURCE_RATE && ch in 1..PcmProbePolicy.MAX_CHANNELS) {
                            if (r != outRate || ch != outChannels) resampler = null
                            outRate = r
                            outChannels = ch
                            outFloat = enc == AudioFormat.ENCODING_PCM_FLOAT
                        }
                    }
                    outIndex >= 0 -> {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIndex)
                            if (outBuf != null) {
                                if (resampler == null) resampler = PcmResampler16k(outRate, outChannels, chunkSink)
                                feedPcm(resampler!!, outBuf, info.offset, info.size, outChannels, outFloat, scratch)
                            }
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
                if (produced16 >= maxSamples16k && !outputEos) {
                    truncated = true
                    break
                }
            }
            resampler?.finish()
            val aggregate = aggregator.finish()

            return JSONObject().put("ok", true).put("mode", "aggregate").put("privacy", privacy())
                .put("truncated", truncated)
                .put("source", JSONObject()
                    .put("encoding", mime)
                    .put("sampleRate", srcRate)
                    .put("channels", srcChannels)
                    .put("durationUs", durationUs))
                .put("output", JSONObject()
                    .put("sampleRate", PcmResampler16k.TARGET_RATE)
                    .put("channels", 1)
                    .put("bitsPerSample", 16)
                    .put("samples", produced16)
                    .put("durationMs", produced16 * 1000L / PcmResampler16k.TARGET_RATE))
                .put("aggregate", aggregate.toJson())
        } catch (e: Exception) {
            return fail("decode_failed")
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /** Feed one decoded output buffer (16-bit or float PCM, [channels] interleaved) into [resampler] in slices. */
    private fun feedPcm(resampler: PcmResampler16k, buf: ByteBuffer, offset: Int, size: Int,
                        channels: Int, isFloat: Boolean, scratch: ShortArray) {
        val dup = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        dup.position(offset)
        dup.limit(offset + size)
        val step = (scratch.size / channels) * channels
        if (isFloat) {
            val fb = dup.asFloatBuffer()
            while (fb.hasRemaining()) {
                val take = (minOf(fb.remaining(), step) / channels) * channels
                if (take <= 0) break
                for (i in 0 until take) {
                    val v = fb.get() * 32768.0f
                    scratch[i] = Math.round(v).coerceIn(-32768, 32767).toShort()
                }
                resampler.feed(scratch, take)
            }
        } else {
            val sb = dup.asShortBuffer()
            while (sb.hasRemaining()) {
                val take = (minOf(sb.remaining(), step) / channels) * channels
                if (take <= 0) break
                sb.get(scratch, 0, take)
                resampler.feed(scratch, take)
            }
        }
    }
}

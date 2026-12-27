package kr.kivilab.appbot.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

/** Read-only diagnostics. Never opens a decoder, microphone, model download or text history. */
internal object DictationStatus {
    enum class Route(val command: String) {
        ALL("status"), MODEL("model-status"), REVIEW("review-status"), ARCHIVE("archive-status");
        companion object {
            const val USAGE = "usage: dictation status|model-status|review-status|archive-status (read-only)"
            fun parse(raw: Any?, argumentCount: Int): Route? {
                if (argumentCount != 1) return null
                val argv = when (raw) {
                    is String -> raw.trim().split(Regex("\\s+"))
                    is JSONArray -> if (raw.length() == 2 && (0 until raw.length()).all { raw.opt(it) is String })
                        listOf(raw.getString(0), raw.getString(1)) else return null
                    else -> return null
                }
                return entries.find { argv == listOf("dictation", it.command) }
            }
        }
    }

    internal fun modelState(available: Boolean, phase: DictationForegroundGate.Phase,
                            installed: () -> Boolean): String = when {
        !available -> "unsupported"
        phase == DictationForegroundGate.Phase.ACTIVE -> "active_verified"
        runCatching(installed).getOrDefault(false) -> "present_unverified"
        else -> "missing_or_inaccessible"
    }

    private fun timingJson(timing: DictationWorkerTiming.Snapshot): JSONObject {
        fun counter(c: DictationWorkerTiming.Counter) = JSONObject()
            .put("count", c.count).put("last_ms", c.lastMs).put("last_audio_ms", c.lastAudioMs)
            .put("max_ms", c.maxMs).put("max_audio_ms", c.maxAudioMs)
            .put("total_wall_ms", c.totalWallMs).put("total_audio_ms", c.totalAudioMs)
            .put("total_wall_us", c.totalWallUs)
        return JSONObject().put("plain_asr", counter(timing.plainAsr))
            .put("lexical_asr", counter(timing.lexicalAsr)).put("acoustic_hint", counter(timing.acousticHint))
            .put("vad", counter(timing.vad)).put("archive", counter(timing.archive)).put("live_preview", counter(timing.livePreview))
    }

    /** Counts, flags and level figures only; no microphone id, description, sample or word. */
    private fun detailJson(d: StereoCaptureContract.Detail) = JSONObject()
        .put("source", d.source).put("preferred_device", d.preferredDevice)
        .put("reason", d.reason.name.lowercase(Locale.ROOT)).put("probes", d.probes).put("waited_ms", d.waitedMs)
        .put("routed_device", d.routedDevice).put("configured_device", d.configuredDevice)
        .put("microphones", d.microphones).put("distinct_ids", d.distinctIds)
        .put("distinct_descriptions", d.distinctDescriptions).put("blank_descriptions", d.blankDescriptions)
        .put("channel_mappings", org.json.JSONArray(d.mics.map {
            JSONObject().put("direct", org.json.JSONArray(it.direct)).put("processed", org.json.JSONArray(it.processed))
        }))
        .put("signal", d.signal?.let { s ->
            JSONObject().put("frames", s.frames).put("identical_permille", s.identicalPermille)
                .put("correlation_permille", s.correlationPermille ?: JSONObject.NULL)
                .put("first_rms", s.firstRms).put("second_rms", s.secondRms)
                .put("source", d.signalSource ?: d.source)
        } ?: JSONObject.NULL)

    internal fun result(route: Route, available: Boolean, phase: DictationForegroundGate.Phase,
                        model: () -> String, review: () -> WhisperReviewStore.Mode,
                        archive: () -> PrivateDictationArchive.StatusCounts?,
                        queue: DictationQueueSnapshot? = null,
                        stereoMode: () -> DictationStereoTrial.Mode? = { null },
                        stereoDiagnostic: () -> StereoCaptureContract.StartupDiagnostic? = { null }): JSONObject {
        val out = JSONObject().put("ok", true).put("schema", 1)
        if (route == Route.ALL || route == Route.MODEL) {
            out.put("engine_available", available)
                .put("phase", phase.name.lowercase(Locale.ROOT)).put("model_status", model())
        }
        if (route == Route.ALL || route == Route.REVIEW)
            out.put("whisper_review_mode", review().name.lowercase(Locale.ROOT))
        // review_count is among latest_count recent archive rows; ime_count is separately
        // bounded to the latest nine IME-eligible rows, not an additive total.
        if (route == Route.ALL || route == Route.ARCHIVE) {
            val counts = archive()
            out.put("archive_status", when { counts == null -> "unavailable"; counts.created() -> "ready"; else -> "not_created" })
                .put("latest_count", counts?.latest() ?: JSONObject.NULL)
                .put("review_count", counts?.review() ?: JSONObject.NULL)
                .put("ime_count", counts?.ime() ?: JSONObject.NULL)
        }
        if (route == Route.ALL) {
            // Reading this enum never initializes the native engine or reads /proc/cpuinfo.
            out.put("native_variant", DictationNativeLibrary.loadedVariant.name.lowercase(Locale.ROOT))
            out.put("capture_queue", queue?.let { q ->
            JSONObject().put("queued_ms", q.queuedMillis).put("peak_queued_ms", q.peakMillis)
                .put("capacity_frames", q.capacityFrames).put("dropped_frames", q.droppedFrames)
                .put("dropped_samples", q.droppedSamples).put("route_discarded_samples", q.routeDiscardedSamples)
                .put("platform_estimated_lost_samples", q.platformEstimatedLostSamples)
                .put("current_pressure", q.currentPressure.name.lowercase(Locale.ROOT))
                .put("historical_loss", q.historicalLoss)
                .put("worker_timing", q.workerTiming?.let(::timingJson) ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
            // Only the authorized current capture may supply this enum; never the next preference.
            out.put("stereo_mode", stereoMode()?.name?.lowercase(Locale.ROOT) ?: JSONObject.NULL)
            out.put("stereo_startup_diagnostic", stereoDiagnostic()?.let { diagnostic ->
                JSONObject().put("unprocessed_support", diagnostic.rawSource.name.lowercase(Locale.ROOT))
                    .put("record_format", diagnostic.record.name.lowercase(Locale.ROOT))
                    .put("client_format", diagnostic.client.name.lowercase(Locale.ROOT))
                    .put("device_format", diagnostic.device.name.lowercase(Locale.ROOT))
                    .put("mapping", diagnostic.mapping.name.lowercase(Locale.ROOT))
                    .also { out -> diagnostic.detail?.let { out.put("detail", detailJson(it)) } }
            } ?: JSONObject.NULL)
        }
        return out
    }

    fun read(context: Context, route: Route, available: Boolean, phase: DictationForegroundGate.Phase,
             queue: DictationQueueSnapshot? = null,
             stereoMode: () -> DictationStereoTrial.Mode? = { null },
                        stereoDiagnostic: () -> StereoCaptureContract.StartupDiagnostic? = { null }): JSONObject =
        result(route, available, phase, {
            modelState(available, phase) {
                val root = context.noBackupFilesDir.toPath().resolve("offline-models")
                Files.isDirectory(root, NOFOLLOW_LINKS) && listOf(DictationCanaryModels.asr, DictationCanaryModels.vad).all { model ->
                    val path = root.resolve(model.sha256 + ".model")
                    Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == model.size
                }
            }
        }, { WhisperReviewStore.current.mode() }, { PrivateDictationArchive.statusCounts(context) }, queue, stereoMode, stereoDiagnostic)
}

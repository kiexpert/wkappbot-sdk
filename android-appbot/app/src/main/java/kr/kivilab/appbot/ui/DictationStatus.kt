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

    private fun streamJson(s: StreamRecognitionDiagnostics.Snapshot) = JSONObject()
        .put("begin_attempts", s.beginAttempts).put("begin_unavailable", s.beginUnavailable)
        .put("feed_calls", s.feedCalls).put("feed_samples", s.feedSamples)
        .put("feed_token_bearing_calls", s.feedTokenBearingCalls)
        .put("feed_wall_us", s.feedWallUs).put("max_feed_wall_us", s.maxFeedWallUs)
        .put("finish_calls", s.finishCalls).put("finish_token_bearing_calls", s.finishTokenBearingCalls)
        .put("finish_wall_us", s.finishWallUs).put("max_finish_wall_us", s.maxFinishWallUs)
        .put("fallback_eligible_checks", s.fallbackEligibleChecks)
        .put("fallback_ineligible_checks", s.fallbackIneligibleChecks)

    private fun acousticJson(s: WkHushCaptureTracker.Evidence) = JSONObject()
        .put("available", s.counts != null).put("capture_peak", s.capturePeak)
        .put("fed_frames", s.fedFrames).put("dropped_frames", s.droppedFrames).put("route_resets", s.routeResets)
        .apply {
            val c = s.counts
            put("active", c?.active ?: JSONObject.NULL).put("peak", c?.peak ?: JSONObject.NULL)
                .put("spawned", c?.spawned ?: JSONObject.NULL).put("accepted", c?.accepted ?: JSONObject.NULL)
                .put("expired", c?.expired ?: JSONObject.NULL).put("cap_evictions", c?.capEvictions ?: JSONObject.NULL)
        }

    internal fun result(route: Route, available: Boolean, phase: DictationForegroundGate.Phase,
                        model: () -> String, review: () -> WhisperReviewStore.Mode,
                        archive: () -> PrivateDictationArchive.StatusCounts?,
                        queue: DictationQueueSnapshot? = null,
                        stereoMode: () -> DictationStereoTrial.Mode? = { null },
                        stereoDiagnostic: () -> StereoCaptureContract.StartupDiagnostic? = { null },
                        detail: () -> JSONObject? = { null }): JSONObject {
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
                .put("stream_recognition", q.streamRecognition?.let(::streamJson) ?: JSONObject.NULL)
                .put("acoustic_tracker", q.acousticTracks?.let(::acousticJson) ?: JSONObject.NULL)
                .apply { q.finalBacklog?.let { put("finals_archived_from_live", it.archivedFromLive)
                    .put("finals_waited_at_bound", it.waitedAtBound) } }
            } ?: JSONObject.NULL)
            // Only the authorized current capture may supply this enum; never the next preference.
            out.put("stereo_mode", stereoMode()?.name?.lowercase(Locale.ROOT) ?: JSONObject.NULL)
            out.put("stereo_startup_diagnostic", stereoDiagnostic()?.let { diagnostic ->
                JSONObject().put("unprocessed_support", diagnostic.rawSource.name.lowercase(Locale.ROOT))
                    .put("record_format", diagnostic.record.name.lowercase(Locale.ROOT))
                    .put("client_format", diagnostic.client.name.lowercase(Locale.ROOT))
                    .put("device_format", diagnostic.device.name.lowercase(Locale.ROOT))
                    .put("mapping", diagnostic.mapping.name.lowercase(Locale.ROOT))
                    .apply { diagnostic.detail?.let { put("detail", stereoRejectedJson(it)) } }
            } ?: JSONObject.NULL)
            detail()?.let { more -> more.keys().forEach { out.put(it, more.get(it)) } }
        }
        return out
    }

    private fun stereoRejectedJson(d: StereoRejectedDiagnostic.Detail) = JSONObject()
        .put("rejection", d.rejection.name.lowercase(Locale.ROOT))
        .put("requested_source", d.requested.name.lowercase(Locale.ROOT))
        .put("client_source", d.clientSource.name.lowercase(Locale.ROOT))
        .put("effective_source", d.effectiveSource.name.lowercase(Locale.ROOT))
        .put("client_silenced", d.clientSilenced)
        .put("primary_route", d.primaryRoute.name.lowercase(Locale.ROOT))
        .put("configured_route", d.configuredRoute.name.lowercase(Locale.ROOT))
        .put("record_channels", d.recordChannels).put("client_channels", d.clientChannels)
        .put("device_channels", d.deviceChannels).put("mapping_shape", d.shape?.let { s ->
            JSONObject().put("microphone_count", s.microphones).put("distinct_ids", s.distinctIds)
                .put("distinct_descriptions", s.distinctDescriptions).put("blank_descriptions", s.blankDescriptions)
                .put("direct_channel_0", s.direct0).put("direct_channel_1", s.direct1)
                .put("other_mappings", s.otherMappings)
        } ?: JSONObject.NULL)

    fun read(context: Context, route: Route, available: Boolean, phase: DictationForegroundGate.Phase,
             queue: DictationQueueSnapshot? = null,
             stereoMode: () -> DictationStereoTrial.Mode? = { null },
                        stereoDiagnostic: () -> StereoCaptureContract.StartupDiagnostic? = { null },
             detail: () -> JSONObject? = { null },
             externalAsr: Boolean = false): JSONObject =
        result(route, available, phase, {
            modelState(available, phase) {
                val root = context.noBackupFilesDir.toPath().resolve("offline-models")
                // Default (wkhush-only) needs only the Silero VAD detector; the whisper.cpp ASR model is opt-in only.
                val required = if (externalAsr) DictationCanaryModels.externalAsrRequired else DictationCanaryModels.defaultRequired
                Files.isDirectory(root, NOFOLLOW_LINKS) && required.all { model ->
                    val path = root.resolve(model.sha256 + ".model")
                    Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == model.size
                }
            }
        }, { WhisperReviewStore.current.mode() }, { PrivateDictationArchive.statusCounts(context) }, queue, stereoMode, stereoDiagnostic, detail)
}

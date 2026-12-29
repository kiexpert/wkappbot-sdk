package kr.kivilab.appbot.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationStatus.Route
import kr.kivilab.appbot.McpActionGate
import kr.kivilab.appbot.RequiredSkills

class DictationStatusTest {
    @Test fun exactReadOnlyArguments() {
        for (route in Route.entries) {
            assertEquals(route, Route.parse("dictation ${route.command}", 1))
            assertEquals(route, Route.parse(JSONArray(listOf("dictation", route.command)), 1))
        }
        for (raw in listOf(null, "dictation", "dictation stop", "dictation start", "dictation status extra",
            "dictation status; sh", "DICTATION status", JSONArray(listOf("dictation", 3)),
            JSONArray(listOf("dictation", "status", "text")))) assertNull(Route.parse(raw, 1))
        assertNull(Route.parse("dictation status", 2))
    }
    @Test fun scopedQueriesDoNotAccessOtherSources() {
        val model = DictationStatus.result(Route.MODEL, true, Phase.STARTING, { "present_unverified" },
            { error("review should not be read") }, { error("archive should not be read") },
            stereoMode = { error("stereo should not be read") },
            stereoDiagnostic = { error("diagnostic should not be read") })
        assertEquals(setOf("ok","schema","engine_available","phase","model_status"), model.keys().asSequence().toSet())
        val review = DictationStatus.result(Route.REVIEW, true, Phase.OFF, { error("model") },
            { WhisperReviewStore.Mode.NEXT_CAPTURE }, { error("archive") },
            stereoMode = { error("stereo should not be read") },
            stereoDiagnostic = { error("diagnostic should not be read") })
        assertEquals("next_capture", review.getString("whisper_review_mode"))
        assertEquals(setOf("ok","schema","whisper_review_mode"), review.keys().asSequence().toSet())
        val archive = DictationStatus.result(Route.ARCHIVE, true, Phase.OFF, { error("model") }, { error("review") },
            { PrivateDictationArchive.StatusCounts(9,2,8,true) },
            stereoMode = { error("stereo should not be read") },
            stereoDiagnostic = { error("diagnostic should not be read") })
        assertEquals(setOf("ok","schema","archive_status","latest_count","review_count","ime_count"), archive.keys().asSequence().toSet())
        assertEquals(9, archive.getInt("latest_count")); assertEquals(2, archive.getInt("review_count")); assertEquals(8, archive.getInt("ime_count"))
    }
    @Test fun stereoStatusReportsOnlyCurrentFixedEnumOrUnknown() {
        for (mode in DictationStereoTrial.Mode.entries) {
            val out = DictationStatus.result(Route.ALL, true, Phase.ACTIVE, { "active_verified" },
                { WhisperReviewStore.Mode.ACTIVE }, { null }, stereoMode = { mode })
            assertEquals(mode.name.lowercase(java.util.Locale.ROOT), out.getString("stereo_mode"))
        }
        val unknown = DictationStatus.result(Route.ALL, true, Phase.OFF, { "present_unverified" },
            { WhisperReviewStore.Mode.OFF }, { null }, stereoMode = { null })
        assertTrue(unknown.has("stereo_mode")); assertTrue(unknown.isNull("stereo_mode"))
    }
    @Test fun stereoDiagnosticIsFixedFiveFieldsAndNullWhenUnavailable() {
        val snapshot = StereoCaptureContract.StartupDiagnostic(
            StereoCaptureContract.RawSourceSupport.SUPPORTED,
            StereoCaptureContract.FormatKind.PCM16_STEREO_16K,
            StereoCaptureContract.FormatKind.PCM16_STEREO_16K,
            StereoCaptureContract.FormatKind.PCM16_STEREO_48K,
            StereoCaptureContract.MappingKind.INDEPENDENT_DIRECT)
        val out = DictationStatus.result(Route.ALL,true,Phase.ACTIVE,{"active_verified"},
            {WhisperReviewStore.Mode.ACTIVE},{null}, stereoDiagnostic = {snapshot})
        val diagnostic = out.getJSONObject("stereo_startup_diagnostic")
        assertEquals(setOf("unprocessed_support","record_format","client_format","device_format","mapping"),
            diagnostic.keys().asSequence().toSet())
        assertEquals("supported",diagnostic.getString("unprocessed_support"))
        assertEquals("independent_direct",diagnostic.getString("mapping"))
        assertTrue(out.isNull("stereo_mode"))
        assertTrue(DictationStatus.result(Route.ALL,false,Phase.OFF,{"unsupported"},
            {WhisperReviewStore.Mode.OFF},{null}).isNull("stereo_startup_diagnostic"))
    }

    @Test fun stereoRejectedDetailReportsCategoriesWithoutIdentity() {
        val f = StereoCaptureContract.FormatKind.PCM16_STEREO_16K
        val snapshot = StereoCaptureContract.StartupDiagnostic(
            StereoCaptureContract.RawSourceSupport.UNSUPPORTED, f,f,f,
            StereoCaptureContract.MappingKind.NON_INDEPENDENT,
            StereoRejectedDiagnostic.Detail(StereoCaptureContract.Failure.MAPPING,
                StereoRejectedDiagnostic.Source.MIC, StereoRejectedDiagnostic.Source.MIC,
                StereoRejectedDiagnostic.Source.OTHER, false,
                StereoRejectedDiagnostic.Presence.PRESENT, StereoRejectedDiagnostic.Presence.ABSENT,
                2,2,2,StereoRejectedDiagnostic.Shape(1,1,1,0,1,1,0)))
        val out = DictationStatus.result(Route.ALL,true,Phase.ACTIVE,{"active_verified"},
            {WhisperReviewStore.Mode.ACTIVE},{null}, stereoDiagnostic = {snapshot})
        val detail = out.getJSONObject("stereo_startup_diagnostic").getJSONObject("detail")
        assertEquals("mapping",detail.getString("rejection"))
        assertEquals("mic",detail.getString("requested_source"))
        assertFalse(detail.has("audio_mode"))
        assertFalse(detail.getBoolean("client_silenced"))
        assertEquals(2,detail.getInt("device_channels"))
        assertEquals(1,detail.getJSONObject("mapping_shape").getInt("microphone_count"))
        assertFalse(detail.has("device_id"))
        assertFalse(detail.has("session_id"))
        assertFalse(detail.has("application"))
    }

    @Test fun unknownArchiveDoesNotLieWithZero() {
        val missing = DictationStatus.result(Route.ALL,false,Phase.OFF,{"unsupported"},{WhisperReviewStore.Mode.OFF},{null})
        assertEquals("unavailable", missing.getString("archive_status"))
        assertTrue(missing.isNull("latest_count")); assertTrue(missing.isNull("review_count")); assertTrue(missing.isNull("ime_count"))
        val empty = DictationStatus.result(Route.ARCHIVE,false,Phase.OFF,{error("model")},{error("review")},
            {PrivateDictationArchive.StatusCounts(0,0,0,false)})
        assertEquals("not_created", empty.getString("archive_status")); assertEquals(0, empty.getInt("latest_count"))
    }
    @Test fun queueDiagnosticsAreNumbersOnlyAndDoNotLoadNativeEngine() {
        val loadedBefore = DictationNativeLibrary.loadedVariant
        val q = DictationQueueSnapshot(1600, 32_000, 2, 640, 320, 80, 4500,
            DictationBacklogMonitor.Level.KEEPING_UP, true)
        val out = DictationStatus.result(Route.ALL, true, Phase.ACTIVE, { "active_verified" },
            { WhisperReviewStore.Mode.ACTIVE }, { null }, q)
        val c = out.getJSONObject("capture_queue")
        assertEquals(setOf("queued_ms", "peak_queued_ms", "capacity_frames", "dropped_frames", "dropped_samples",
            "route_discarded_samples", "platform_estimated_lost_samples", "current_pressure", "historical_loss", "worker_timing",
            "stream_recognition", "acoustic_tracker"), c.keys().asSequence().toSet())
        assertEquals(100L, c.getLong("queued_ms")); assertEquals(2000L, c.getLong("peak_queued_ms"))
        assertEquals(2L, c.getLong("dropped_frames")); assertEquals(80L, c.getLong("platform_estimated_lost_samples"))
        assertEquals("keeping_up", c.getString("current_pressure")); assertTrue(c.getBoolean("historical_loss"))
        assertTrue(c.isNull("worker_timing"))
        assertTrue(c.isNull("stream_recognition"))
        assertTrue(c.isNull("acoustic_tracker"))
        assertEquals(loadedBefore, DictationNativeLibrary.loadedVariant)
        assertEquals(loadedBefore.name.lowercase(java.util.Locale.ROOT), out.getString("native_variant"))
    }
    @Test fun trackerStatusContainsOnlyMeasuredNumbersAndUnavailableIsNotZero() {
        val measured = WkHushCaptureTracker.Evidence(
            WkHushCaptureTracker.Counts(3, 5, 8, 1, 4, 1), 5, 100, 0, 1)
        val q = DictationQueueSnapshot(0, 0, 0, 0, 0, 0, 4,
            DictationBacklogMonitor.Level.KEEPING_UP, false, acousticTracks = measured)
        fun json(snapshot: DictationQueueSnapshot) = DictationStatus.result(Route.ALL, true, Phase.ACTIVE,
            {"active_verified"}, {WhisperReviewStore.Mode.ACTIVE}, {null}, snapshot)
            .getJSONObject("capture_queue").getJSONObject("acoustic_tracker")
        val a = json(q)
        assertTrue(a.getBoolean("available"))
        assertEquals(5, a.getInt("capture_peak"))
        assertEquals(1L, a.getLong("cap_evictions"))
        assertEquals(8L, a.getLong("spawned"))
        assertEquals(setOf("available", "capture_peak", "fed_frames", "dropped_frames", "route_resets",
            "active", "peak", "spawned", "accepted", "expired", "cap_evictions"), a.keys().asSequence().toSet())
        val unknown = json(q.copy(acousticTracks = measured.copy(counts = null, droppedFrames = 1)))
        assertFalse(unknown.getBoolean("available")); assertTrue(unknown.isNull("active"))
        assertEquals(1L, unknown.getLong("dropped_frames"))
    }
    @Test fun streamDiagnosticsExposeExactNumericFieldsWithoutLoadingNativeEngine() {
        val loadedBefore = DictationNativeLibrary.loadedVariant
        val stream = StreamRecognitionDiagnostics.Snapshot(
            beginAttempts = 2, beginUnavailable = 1, feedCalls = 3, feedSamples = 960,
            feedTokenBearingCalls = 2, feedWallUs = 3000, maxFeedWallUs = 1200,
            finishCalls = 1, finishTokenBearingCalls = 1, finishWallUs = 4400,
            maxFinishWallUs = 4400, fallbackEligibleChecks = 5, fallbackIneligibleChecks = 6)
        val q = DictationQueueSnapshot(0, 0, 0, 0, 0, 0, 4,
            DictationBacklogMonitor.Level.KEEPING_UP, false, streamRecognition = stream)
        val out = DictationStatus.result(Route.ALL, true, Phase.ACTIVE, { "active_verified" },
            { WhisperReviewStore.Mode.ACTIVE }, { null }, q)
        val c = out.getJSONObject("capture_queue").getJSONObject("stream_recognition")
        val expected = mapOf("begin_attempts" to 2L, "begin_unavailable" to 1L,
            "feed_calls" to 3L, "feed_samples" to 960L, "feed_token_bearing_calls" to 2L,
            "feed_wall_us" to 3000L, "max_feed_wall_us" to 1200L,
            "finish_calls" to 1L, "finish_token_bearing_calls" to 1L,
            "finish_wall_us" to 4400L, "max_finish_wall_us" to 4400L,
            "fallback_eligible_checks" to 5L, "fallback_ineligible_checks" to 6L)
        assertEquals(expected.keys, c.keys().asSequence().toSet())
        // Exact keys and numeric values exclude text, raw PCM, token/path and route identifiers.
        for ((key, value) in expected) {
            assertTrue(c.get(key) is Number)
            assertEquals(value, c.getLong(key))
        }
        assertEquals(loadedBefore, DictationNativeLibrary.loadedVariant)
        assertEquals(loadedBefore.name.lowercase(java.util.Locale.ROOT), out.getString("native_variant"))
    }
    @Test fun timingStagesAreIndependentAndKeepAudioSpanAtSlowestCall() {
        var now = 0L
        val t = DictationWorkerTiming { now }
        fun sample(stage: DictationWorkerTiming.Stage, samples: Int, ms: Long) =
            t.measure(stage, samples, { true }) { now += ms * 1_000_000; "unchanged" }
        assertEquals("unchanged", sample(DictationWorkerTiming.Stage.LEXICAL_ASR, 288_000, 22_000))
        sample(DictationWorkerTiming.Stage.LEXICAL_ASR, 160_000, 4_000)
        sample(DictationWorkerTiming.Stage.PLAIN_ASR, 32_000, 900)
        sample(DictationWorkerTiming.Stage.ACOUSTIC_HINT, 288_000, 60)
        repeat(7) {
            t.measure(DictationWorkerTiming.Stage.VAD, 320, { true }) { now += 700_000 }
        }
        sample(DictationWorkerTiming.Stage.ARCHIVE, 0, 17)
        val snapshot = t.snapshot()
        assertEquals(DictationWorkerTiming.Counter(2, 4_000, 10_000, 22_000, 18_000, 26_000, 28_000, 26_000_000), snapshot.lexicalAsr)
        assertEquals(DictationWorkerTiming.Counter(1, 900, 2_000, 900, 2_000, 900, 2_000, 900_000), snapshot.plainAsr)
        assertEquals(DictationWorkerTiming.Counter(1, 60, 18_000, 60, 18_000, 60, 18_000, 60_000), snapshot.acousticHint)
        assertEquals(DictationWorkerTiming.Counter(7, 0, 20, 0, 20, 0, 140, 4900), snapshot.vad)
        assertEquals(DictationWorkerTiming.Counter(1, 17, 0, 17, 0, 17, 0, 17_000), snapshot.archive)
        val q = DictationQueueSnapshot(0, 32_000, 0, 0, 0, 0, 4500,
            DictationBacklogMonitor.Level.KEEPING_UP, false, snapshot)
        val out = DictationStatus.result(Route.ALL, true, Phase.ACTIVE, { "active_verified" },
            { WhisperReviewStore.Mode.ACTIVE }, { null }, q)
        val timing = out.getJSONObject("capture_queue").getJSONObject("worker_timing")
        assertEquals(setOf("plain_asr", "lexical_asr", "acoustic_hint", "vad", "archive", "live_preview"), timing.keys().asSequence().toSet())
        for (name in timing.keys()) {
            val c = timing.getJSONObject(name)
            assertEquals(setOf("count", "last_ms", "last_audio_ms", "max_ms", "max_audio_ms", "total_wall_ms", "total_audio_ms", "total_wall_us"), c.keys().asSequence().toSet())
            assertTrue(c.keys().asSequence().all { c.get(it) is Number })
        }
        assertEquals(22_000L, timing.getJSONObject("lexical_asr").getLong("max_ms"))
        assertEquals(26_000L, timing.getJSONObject("lexical_asr").getLong("total_wall_ms"))
        assertEquals(28_000L, timing.getJSONObject("lexical_asr").getLong("total_audio_ms"))
        assertEquals(60L, timing.getJSONObject("acoustic_hint").getLong("total_wall_ms"))
        assertEquals(4900L, timing.getJSONObject("vad").getLong("total_wall_us"))
        assertEquals(0L, timing.getJSONObject("archive").getLong("total_audio_ms"))
    }

    @Test fun timingDiscardsRevokedWorkOnReplacementOrStopAndNewCaptureStartsEmpty() {
        var now = 0L
        val t = DictationWorkerTiming { now }
        val generation = java.util.concurrent.atomic.AtomicInteger(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            t.measure(DictationWorkerTiming.Stage.LEXICAL_ASR, 288_000, { generation.get() == 1 }) {
                entered.countDown()
                check(released.await(5, java.util.concurrent.TimeUnit.SECONDS))
                now += 22_000_000_000L
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            generation.set(2) // route replaced while native call blocked
            assertEquals(0L, t.snapshot().lexicalAsr.count)
        } finally { released.countDown(); worker.join(5_000) }
        assertFalse(worker.isAlive)
        assertEquals(0L, t.snapshot().lexicalAsr.count)
        t.measure(DictationWorkerTiming.Stage.PLAIN_ASR, 16_000, { generation.get() == 2 }) {
            now += 500_000_000L
        }
        t.measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, 16_000, { generation.get() == 2 }) {
            generation.set(0); now += 50_000_000L
        }
        assertEquals(1L, t.snapshot().plainAsr.count)
        assertEquals(500L, t.snapshot().plainAsr.totalWallMs)
        assertEquals(500_000L, t.snapshot().plainAsr.totalWallUs)
        assertEquals(1000L, t.snapshot().plainAsr.totalAudioMs)
        assertEquals(DictationWorkerTiming.Counter(), t.snapshot().lexicalAsr)
        assertEquals(DictationWorkerTiming.Counter(), t.snapshot().acousticHint)
        assertEquals(DictationWorkerTiming.Snapshot(DictationWorkerTiming.Counter(),
            DictationWorkerTiming.Counter(), DictationWorkerTiming.Counter()), DictationWorkerTiming().snapshot())
    }

    @Test fun revokedVadAndArchiveSamplesDoNotEnterCounters() {
        for (stage in listOf(DictationWorkerTiming.Stage.VAD, DictationWorkerTiming.Stage.ARCHIVE)) {
            var now = 0L
            val t = DictationWorkerTiming { now }
            val current = java.util.concurrent.atomic.AtomicBoolean(true)
            val span = if (stage == DictationWorkerTiming.Stage.VAD) 320 else 0
            assertEquals("unchanged", t.measure(stage, span, current::get) {
                current.set(false)
                now += 900_000
                "unchanged"
            })
            assertEquals(DictationWorkerTiming.Counter(), t.snapshot().vad)
            assertEquals(DictationWorkerTiming.Counter(), t.snapshot().archive)
            assertNull(t.activeStage())
        }
    }

    @Test fun everyStatusCommandKeepsTheRealSessionAndIntentGate() {
        val g = McpActionGate { 12345L }
        val hash = "a".repeat(64)
        g.listRequired = true
        g.setRequired(RequiredSkills("fixture-version", mapOf("on-load" to hash)))
        for (route in Route.entries) {
            val a = JSONObject().put("args", JSONArray(listOf("dictation", route.command)))
            assertTrue(g.check(null, "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.check("other", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.recordRead("owner", "on-load", hash, "fixture-version"))
            if (route == Route.ALL) assertTrue(g.check("owner", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.recordSearch("owner", 3))
            assertSame(McpActionGate.Decision.Allow, g.check("owner", "wkappbot_cli", a))
            assertTrue(g.check("other", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
        }
    }
    @Test fun modelStatusNeverDownloadsOrHashes() {
        assertEquals("unsupported", DictationStatus.modelState(false, Phase.OFF) { error("model probe") })
        assertEquals("active_verified", DictationStatus.modelState(true, Phase.ACTIVE) { error("model probe") })
        assertEquals("present_unverified", DictationStatus.modelState(true, Phase.OFF) { true })
        assertEquals("missing_or_inaccessible", DictationStatus.modelState(true, Phase.OFF) { false })
        assertEquals("missing_or_inaccessible", DictationStatus.modelState(true, Phase.OFF) { throw SecurityException() })
    }
}

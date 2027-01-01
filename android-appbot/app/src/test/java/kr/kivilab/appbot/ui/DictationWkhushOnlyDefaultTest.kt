package kr.kivilab.appbot.ui

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner direction (final, 2027-01-01): dictation is wkhush whisper-token (acoustic) only.
 * No external sentence / ASR / language model (whisper.cpp final, SenseVoice or streaming
 * Zipformer live text, #1781 fusion, any corrector) may start or intervene — the earlier
 * external-ASR opt-in is removed, and a leftover `external_asr_opt_in=true` setting must be
 * ignored fail-closed. Silero VAD probability is a metric only and never blocks token or
 * syllable collection. Synthetic frames and source text only; no microphone, model, database
 * or file is opened.
 */
class DictationWkhushOnlyDefaultTest {
    private class FakeDetector : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0].toInt() != 0
        override fun reset() {}
    }

    @Test fun shippedPolicyNeverActivatesExternalAsrEvenWithLegacyValues() {
        assertFalse(DictationAsrPolicy.externalAsrActive())
        assertFalse("legacy SharedPreferences external_asr_opt_in=true is ignored", DictationAsrPolicy.externalAsrActive(legacyOptIn = true))
        assertFalse(DictationAsrPolicy.externalAsrActive(legacyOptIn = true, legacyMode = "external_asr_opt_in"))
        assertFalse(DictationAsrPolicy.externalAsrActive(legacyMode = "EXTERNAL_ASR_OPT_IN"))
        assertFalse(DictationAsrPolicy.needsWhisperAsrModel())
        assertTrue(DictationAsrPolicy.needsVadModel()) // Silero VAD is not an ASR/LM
        assertEquals("wkhush_only", DictationAsrPolicy.WIRE_NAME)
        assertEquals(1L, DictationAsrPolicy.downloadMegabytes)
        assertEquals(1L, DictationCanaryModels.downloadMegabytes)
        assertEquals(listOf(DictationCanaryModels.vad), DictationCanaryModels.defaultRequired)
    }

    @Test fun wkhushOnlyPipelineArchivesNoTextAndStillShowsTheAcousticGlyph() {
        val rows = mutableListOf<String>()
        val results = OfflineDictationResults(sink = { _, _, _, text, _ ->
            rows.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val stats = DictationLiveStats().also { it.start() }
        var speech = false
        val progress = mutableListOf<DictationLiveProgress?>()
        var archived = 0
        var clipCalls = 0
        val graph = OfflineDictationPipeline(
            results, lifecycle, lifecycle.start(true, true, true, true)!!,
            object : LocalPcmCapture.Source {
                override fun read(buffer: ShortArray): Int {
                    buffer.fill(if (speech) 1200.toShort() else 0.toShort())
                    return 320
                }
                override fun activeDeviceId(): Int? = 9
                override fun close() = Unit
            }, { true },
            DictationRecognizerComposition.wkhushOnly(FakeDetector(), onProgress = { progress.add(it) }),
            asynchronousCapture = false,
            asyncFinals = false,
            onSubmitted = { ok, _ -> if (ok) archived++ },
            onReason = stats::reason,
            onFusion = { error("fusion must never run on the shipped wkhush-only path") },
            onFinalClip = { _, _, _, _, _ -> clipCalls++ },
        )
        graph.use {
            speech = true
            repeat(10) { graph.advance() }
            val collecting = progress.lastOrNull { it != null && it.stage == DictationLiveProgress.Stage.COLLECTING }
            assertNotNull("the non-linguistic live glyph is still published while speaking", collecting)
            assertTrue(collecting!!.shorthand.isNotEmpty())
            speech = false
            repeat(40) { graph.advance() }
            assertTrue("the shipped wkhush-only path archives no sentence text", rows.isEmpty())
            assertEquals(0, archived)
            assertEquals(0, clipCalls)
            assertNull("no ASR text preview exists on the shipped path", graph.currentPreview())
        }
        assertTrue(rows.isEmpty())
        val s = stats.snapshot()
        assertEquals(0L, s.finals)
        assertEquals(0L, s.finalsFromLive)
        assertEquals(0L, s.droppedNoLive)
        assertEquals(0L, s.whisperWon)
        assertEquals(0L, s.senseVoiceWon)
        assertEquals(0L, s.altPreserved)
    }

    @Test fun sileroLowProbabilityIsMetricOnlyAndNeverBlocksCollection() {
        // Low Silero probability with a voiced boundary: the glyph and the endpoint collection still run.
        var probability: Float? = null
        val recorded = mutableListOf<Float>()
        val progress = mutableListOf<DictationLiveProgress?>()
        var decodes = 0
        val recognizer = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override val probabilityUpdate get() = probability
            override fun speech(frame: ShortArray) = frame[0].toInt() != 0
            override fun reset() = Unit
        }, { _, _ ->
            decodes++
            OfflineDictationPipeline.Observation.Endpoint("속삭", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, null, retainLeadingAudio = true, onProgress = { progress.add(it) },
            onVadProbability = { recorded.add(it) })
        fun feed(marker: Int, p: Float) {
            probability = p
            recognizer.acceptPcm16(ShortArray(320) { marker.toShort() }, 320)
        }
        repeat(5) { feed(1400, 0.01f) }
        repeat(32) { feed(0, 0.02f) }
        assertEquals("low Silero probability must not block the endpoint", 1, decodes)
        assertTrue(progress.any { it != null && it.stage == DictationLiveProgress.Stage.COLLECTING && it.shorthand.isNotEmpty() })
        assertTrue(recorded.isNotEmpty() && recorded.all { it == 0.01f || it == 0.02f })

        // Even VAD-negative low-probability frames keep feeding the non-linguistic live glyph.
        val unclassified = mutableListOf<DictationLiveProgress?>()
        val idleRecorded = mutableListOf<Float>()
        val idle = DictationRecognizerComposition.wkhushOnly(object : BoundedOfflineUtterance.Detector {
            override val probabilityUpdate get() = 0.02f
            override fun speech(frame: ShortArray) = false
            override fun reset() = Unit
        }, onProgress = { unclassified.add(it) }, onVadProbability = { idleRecorded.add(it) })
        repeat(15) { idle.acceptPcm16(ShortArray(320) { 2000.toShort() }, 320) }
        assertTrue(unclassified.any { it != null && it.stage == DictationLiveProgress.Stage.UNCLASSIFIED && it.shorthand.isNotEmpty() })
        assertEquals(15, idleRecorded.size)

        // The probability is published as a metric only; invalid scores are ignored.
        val stats = DictationLiveStats().also { it.start() }
        assertNull(stats.snapshot().vadProbability)
        stats.vadProbability(0.37f)
        assertEquals(0.37f, stats.snapshot().vadProbability!!, 0f)
        stats.vadProbability(2f)
        assertEquals(0.37f, stats.snapshot().vadProbability!!, 0f)
        val report = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 0, 0, false), false, true, null,
            DictationBacklogMonitor.Level.KEEPING_UP, false, stats.snapshot(), emptyList(), 7, 0L)) { 1L }
        assertEquals(0.37f, report.getDouble("vad_probability").toFloat(), 0f)
    }

    @Test fun statusNamesTheShippedModeAndKeepsWhisperCountersZero() {
        val stats = DictationLiveStats().also { it.start() }
        fun report(loaded: Boolean = false, ready: Boolean = false, active: Boolean = true) =
            DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 0, 200, ready), loaded, active, null,
                DictationBacklogMonitor.Level.KEEPING_UP, false, stats.snapshot(), emptyList(), 7, 0L)) { 1L }

        val shipped = report()
        assertEquals("wkhush_only", shipped.getString("asr_mode"))
        assertEquals("external_asr_off", shipped.getJSONObject("live_stream").getString("idle_reason"))
        assertTrue(shipped.isNull("vad_probability"))
        val counters: JSONObject = shipped.getJSONObject("counters")
        assertEquals(0L, counters.getLong("whisper_won"))
        assertEquals(0L, counters.getLong("sensevoice_won"))
        assertEquals(0L, counters.getLong("alt_preserved"))
        // Policy wins even if a caller claims an engine loaded: external sentence models stay off.
        assertEquals("external_asr_off", report(loaded = true, ready = true).getJSONObject("live_stream").getString("idle_reason"))
        assertEquals("dictation_off", report(active = false).getJSONObject("live_stream").getString("idle_reason"))
        stats.streamBegun()
        assertTrue(report().getJSONObject("live_stream").isNull("idle_reason"))
    }

    /** The Android-coupled wiring is a source contract here (Compose/Context are not on the JVM). */
    @Test fun shippedWiringHasNoExternalAsrOptInOrActivationPoint() {
        val main = File("src/main/java/kr/kivilab/appbot/ui")
        val owner = File(main, "OwnerOfflineDictation.kt").readText()
        assertTrue(owner.contains("DictationRecognizerComposition.wkhushOnly("))
        assertTrue(owner.contains("asyncFinals = false"))
        assertTrue(owner.contains("onVadProbability = DictationLiveStats.current::vadProbability"))
        for (gone in listOf("externalAsr", "opensWhisperFinal", "loadsExternalLiveText", "keepsWhisperReview",
            "OfflineWhisperSession.open", "DictationStreamEngine", "DictationWindowEngine", "WhisperReviewStore",
            "TrackFinalPool", "DeferredReviewCanary", "Rank15AdvisoryWorker", "trackProof")) {
            assertFalse("OwnerOfflineDictation must not wire $gone", owner.contains(gone))
        }

        val models = File(main, "DictationCanaryModels.kt").readText()
        assertTrue(models.contains("val defaultRequired: List<OfflineWhisperSession.Model> get() = listOf(vad)"))
        assertFalse(models.contains("externalAsrRequired"))
        assertFalse(models.contains("externalAsrDownloadMegabytes"))
        assertFalse(models.contains("prepareInstalled(context: Context, externalAsr"))
        // Policy size constants mirror the pinned model sizes asserted by DictationModelDownloadTest.
        assertTrue(models.contains("190_085_487") && DictationAsrPolicy.WHISPER_ASR_MODEL_BYTES == 190_085_487L)
        assertTrue(models.contains("885_098") && DictationAsrPolicy.VAD_MODEL_BYTES == 885_098L)

        val download = File(main, "DictationModelDownload.kt").readText()
        val prepare = download.substringAfter("suspend fun prepare(context: Context)").substringBefore("suspend fun speakerFiles")
        assertTrue(prepare.contains("prepareRequired(context, DictationCanaryModels.defaultRequired)"))
        assertFalse(download.contains("prepareExternalAsr"))
        assertFalse(download.contains("prepareStreaming"))
        assertFalse(download.contains("DictationStreamEngine.load"))
        assertFalse(download.contains("DictationCanaryModels.stream"))
        assertFalse("the shipped model preparation must not mention streaming engines", prepare.contains("stream"))

        val auto = File(main, "DictationAutoStartup.kt").readText()
        assertTrue(auto.contains("DictationCanaryModels.prepareInstalled(owner.applicationContext)"))
        assertTrue(auto.contains("clearLegacyExternalAsr(owner)"))
        assertTrue(auto.contains("remove(LEGACY_EXTERNAL_ASR)"))
        assertFalse(auto.contains("externalAsrEnabled"))
        assertFalse(auto.contains("setExternalAsrEnabled"))
        assertFalse(auto.contains("getBoolean(EXTERNAL_ASR"))
        assertFalse(auto.contains("putBoolean(EXTERNAL_ASR"))

        val controls = File(main, "DictationCanaryControls.kt").readText()
        assertFalse(controls.contains("dictation_external_asr_switch"))
        assertFalse(controls.contains("외부 ASR 실험 모드"))
        assertFalse(controls.contains("setExternalAsrEnabled"))
        assertTrue(controls.contains("DictationModelDownload.prepareSpeaker("))

        val status = File(main, "DictationStatus.kt").readText()
        assertFalse(status.contains("externalAsr"))

        // The status mode is fixed for the shipped mode and reports no live model, whatever is on disk.
        val server = File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        assertFalse(server.contains("externalAsr"))
        assertFalse(server.contains("dictationExternalAsrNow"))
        assertFalse(server.contains("DictationAsrPolicy"))
        assertFalse(server.contains("DictationStreamEngine"))
        assertFalse(server.contains("DictationWindowEngine"))
        assertTrue(server.contains("DictationLiveReport.Model(null, 0L, 0L, false, DictationLiveReport.MODEL_ID)"))
        assertTrue(server.contains("vadModel = DictationCanaryModels.vad"))

        // The emulator proof injects the legacy external_asr_opt_in=true and still asserts wkhush-only.
        val proof = File("../scripts/dictation-status/proof.sh").readText()
        assertTrue(proof.contains("wkhush_only.py --out"))
        assertTrue(proof.contains("<boolean name=\"external_asr_opt_in\" value=\"true\" />"))
        assertTrue(proof.contains("poll.py --phase"))
        val wkhush = File("../scripts/dictation-status/wkhush_only.py").readText()
        assertTrue(wkhush.contains("\"asr_mode\") != \"wkhush_only\""))
        val poll = File("../scripts/dictation-status/poll.py").readText()
        assertTrue(poll.contains("\"asr_mode\") != \"wkhush_only\""))
    }
}

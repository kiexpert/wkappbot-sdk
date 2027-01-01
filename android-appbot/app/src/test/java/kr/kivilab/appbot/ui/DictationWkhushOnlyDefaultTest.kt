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
 * ignored fail-closed.
 *
 * Silero VAD is an optional probability metric only: missing/corrupt/open-failing and
 * all-negative/all-positive Silero must leave boundaries, live glyph and collection identical,
 * and must never block dictation start or the wkhush token path.
 * Synthetic frames and source text only; no microphone, model, database or file is opened.
 */
class DictationWkhushOnlyDefaultTest {
    /** Optional metric double: fixed Silero answer/score, or a native-style failure. */
    private class FakeSilero(
        private val voiced: Boolean = false,
        private val score: Float? = null,
        private val fail: Boolean = false,
    ) : BoundedOfflineUtterance.Detector {
        var calls = 0
        override val probabilityUpdate: Float? get() = score
        override fun speech(frame: ShortArray): Boolean {
            calls++
            if (fail) error("native vad failure")
            return voiced
        }
        override fun reset() {
            if (fail) error("native vad reset failure")
        }
        override fun close() {
            if (fail) error("native vad close failure")
        }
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
            // No Silero metric at all: the shipped path must show the rhythm glyph without it.
            DictationRecognizerComposition.wkhushOnly(onProgress = { progress.add(it) }),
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

    private fun script(): List<ShortArray> = buildList {
        repeat(5) { add(ShortArray(320) { 64.toShort() }) }          // idle acoustic activity (glyph only)
        repeat(6) { add(ShortArray(320) { 1400.toShort() }) }        // physical voiced frames
        repeat(4) { add(ShortArray(320) { 64.toShort() }) }          // dip inside a syllable (glyph only)
        repeat(6) { add(ShortArray(320) { 1400.toShort() }) }
        repeat(34) { add(ShortArray(320)) }                          // silence: endpoint boundary
        repeat(8) { add(ShortArray(320) { 200.toShort() }) }         // another short utterance
        repeat(34) { add(ShortArray(320)) }
    }.map { it.copyOf() }

    private class Run(val observations: List<String>, val progress: List<DictationLiveProgress?>, val probabilities: List<Float>)

    private fun runShipped(metric: BoundedOfflineUtterance.Detector?): Run {
        val observations = mutableListOf<String>()
        val progress = mutableListOf<DictationLiveProgress?>()
        val probabilities = mutableListOf<Float>()
        val recognizer = DictationRecognizerComposition.wkhushOnly(
            vadMetric = metric,
            onProgress = { progress.add(it) },
            onVadProbability = { probabilities.add(it) },
        )
        for (frame in script()) {
            observations.add(recognizer.acceptPcm16(frame.copyOf(), 320).toString().substringBefore("@"))
        }
        return Run(observations, progress.toList(), probabilities.toList())
    }

    @Test fun missingCorruptOrFailingSileroAndAllNegativeOrPositiveGiveIdenticalBoundariesAndCollection() {
        val absent = runShipped(null)
        val allNegative = runShipped(FakeSilero(voiced = false, score = 0.01f))
        val allPositive = runShipped(FakeSilero(voiced = true, score = 0.99f))
        val noFreshScore = runShipped(FakeSilero(voiced = true, score = null)) // corrupt/open-failing style: detector present, no score
        val failing = runShipped(FakeSilero(voiced = true, score = 0.5f, fail = true))

        for ((name, run) in listOf("all-negative" to allNegative, "all-positive" to allPositive,
            "no-fresh-score" to noFreshScore, "failing" to failing)) {
            assertEquals("$name boundaries differ from absent Silero", absent.observations, run.observations)
            assertEquals("$name live glyph/boundaries differ from absent Silero", absent.progress, run.progress)
        }
        // The glyph was actually produced (not an empty trivially-equal run).
        assertTrue(absent.progress.any { it != null && it.stage == DictationLiveProgress.Stage.COLLECTING && it.shorthand.isNotEmpty() })
        assertTrue(absent.progress.any { it != null && it.stage == DictationLiveProgress.Stage.UNCLASSIFIED && it.shorthand.isNotEmpty() })

        // Metric recorded only when Silero gives a fresh score; none/absent/failing stay null (no calls).
        assertTrue(absent.probabilities.isEmpty())
        assertTrue(noFreshScore.probabilities.isEmpty())
        assertTrue(failing.probabilities.isEmpty())
        assertTrue(allNegative.probabilities.isNotEmpty() && allNegative.probabilities.all { it == 0.01f })
        assertTrue(allPositive.probabilities.isNotEmpty() && allPositive.probabilities.all { it == 0.99f })
    }

    @Test fun rhythmBoundaryIgnoresSileroBooleanAndNeverLetsMetricFailureBlockFrames() {
        fun decisions(metric: BoundedOfflineUtterance.Detector?): List<Boolean> {
            val detector = RhythmAcousticDetector(metric)
            return script().map { detector.speech(it) }
        }
        val baseline = decisions(null)
        assertEquals(baseline, decisions(FakeSilero(voiced = false, score = 0.01f)))
        assertEquals(baseline, decisions(FakeSilero(voiced = true, score = 0.99f)))
        assertEquals(baseline, decisions(FakeSilero(voiced = true, score = 0.5f, fail = true)))
        assertTrue(baseline.any { it } && baseline.any { !it })
        // A failing optional metric is dropped after the first error; frames continue and probability is null.
        val rhythm = RhythmAcousticDetector(FakeSilero(voiced = true, score = 0.5f, fail = true))
        val voicedFrame = ShortArray(320) { 1400.toShort() }
        rhythm.speech(voicedFrame)
        assertNull(rhythm.probabilityUpdate)
        assertTrue(rhythm.speech(voicedFrame)) // physical boundary still works with no metric left
        assertNull(rhythm.probabilityUpdate)
        rhythm.reset()
        rhythm.close()
    }

    @Test fun lowSileroProbabilityStillShowsGlyphAndRecordsMetricOnly() {
        val unclassified = mutableListOf<DictationLiveProgress?>()
        val recorded = mutableListOf<Float>()
        val idle = DictationRecognizerComposition.wkhushOnly(
            vadMetric = FakeSilero(voiced = false, score = 0.02f),
            onProgress = { unclassified.add(it) },
            onVadProbability = { recorded.add(it) },
        )
        // Frames between the glyph silence floor (32) and the rhythm activity boundary (128): idle glyph only.
        repeat(15) { idle.acceptPcm16(ShortArray(320) { 64.toShort() }, 320) }
        assertTrue(unclassified.any { it != null && it.stage == DictationLiveProgress.Stage.UNCLASSIFIED && it.shorthand.isNotEmpty() })
        assertEquals(15, recorded.size)
        assertTrue(recorded.all { it == 0.02f })

        val stats = DictationLiveStats().also { it.start() }
        assertNull(stats.snapshot().vadProbability)
        stats.vadProbability(0.37f)
        assertEquals(0.37f, stats.snapshot().vadProbability!!, 0f)
        stats.vadProbability(2f)
        assertEquals(0.37f, stats.snapshot().vadProbability!!, 0f)
        fun report(active: Boolean) = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 0, 0, false), false, active, null,
            DictationBacklogMonitor.Level.KEEPING_UP, false, stats.snapshot(), emptyList(), 7, 0L)) { 1L }
        assertEquals(0.37f, report(true).getDouble("vad_probability").toFloat(), 0f)
        assertTrue("probability never outlives the session", report(false).isNull("vad_probability"))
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
        assertTrue(owner.contains("vadMetric = vadMetric"))
        assertTrue(owner.contains("wrapDetector ="))
        assertTrue(owner.contains("asyncFinals = false"))
        assertTrue(owner.contains("onVadProbability = DictationLiveStats.current::vadProbability"))
        // Silero open is optional: no `?: return@execute` that would stop token collection without it.
        val openAt = owner.indexOf("OfflineSileroDetector.open(root, vadModel, permitted)")
        assertTrue(openAt >= 0)
        assertFalse(owner.substring(openAt, minOf(owner.length, openAt + 160)).contains("?: return@execute"))
        assertTrue(owner.contains("catch (_: LinkageError) { null }"))
        for (gone in listOf("externalAsr", "opensWhisperFinal", "loadsExternalLiveText", "keepsWhisperReview",
            "OfflineWhisperSession.open", "DictationStreamEngine", "DictationWindowEngine", "WhisperReviewStore",
            "TrackFinalPool", "DeferredReviewCanary", "Rank15AdvisoryWorker", "trackProof")) {
            assertFalse("OwnerOfflineDictation must not wire $gone", owner.contains(gone))
        }

        // Shipped composition builds the physical-rhythm boundary itself; Silero is only an optional metric.
        val composition = File(main, "DictationRecognizerComposition.kt").readText()
        assertTrue(composition.contains("RhythmAcousticDetector(vadMetric)"))
        val rhythm = File(main, "RhythmAcousticDetector.kt").readText()
        assertTrue(rhythm.contains("current.speech(frame)"))
        assertTrue(rhythm.contains("ignored on purpose"))
        assertTrue(rhythm.contains("catch (_: RuntimeException)"))
        assertTrue(rhythm.contains("catch (_: LinkageError)"))

        // The native token tracker is fed every authorized frame independently of VAD/recognizer.
        val pump = File(main, "AsyncDictationPump.kt").readText()
        assertTrue(pump.contains("Silero and recognizer callbacks never gate the tracker."))
        assertTrue(pump.contains("tracker?.feed(pcm, count)"))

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
        assertTrue(auto.contains("launch {"))
        assertFalse("a failed optional VAD model preparation must not block start", auto.contains("if (!DictationCanaryModels.prepareInstalled"))
        assertFalse(auto.contains("FAILED_MODEL"))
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
        // 2027-01-02 shorthand-only screen: no switch/toggle, no speaker download row,
        // no queue/route/status phrases. Start/stop and microphone guidance stay.
        assertFalse(controls.contains("Switch("))
        assertFalse(controls.contains("DictationSpeakerDownloadRow"))
        assertFalse(controls.contains("prepareSpeaker"))
        assertFalse(controls.contains("DictationQueueStateLabel"))
        assertFalse(controls.contains("DictationCaptureRouteLabel"))
        assertFalse(controls.contains("약한 음향 단서"))
        assertTrue(controls.contains("DictationCaptureStopControl("))
        assertTrue(controls.contains("Manifest.permission.RECORD_AUDIO"))
        assertTrue(controls.contains("자동 속삭속기 켜기"))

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

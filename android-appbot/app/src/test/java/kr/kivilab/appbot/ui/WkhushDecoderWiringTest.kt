package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host wiring of the pure-token wkhush syllable decoder into the shipped `wkhush_only` dictation
 * path: a synthetic `.wkdec` package and a fake decoder engine produce Hangul live text and a
 * final (finals > 0) — with no external ASR anywhere. The real gallery reading / scoring is the
 * private core engine; this repository only installs, verifies, calls and reports.
 */
class WkhushDecoderWiringTest {
    private val codesGa = intArrayOf(7, 300, 12345, 2222)
    private val codesNa = intArrayOf(1, 2, 3)
    private val outcomes = mapOf(
        codesGa.toList() to WkhushDecoderEngine.SpanOutcome("가", exact = true, topTied = false),
        codesNa.toList() to WkhushDecoderEngine.SpanOutcome("나", exact = false, topTied = false),
    )

    private class FakeExtractor(private val spans: List<IntArray>) : WkhushUtteranceDecoder.SpanExtractor {
        var calls = 0
        override fun extractSpans(pcm: ShortArray, count: Int): List<IntArray> {
            calls++
            return if (count >= 512) spans else emptyList()
        }
    }

    private fun loadedDecoder(): Pair<WkhushDecoderEngine, WkhushUtteranceDecoder> {
        val root = Files.createTempDirectory("wkh-decoder-wiring").toFile().also { it.deleteOnExit() }
        val pkg = WkhushDecoderFixtures.wkdec(1, smokeTokens = intArrayOf(7, -32746, -32735), smokeExpect = "가")
        val store = WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory(outcomes))
        store.install(pkg, WkdecPackageReader.sha256Hex(pkg))
        val loaded = store.loadActive()
        return loaded.engine to WkhushUtteranceDecoder(loaded.engine, FakeExtractor(listOf(codesGa, codesNa)))
    }

    @Test fun packageDecodesToHangulSyllablesOnly() {
        val (_, decoder) = loadedDecoder()
        val pcm = ShortArray(16_000) { 1200 }
        assertEquals("가나", decoder.decodeUtterance(pcm, pcm.size))
        // A span the engine leaves blank contributes nothing (no invented syllable).
        val blank = WkhushUtteranceDecoder(
            WkhushDecoderFixtures.FakeEngine(outcomes), FakeExtractor(listOf(codesNa, intArrayOf(9, 9))))
        assertEquals("나", blank.decodeUtterance(pcm, pcm.size))
        // The UI channel refuses anything that is not Hangul syllables.
        try {
            WkhushDecoderContract.uiPayload("가 external_asr_text")
            throw AssertionError("expected ui_text_rejected")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("ui_text_rejected", e.code)
        }
    }

    @Test fun recognizerEmitsPureTokenFinalWhenDecoderIsLoadedAndDiscardWithoutOne() {
        fun run(decoder: WkhushUtteranceDecoder?): OfflineDictationPipeline.Observation {
            val recognizer = DictationRecognizerComposition.wkhushOnly(decoder = decoder)
            var last: OfflineDictationPipeline.Observation = OfflineDictationPipeline.Observation.None
            repeat(6) { last = recognizer.acceptPcm16(ShortArray(320) { 1400 }, 320) }
            repeat(34) { last = recognizer.acceptPcm16(ShortArray(320), 320) }
            recognizer.reset()
            return last
        }
        val (_, decoder) = loadedDecoder()
        val endpoint = run(decoder) as OfflineDictationPipeline.Observation.Endpoint
        assertEquals("가나", endpoint.text)
        assertEquals(OfflineDictationResults.Evidence.CONFIRMED_REVIEW, endpoint.evidence)
        // No package: exactly the previous shipped behaviour — an ended utterance is discarded.
        assertEquals(OfflineDictationPipeline.Observation.Discard, run(null))
    }

    private fun runPipeline(decoder: WkhushUtteranceDecoder?): Triple<List<String>, DictationLiveStats.Snapshot, List<String>> {
        val rows = mutableListOf<String>()
        val previews = mutableListOf<String>()
        val results = OfflineDictationResults(sink = { _, _, _, text, _ ->
            rows.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val stats = DictationLiveStats().also { it.start() }
        var speech = false
        val graph = OfflineDictationPipeline(
            results, lifecycle, lifecycle.start(true, true, true, true)!!,
            object : LocalPcmCapture.Source {
                override fun read(buffer: ShortArray): Int {
                    buffer.fill(if (speech) 1400.toShort() else 0.toShort())
                    return 320
                }
                override fun activeDeviceId(): Int? = 9
                override fun close() = Unit
            }, { true },
            DictationRecognizerComposition.wkhushOnly(decoder = decoder),
            asynchronousCapture = false,
            asyncFinals = false,
            onSubmitted = stats::submitted,
            onReason = stats::reason,
            onFusion = { error("fusion must never run on the shipped wkhush-only path") },
        )
        graph.use {
            speech = true
            // 150 voiced frames = 3.0 s: the pure-token preview is decoded at 2.8 s and shown live.
            repeat(150) {
                graph.advance()
                graph.currentPreview()?.let { view ->
                    val text = view.stable + view.tentative
                    if (text.isNotEmpty() && (previews.isEmpty() || previews.last() != text)) previews.add(text)
                }
            }
            speech = false
            repeat(40) { graph.advance() }
        }
        return Triple(rows, stats.snapshot(), previews)
    }

    @Test fun pureTokenDecoderDrivesLiveTextAndFinalsAndCountersStaySeparate() {
        val (_, decoder) = loadedDecoder()
        WkhushDecoderStatus.reset()
        try {
            val (rows, snapshot, previews) = runPipeline(decoder)
            assertEquals(listOf("가나"), rows)
            assertEquals(1L, snapshot.finals)
            assertEquals(0L, snapshot.finalsFromLive)
            assertTrue("live text from the wkhush decoder is shown before the sentence ends", previews.contains("가나"))
            assertTrue((rows + previews).all { s -> s.isNotEmpty() && s.all { it.code in 0xAC00..0xD7A3 } })
            val counters = WkhushDecoderStatus.json().getJSONObject("counters")
            // Only the final (archived) decode moves wkhush_decoded_syllables: 2 spans once.
            assertEquals(2L, counters.getLong("wkhush_decoded_syllables"))
            assertEquals(1L, counters.getLong("wkhush_exact_spans"))
            // The live preview re-read is counted apart, never folded into the sentence count.
            assertEquals(2L, counters.getLong("preview_decoded_syllables"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }

    @Test fun withoutAPackageThePipelineStaysExactlyAsBefore() {
        val (rows, snapshot, previews) = runPipeline(null)
        assertTrue(rows.isEmpty())
        assertEquals(0L, snapshot.finals)
        assertEquals(0L, snapshot.finalsFromLive)
        assertTrue(previews.isEmpty())
    }

    @Test fun dictationStatusReportsDecoderStatusHonestly() {
        WkhushDecoderStatus.reset()
        try {
            fun report() = DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 0, 0, false), false, true, null,
                DictationBacklogMonitor.Level.KEEPING_UP, false, DictationLiveStats().also { it.start() }.snapshot(),
                emptyList(), 7, 0L)) { 1L }

            val none = report().getJSONObject("decoder_status")
            assertEquals("wkhush-decoder-status/1", none.getString("schema"))
            assertEquals("not_started", none.getString("state"))
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(state = "no_package"))
            val noPackage = report().getJSONObject("decoder_status")
            assertEquals("no_package", noPackage.getString("state"))
            assertTrue(noPackage.isNull("package_version"))
            assertEquals(0, noPackage.getJSONObject("counters").getLong("wkhush_decoded_syllables"))
            assertEquals("wkhush_only", report().getString("asr_mode"))

            WkhushDecoderStatus.recordPreview(decoded = 5)
            WkhushDecoderStatus.recordFinal(decoded = 3, blank = 1, tied = 1, exact = 2)
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                state = "active", packageVersion = 4, labels = 687, refs = 10870, codec = "base15",
                orthoLambdaBp = 0, lengthLambdaBp = 12000))
            val active = report().getJSONObject("decoder_status")
            assertEquals("active", active.getString("state"))
            assertEquals(4, active.getInt("package_version"))
            assertEquals(687, active.getInt("labels"))
            assertEquals(10870, active.getInt("refs"))
            val counters = active.getJSONObject("counters")
            assertEquals(3L, counters.getLong("wkhush_decoded_syllables"))
            assertEquals(1L, counters.getLong("wkhush_blank_spans"))
            assertEquals(5L, counters.getLong("preview_decoded_syllables"))
            // Status is diagnostics only: no recognized text is added to the report.
            assertFalse(active.has("text"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }

    @Test fun sourceContractKeepsTheScoreOutOfPublicAndThePathExternalAsrFree() {
        val main = File("src/main/java/kr/kivilab/appbot/ui")
        val owner = File(main, "OwnerOfflineDictation.kt").readText()
        assertTrue(owner.contains("WkhushDecoderHost.boot(WkhushDecoderHost.root(app.noBackupFilesDir))"))
        assertTrue(owner.contains("decoder = utteranceDecoder"))
        assertTrue(owner.contains("asyncFinals = false"))
        assertTrue(owner.contains("run.activeUtteranceDecoder.getAndSet(null)?.close()"))
        assertTrue(owner.contains("run.activeDecoder.getAndSet(null)?.close()"))
        val composition = File(main, "DictationRecognizerComposition.kt").readText()
        assertTrue(composition.contains("decoder: WkhushUtteranceDecoder? = null"))
        assertTrue(composition.contains("decodeUtterance(pcm, count, final)"))
        assertTrue(composition.contains("RhythmAcousticDetector(vadMetric)"))
        // Host files carry no scoring / DTW / gallery-parsing implementation and no external ASR.
        for (name in listOf("WkhushUtteranceDecoder.kt", "WkhushDecoderEngine.kt", "WkdecPackage.kt",
            "WkhushDecoderStore.kt", "WkhushDecoderHost.kt", "WkhushDecoderContract.kt", "WkhushStrictJson.kt")) {
            val src = File(main, name).readText()
            for (banned in listOf("OfflineWhisperSession", "DictationStreamEngine", "DictationWindowEngine",
                "DictationFusion", "WhisperReviewStore", "DeferredReviewCanary", "SenseVoice", "Zipformer")) {
                assertFalse("$name must not wire $banned", src.contains(banned))
            }
            for (private in listOf("dtw24", "WK15GAL1", "Wk15Gal", "drop7Base15", "popcount", "Hamming",
                "orthoPenUnits", "orthoPenaltyHalf", "shortlistCap(", "DTW_POSITIONS")) {
                assertFalse("$name must not carry scoring/gallery code ($private)", src.contains(private))
            }
        }
    }
}

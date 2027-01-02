package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end host wiring of the pure-token wkhush syllable decoder into the shipped
 * `wkhush_only` dictation path: a golden synthetic `WK15GAL1` gallery inside a `.wkdec` package
 * produces Hangul live text and a final (finals > 0) — with no external ASR anywhere.
 */
class WkhushDecoderWiringTest {
    private val codesGa = intArrayOf(7, 300, 12345, 2222)
    private val codesNa = intArrayOf(1, 2, 3)
    private val galleryBytes = WkhushDecoderFixtures.gallery(listOf(
        WkhushDecoderFixtures.Ref("가", codesGa, 10),
        WkhushDecoderFixtures.Ref("나", codesNa, null),
    ))

    private class FakeExtractor(private val spans: List<IntArray>) : WkhushUtteranceDecoder.SpanExtractor {
        var calls = 0
        override fun extractSpans(pcm: ShortArray, count: Int): List<IntArray> {
            calls++
            return if (count >= 512) spans else emptyList()
        }
    }

    private fun loadedDecoder(): Pair<WkhushSpanDecoder, WkhushUtteranceDecoder> {
        val root = Files.createTempDirectory("wkh-decoder-wiring").toFile().also { it.deleteOnExit() }
        val smoke = WkhushSpanDecoder.tokensOfSpan(codesGa)
        val pkg = WkhushDecoderFixtures.wkdec(1, galleryBytes, smoke, "가", listOf("01010"))
        val store = WkhushDecoderStore(root)
        store.install(pkg, WkdecPackageReader.sha256Hex(pkg))
        val loaded = store.loadActive()
        val decoder = WkhushUtteranceDecoder(loaded.decoder, FakeExtractor(listOf(codesGa, codesNa)))
        return loaded.decoder to decoder
    }

    private fun refusal(code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals(code, e.code)
            return
        }
        throw AssertionError("expected refusal $code")
    }

    @Test fun packageDecodesToHangulSyllablesOnly() {
        val (engine, decoder) = loadedDecoder()
        val pcm = ShortArray(16_000) { 1200 }
        val text = decoder.decodeUtterance(pcm, pcm.size)
        assertEquals("가나", text)
        assertTrue(text.all { it.code in 0xAC00..0xD7A3 })
        // The plain engine path of the same gallery: exact + tied_blank produces only the label.
        assertEquals("가", engine.decodeSpan(codesGa, "01010").label)
        // A span that ties without ortho contributes nothing (no invented syllable).
        val shared = WkhushDecoderFixtures.gallery(listOf(
            WkhushDecoderFixtures.Ref("가", intArrayOf(11, 22)), WkhushDecoderFixtures.Ref("나", intArrayOf(11, 22))))
        val tieEngine = WkhushSpanDecoder(Wk15Gal1Codec.decode(shared))
        assertEquals("tied_blank", tieEngine.decodeSpan(intArrayOf(11, 22), null).status)
        // Text outside Hangul is refused by the UI channel.
        refusal("ui_text_rejected") { WkhushDecoderContract.uiPayload("가 external_asr_text") }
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

    @Test fun pureTokenDecoderDrivesLiveTextAndFinalsInThePipeline() {
        val (_, decoder) = loadedDecoder()
        WkhushDecoderStatus.reset()
        try {
            val (rows, snapshot, previews) = runPipeline(decoder)
            assertEquals(listOf("가나"), rows)
            assertEquals(1L, snapshot.finals)
            assertEquals(0L, snapshot.finalsFromLive)
            assertTrue("live text from the wkhush decoder is shown before the sentence ends", previews.contains("가나"))
            // Every published character is a Hangul syllable.
            assertTrue((rows + previews).all { s -> s.isNotEmpty() && s.all { it.code in 0xAC00..0xD7A3 } })
            // The decoder's span counters moved (preview decode + final decode, 2 syllables each).
            assertTrue(WkhushDecoderStatus.json().getJSONObject("counters").getLong("wkhush_decoded_syllables") >= 2)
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
            fun report(active: Boolean) = DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 0, 0, false), false, active, null,
                DictationBacklogMonitor.Level.KEEPING_UP, false, DictationLiveStats().also { it.start() }.snapshot(),
                emptyList(), 7, 0L)) { 1L }

            val none = report(true).getJSONObject("decoder_status")
            assertEquals("wkhush-decoder-status/1", none.getString("schema"))
            // Before any capture start the host has not run yet; a boot with no package publishes no_package.
            assertEquals("not_started", none.getString("state"))
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(state = "no_package"))
            val noPackage = report(true).getJSONObject("decoder_status")
            assertEquals("no_package", noPackage.getString("state"))
            assertTrue(noPackage.isNull("package_version"))
            assertEquals(0, noPackage.getJSONObject("counters").getLong("wkhush_decoded_syllables"))
            assertEquals("wkhush_only", report(true).getString("asr_mode"))

            WkhushDecoderStatus.recordSpan(decoded = 3, blank = 1, tied = 1, exact = 2)
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                state = "active", packageVersion = 4, labels = 687, refs = 10870, codec = "base15",
                orthoLambdaBp = 0, lengthLambdaBp = 12000))
            val active = report(true).getJSONObject("decoder_status")
            assertEquals("active", active.getString("state"))
            assertEquals(4, active.getInt("package_version"))
            assertEquals(687, active.getInt("labels"))
            assertEquals(10870, active.getInt("refs"))
            assertEquals(3L, active.getJSONObject("counters").getLong("wkhush_decoded_syllables"))
            assertEquals(1L, active.getJSONObject("counters").getLong("wkhush_blank_spans"))
            // Status is diagnostics only: no recognized text is added to the report.
            assertFalse(active.has("text"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }

    @Test fun sourceContractKeepsTheShippedPathExternalAsrFree() {
        val main = File("src/main/java/kr/kivilab/appbot/ui")
        val owner = File(main, "OwnerOfflineDictation.kt").readText()
        assertTrue(owner.contains("WkhushDecoderHost.boot(WkhushDecoderHost.root(app.noBackupFilesDir))"))
        assertTrue(owner.contains("decoder = utteranceDecoder"))
        assertTrue(owner.contains("asyncFinals = false"))
        assertTrue(owner.contains("run.activeUtteranceDecoder.getAndSet(null)?.close()"))
        val composition = File(main, "DictationRecognizerComposition.kt").readText()
        assertTrue(composition.contains("decoder: WkhushUtteranceDecoder? = null"))
        assertTrue(composition.contains("decodeUtterance(pcm, count)"))
        assertTrue(composition.contains("RhythmAcousticDetector(vadMetric)"))
        // The decoder host never names or calls an external ASR / sentence LM / streaming engine.
        for (name in listOf("WkhushUtteranceDecoder.kt", "WkhushSpanDecoder.kt", "WkdecPackage.kt",
            "WkhushDecoderStore.kt", "WkhushDecoderHost.kt", "WkhushDecoderContract.kt", "Wk15Gal1Codec.kt")) {
            val src = File(main, name).readText()
            for (banned in listOf("OfflineWhisperSession", "DictationStreamEngine", "DictationWindowEngine",
                "DictationFusion", "DictationWindowNative", "DictationStreamNative", "WhisperReviewStore",
                "DeferredReviewCanary", "WhisperSoundCode", "whisper.cpp", "SenseVoice", "Zipformer")) {
                assertFalse("$name must not wire $banned", src.contains(banned))
            }
        }
    }

    @Test fun hostWithoutNativeLibraryStaysInertAndDoesNotCrash() {
        val root = Files.createTempDirectory("wkh-decoder-inert").toFile().also { it.deleteOnExit() }
        val smoke = WkhushSpanDecoder.tokensOfSpan(codesGa)
        val pkg = WkhushDecoderFixtures.wkdec(1, galleryBytes, smoke, "가", listOf("01010"))
        val store = WkhushDecoderStore(root)
        store.install(pkg, WkdecPackageReader.sha256Hex(pkg))
        WkhushDecoderStatus.reset()
        try {
            val host = WkhushDecoderHost.boot(root)
            val decoder = host.createUtteranceDecoder()
            assertNotNull(decoder)
            // The JVM has no native tracker library: extraction yields no span and no syllable.
            assertEquals("", decoder!!.decodeUtterance(ShortArray(16_000) { 1200 }, 16_000))
            decoder.close()
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}

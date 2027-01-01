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
 * Owner direction: accuracy is decided by the wkhush whisper-token (acoustic) engine alone, and no
 * external sentence / ASR / language model (whisper.cpp final, SenseVoice or streaming Zipformer
 * live text, #1781 fusion, any corrector) may intervene on the default path. Synthetic frames and
 * source text only; no microphone, model, database or file is opened.
 */
class DictationWkhushOnlyDefaultTest {
    private class FakeDetector : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0].toInt() != 0
        override fun reset() {}
    }

    @Test fun defaultPolicyIsWkhushOnlyWithoutExternalSentenceModels() {
        val mode = DictationAsrPolicy.mode(false)
        assertEquals(DictationAsrPolicy.Mode.WKHUSH_ONLY, mode)
        assertFalse(DictationAsrPolicy.opensWhisperFinal(mode))
        assertFalse(DictationAsrPolicy.loadsExternalLiveText(mode))
        assertFalse(DictationAsrPolicy.keepsWhisperReview(mode))
        assertFalse(DictationAsrPolicy.needsWhisperAsrModel(mode))
        assertTrue(DictationAsrPolicy.needsVadModel(mode)) // Silero VAD is not an ASR/LM
        assertEquals("wkhush_only", DictationAsrPolicy.wireName(mode))
        assertEquals(1L, DictationAsrPolicy.downloadMegabytes(false))

        // Only an explicit owner opt-in opens the external sentence models, as a separate text mode.
        val optIn = DictationAsrPolicy.mode(true)
        assertEquals(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN, optIn)
        assertTrue(DictationAsrPolicy.opensWhisperFinal(optIn))
        assertTrue(DictationAsrPolicy.loadsExternalLiveText(optIn))
        assertTrue(DictationAsrPolicy.keepsWhisperReview(optIn))
        assertTrue(DictationAsrPolicy.needsWhisperAsrModel(optIn))
        assertEquals("external_asr_opt_in", DictationAsrPolicy.wireName(optIn))
        assertEquals(191L, DictationAsrPolicy.downloadMegabytes(true))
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
            onFusion = { error("fusion must not run on the wkhush-only default path") },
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
            assertTrue("the default wkhush-only path archives no sentence text", rows.isEmpty())
            assertEquals(0, archived)
            assertEquals(0, clipCalls)
            assertNull("no ASR text preview exists on the default path", graph.currentPreview())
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

    @Test fun statusNamesTheDefaultModeAndKeepsWhisperCountersUnchanged() {
        val stats = DictationLiveStats().also { it.start() }
        fun report(mode: DictationAsrPolicy.Mode, loaded: Boolean = false, ready: Boolean = false) =
            DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 0, 200, ready), loaded, true, null,
                DictationBacklogMonitor.Level.KEEPING_UP, false, stats.snapshot(), emptyList(), 7, 0L,
                asrMode = mode)) { 1L }

        val wkhush = report(DictationAsrPolicy.Mode.WKHUSH_ONLY)
        assertEquals("wkhush_only", wkhush.getString("asr_mode"))
        assertEquals("external_asr_off", wkhush.getJSONObject("live_stream").getString("idle_reason"))
        val counters: JSONObject = wkhush.getJSONObject("counters")
        assertEquals(0L, counters.getLong("whisper_won"))
        assertEquals(0L, counters.getLong("sensevoice_won"))
        assertEquals(0L, counters.getLong("alt_preserved"))
        // The opt-in keeps its own unchanged reading of the live model.
        assertEquals("external_asr_opt_in", report(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN).getString("asr_mode"))
        assertEquals("model_absent", report(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN).getJSONObject("live_stream").getString("idle_reason"))
        assertEquals("waiting_for_speech",
            report(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN, loaded = true, ready = true).getJSONObject("live_stream").getString("idle_reason"))
    }

    /** The Android-coupled wiring is a source contract here (Compose/Context are not on the JVM). */
    @Test fun defaultWiringNeverOpensWhisperOrLiveEngines() {
        val main = File("src/main/java/kr/kivilab/appbot/ui")
        val owner = File(main, "OwnerOfflineDictation.kt").readText()
        assertTrue(owner.contains("DictationRecognizerComposition.wkhushOnly("))
        assertTrue(owner.contains("externalAsr: Boolean = false"))
        assertTrue(owner.contains("DictationAsrPolicy.opensWhisperFinal(asrMode)"))
        assertTrue(owner.contains("DictationAsrPolicy.loadsExternalLiveText(asrMode)"))
        assertTrue(owner.contains("DictationAsrPolicy.keepsWhisperReview(asrMode)"))
        assertTrue(owner.contains("asyncFinals = DictationAsrPolicy.opensWhisperFinal(asrMode)"))

        val models = File(main, "DictationCanaryModels.kt").readText()
        assertTrue(models.contains("val defaultRequired: List<OfflineWhisperSession.Model> get() = listOf(vad)"))
        assertTrue(models.contains("val externalAsrRequired: List<OfflineWhisperSession.Model> get() = listOf(asr, vad)"))
        // Policy size constants mirror the pinned model sizes asserted by DictationModelDownloadTest.
        assertTrue(models.contains("190_085_487") && DictationAsrPolicy.WHISPER_ASR_MODEL_BYTES == 190_085_487L)
        assertTrue(models.contains("885_098") && DictationAsrPolicy.VAD_MODEL_BYTES == 885_098L)

        val download = File(main, "DictationModelDownload.kt").readText()
        val prepare = download.substringAfter("suspend fun prepare(context: Context)").substringBefore("suspend fun liveFiles")
        assertTrue(prepare.contains("prepareRequired(context, DictationCanaryModels.defaultRequired)"))
        assertTrue(download.contains("prepareRequired(context, DictationCanaryModels.externalAsrRequired)"))
        assertFalse("the default model preparation must not mention the streaming engines", prepare.contains("stream"))

        val auto = File(main, "DictationAutoStartup.kt").readText()
        assertTrue(auto.contains("DictationCanaryModels.prepareInstalled(owner.applicationContext, externalAsrEnabled(owner))"))
        assertTrue(auto.contains("getBoolean(EXTERNAL_ASR, false)"))

        // The status mode is fixed for a capture session (no mid-session split brain) and reports no live model by default.
        val server = File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        assertTrue(server.contains("private fun dictationExternalAsrNow()"))
        assertTrue(server.contains("if (dictationToken != null) dictationExternalAsr else DictationAutoStartup.externalAsrEnabled"))
        assertTrue(server.contains("asrMode.externalSentenceModels && (window || DictationStreamEngine.current() != null)"))
        assertTrue(server.contains("else DictationLiveReport.Model(null, 0L, 0L, false, DictationLiveReport.MODEL_ID)"))
        // The emulator proof covers both the shipped default and the explicit opt-in text path.
        val proof = File("../scripts/dictation-status/proof.sh").readText()
        assertTrue(proof.contains("wkhush_only.py --out"))
        assertTrue(proof.contains("<boolean name=\"start_on_open\" value=\"true\" /><boolean name=\"external_asr_opt_in\" value=\"true\" />"))
    }
}

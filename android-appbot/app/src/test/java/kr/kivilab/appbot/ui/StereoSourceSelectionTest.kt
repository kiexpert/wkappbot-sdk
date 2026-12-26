package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.StereoCaptureContract.ChannelEvidence
import kr.kivilab.appbot.ui.StereoCaptureContract.Failure
import kr.kivilab.appbot.ui.StereoCaptureContract.RawSourceSupport
import org.junit.Assert.*
import org.junit.Test

/** The real request order, driven by fake sources. Sources are matched by enum name. */
class StereoSourceSelectionTest {
    /** A fake input. [reject] null means the metadata gate passed; [copied] makes channel 1 a copy of 0. */
    private data class Fake(val reject: Failure?, val copied: Boolean = false)

    private class Device(
        private val raw: RawSourceSupport,
        private val fakes: Map<String, Fake>,
        private val builtIn: String? = null,
        private val allowed: () -> Boolean = { true },
    ) : StereoSourceSelection.Sources<Fake, String> {
        val asked = mutableListOf<String>()
        override fun authorized() = allowed()
        override fun rawSupport() = raw
        override fun preferred() = builtIn
        override fun samePreferred(first: String, second: String) = first == second
        override fun attempt(source: StereoSourceSelection.Source, preferred: String?):
            StereoSourceSelection.Attempt<Fake> {
            asked += source.name
            val fake = fakes[source.name] ?: Fake(Failure.ROUTED_DEVICE_NULL)
            return StereoSourceSelection.Attempt(fake.takeIf { it.reject == null }, fake.reject ?: Failure.OPEN_BUILD)
        }
    }

    /** Frames captured from the chosen fake, judged by the production channel check. */
    private fun measured(fake: Fake): ChannelEvidence.State {
        val evidence = ChannelEvidence()
        repeat(8) { window ->
            val pcm = ShortArray(StereoCaptureContract.FRAME * 2)
            for (i in 0 until StereoCaptureContract.FRAME) {
                val left = (((i * 37 + window) % 101) * 200 - 10_000).toShort()
                pcm[2 * i] = left
                pcm[2 * i + 1] = if (fake.copied) left else (((i * 53 + window) % 89) * 200 - 8_800).toShort()
            }
            evidence.observe(pcm, pcm.size)
        }
        return evidence.state
    }

    @Test fun workingUnprocessedSourceIsChosenAndNothingAfterItIsAsked() {
        val device = Device(RawSourceSupport.SUPPORTED, mapOf(
            "MIC" to Fake(Failure.MAPPING), "UNPROCESSED" to Fake(null)))
        val result = StereoSourceSelection.select(device)
        assertEquals(listOf("MIC", "UNPROCESSED"), device.asked)
        assertEquals(ChannelEvidence.State.DISTINCT, measured(requireNotNull(result.selected)))
    }

    @Test fun unsupportedUnprocessedFallsToVoiceRecognitionWithMeasuredIndependentFrames() {
        val device = Device(RawSourceSupport.UNSUPPORTED, mapOf("VOICE_RECOGNITION" to Fake(null)), "built-in")
        val result = StereoSourceSelection.select(device)
        assertEquals(listOf("MIC", "PREFERRED_MIC", "VOICE_RECOGNITION"), device.asked)
        assertEquals(ChannelEvidence.State.DISTINCT, measured(requireNotNull(result.selected)))
    }

    @Test fun nonIndependentUnprocessedMappingAlsoTriesVoiceRecognition() {
        val device = Device(RawSourceSupport.SUPPORTED, mapOf("MIC" to Fake(Failure.MAPPING),
            "UNPROCESSED" to Fake(Failure.MAPPING), "VOICE_RECOGNITION" to Fake(null)))
        assertNotNull(StereoSourceSelection.select(device).selected)
        assertEquals(listOf("MIC", "UNPROCESSED", "VOICE_RECOGNITION"), device.asked)
    }

    @Test fun bothNonIndependentFallBackWithTheLastReason() {
        val device = Device(RawSourceSupport.SUPPORTED, mapOf("MIC" to Fake(Failure.MAPPING),
            "UNPROCESSED" to Fake(Failure.MAPPING), "VOICE_RECOGNITION" to Fake(Failure.MAPPING)))
        val result = StereoSourceSelection.select(device)
        assertNull(result.selected)
        assertEquals(Failure.MAPPING, result.failure)
        assertEquals("VOICE_RECOGNITION", device.asked.last())
    }

    @Test fun copiedFramesAreNotAcceptedAsStereo() {
        val device = Device(RawSourceSupport.UNSUPPORTED, mapOf("MIC" to Fake(Failure.MAPPING),
            "VOICE_RECOGNITION" to Fake(null, copied = true)))
        val chosen = requireNotNull(StereoSourceSelection.select(device).selected)
        assertEquals(ChannelEvidence.State.DUPLICATE, measured(chosen))
    }

    @Test fun hardStopsNeverReachVoiceRecognition() {
        for (reason in listOf(Failure.OPEN_SECURITY, Failure.SILENCED, Failure.REVOKED,
            Failure.ROUTE_DEVICE_CONFLICT, Failure.ROUTE_CONFIGURATION_CHANGED)) {
            val device = Device(RawSourceSupport.UNSUPPORTED, mapOf("MIC" to Fake(reason)), "built-in")
            assertEquals(reason, StereoSourceSelection.select(device).failure)
            assertEquals(listOf("MIC"), device.asked)
        }
    }

    @Test fun revokedPermissionStopsBeforeTheNextSource() {
        var allowed = true
        lateinit var device: Device
        device = Device(RawSourceSupport.UNSUPPORTED, emptyMap(), allowed = { allowed.also {
            if (device.asked.isNotEmpty()) allowed = false } })
        StereoSourceSelection.select(device)
        assertEquals(listOf("MIC"), device.asked)
    }

    @Test fun statusNamesEverySourceTriedAndTheExactReason() {
        val tried = StereoSourceSelection.select(Device(RawSourceSupport.UNSUPPORTED,
            mapOf("VOICE_RECOGNITION" to Fake(Failure.MAPPING)))).tried
        assertEquals(listOf("mic=routed_device_null", "unprocessed=unsupported", "voice_recognition=mapping"),
            tried.map { "${it.source.wire}=${it.outcome}" })
        val status = DictationStatus.result(DictationStatus.Route.ALL, true, DictationForegroundGate.Phase.ACTIVE,
            { "ready" }, { WhisperReviewStore.Mode.ACTIVE }, { null }, stereoSources = { tried })
        val row = status.getJSONArray("stereo_source_attempts").getJSONObject(2)
        assertEquals("voice_recognition", row.getString("source"))
        assertEquals("mapping", row.getString("outcome"))
        assertTrue(StereoSourceSelection.displayKorean(tried).contains("음성 인식용: mapping"))
    }

    @Test fun framesSettleOnlyThePassedSource() {
        val tried = StereoSourceSelection.select(Device(RawSourceSupport.UNKNOWN,
            mapOf("VOICE_RECOGNITION" to Fake(null)))).tried
        assertEquals(listOf("routed_device_null", "support_unknown", "checking_channels"), tried.map { it.outcome })
        assertEquals(listOf("routed_device_null", "support_unknown", "duplicate_channels"),
            StereoSourceSelection.settle(tried, "duplicate_channels").map { it.outcome })
    }

    private val passed = listOf(StereoSourceSelection.Tried(StereoSourceSelection.Source.MIC, "duplicate_channels"))

    @Test fun duplicateDuringCaptureTriesVoiceRecognitionOnce() {
        var asked = 0
        val voice = { asked++; StereoSourceSelection.Attempt<String>("voice", Failure.OPEN_BUILD) }
        val result = StereoSourceSelection.afterDuplicate(Failure.DUPLICATE_CHANNELS, passed, { true }, voice)
        assertEquals("voice", result.selected)
        assertEquals("voice_recognition=checking_channels", result.tried.last().let { "${it.source.wire}=${it.outcome}" })
        val again = StereoSourceSelection.afterDuplicate(Failure.DUPLICATE_CHANNELS,
            StereoSourceSelection.settle(result.tried, "duplicate_channels"), { true }, voice)
        assertNull(again.selected)
        assertEquals(1, asked)
    }

    @Test fun rejectedRetryKeepsItsReason() {
        val result = StereoSourceSelection.afterDuplicate(Failure.DUPLICATE_CHANNELS, passed, { true }) {
            StereoSourceSelection.Attempt<String>(null, Failure.MAPPING) }
        assertNull(result.selected)
        assertEquals(Failure.MAPPING, result.failure)
        assertEquals("mapping", result.tried.last().outcome)
    }

    @Test fun otherFailuresAndRevokedPermissionNeverReopen() {
        var asked = 0
        val voice = { asked++; StereoSourceSelection.Attempt<String>("voice", Failure.OPEN_BUILD) }
        StereoSourceSelection.afterDuplicate(Failure.SILENCED, passed, { true }, voice)
        StereoSourceSelection.afterDuplicate(Failure.DUPLICATE_CHANNELS, passed, { false }, voice)
        assertEquals(0, asked)
    }
}

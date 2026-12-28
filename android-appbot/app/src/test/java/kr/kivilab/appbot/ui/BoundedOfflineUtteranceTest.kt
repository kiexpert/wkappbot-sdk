package kr.kivilab.appbot.ui
import org.junit.Assert.*
import org.junit.Test

class BoundedOfflineUtteranceTest {
    private val silence = ShortArray(320)
    private val voice = ShortArray(320) { 1400 }
    private class Fixture : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
        override fun reset() = Unit
    }

    @Test fun minimumVoiceAndTrailingSilenceProduceOneReviewResult() {
        var calls = 0
        val r = BoundedOfflineUtterance(Fixture()) { data, count ->
            calls++
            assertEquals(10 * 320, count)
            assertTrue(data.drop(count).all { it == 0.toShort() })
            OfflineDictationPipeline.Observation.Endpoint("회의 API", OfflineDictationResults.Evidence.CONFIRMED_CAPTION)
        }
        repeat(5) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(voice, 320)) }
        repeat(31) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
        val result = r.acceptPcm16(silence, 320) as OfflineDictationPipeline.Observation.Endpoint
        assertEquals(OfflineDictationResults.Evidence.CONFIRMED_REVIEW, result.evidence)
        repeat(50) { r.acceptPcm16(silence, 320) }
        assertEquals(1, calls)
    }

    @Test fun measuredDetectorDelegatesExactlyAndPreservesEvidenceAndLifecycle() {
        var calls = 0
        var measured = 0
        var resets = 0
        var closed = 0
        val detector = object : BoundedOfflineUtterance.Detector {
            override val probabilityUpdate: Float? get() = .75f
            override fun speech(frame: ShortArray): Boolean {
                calls++
                return frame[0] != 0.toShort()
            }
            override fun reset() { resets++ }
            override fun close() { closed++ }
        }
        val wrapper = MeasuredVadDetector(detector) { work -> measured++; work() }
        val before = voice.copyOf()
        assertTrue(wrapper.speech(voice))
        assertFalse(wrapper.speech(silence))
        assertEquals(2, calls)
        assertEquals(calls, measured)
        assertEquals(.75f, checkNotNull(wrapper.probabilityUpdate), 0f)
        assertArrayEquals(before, voice)
        wrapper.reset()
        wrapper.close()
        assertEquals(1, resets)
        assertEquals(1, closed)
    }

    private class OpenLiveStream(private val word: String?) : LiveWordStream {
        override fun begin() = true
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?) =
            word?.let { OfflineDictationPipeline.Observation.Partial(it) }
        override val failed = false
        override fun reset() = Unit
    }

    private fun previewsWhile(stream: LiveWordStream): Pair<Int, List<String>> {
        var decodes = 0
        val r = BoundedOfflineUtterance(Fixture(), { _, _ -> error("no endpoint yet") }, null,
            livePreview = LiveWordPreviewCadence({ _, _ -> decodes++; "회의 API" }, { true }, { 0L }), liveStream = stream)
        val shown = (1..150).mapNotNull { (r.acceptPcm16(voice, 320) as? OfflineDictationPipeline.Observation.Partial)?.text }
        return decodes to shown.distinct()
    }

    @Test fun aStreamThatStaysSilentLeavesTheWhisperPreviewRunning() {
        val (decodes, shown) = previewsWhile(OpenLiveStream(null))
        assertTrue(decodes >= 1)
        assertEquals(listOf("회의 API"), shown)
    }

    @Test fun aStreamThatShowsWordsKeepsTheWhisperPreviewOff() {
        val (decodes, shown) = previewsWhile(OpenLiveStream("안녕"))
        assertEquals(0, decodes)
        assertEquals(listOf("안녕"), shown)
    }

    @Test fun resetCannotLeakAudioIntoNextUtterance() {
        val r = BoundedOfflineUtterance(Fixture()) { _, _ -> error("not a segment") }
        repeat(5) { r.acceptPcm16(voice, 320) }
        r.reset()
        repeat(35) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
    }

    private inner class MaskedRun(mask: NoiseTokenMask?) {
        var previews = 0
        var decodeCalls = 0
        var decoded: ShortArray? = null
        val recognizer = BoundedOfflineUtterance(Fixture(), { data, count ->
            decodeCalls++; decoded = data.copyOf(count)
            OfflineDictationPipeline.Observation.Discard
        }, null, livePreview = LiveWordPreviewCadence({ _, _ -> previews++; "회의 API" }, { true }, { 0L }), noiseMask = mask)
        fun run(): MaskedRun {
            repeat(150) { recognizer.acceptPcm16(voice, 320) }
            repeat(32) { recognizer.acceptPcm16(silence, 320) }
            return this
        }
    }

    @Test fun withoutANoiseMaskTheLivePreviewAndTheFinalAudioAreUnchanged() {
        val run = MaskedRun(null).run()
        assertEquals(1, run.previews)
        assertEquals(1, run.decodeCalls)
        assertNotNull(run.decoded)
    }

    @Test fun aNonSpeechNoiseTokenIsOptInAndSkipsOnlyThePreviewAttempt() {
        val baseline = MaskedRun(null).run()
        var asked = 0
        val masked = MaskedRun(NoiseTokenMask { _, _, _ -> asked++; NoiseToken.WIND }).run()
        assertTrue(asked >= 150)
        assertEquals(0, masked.previews)
        assertEquals(1, masked.decodeCalls)
        assertArrayEquals(baseline.decoded, masked.decoded)
    }

    @Test fun aSpeechNoiseTokenLetsThePreviewThrough() {
        val baseline = MaskedRun(null).run()
        val masked = MaskedRun(NoiseTokenMask { _, _, _ -> NoiseToken.SPEECH }).run()
        assertEquals(baseline.previews, masked.previews)
        assertEquals(1, masked.previews)
    }

    @Test fun weakResultStaysUnverified() {
        val r = BoundedOfflineUtterance(Fixture()) { _, _ ->
            OfflineDictationPipeline.Observation.Endpoint("미확인", OfflineDictationResults.Evidence.UNVERIFIED)
        }
        repeat(5) { r.acceptPcm16(voice, 320) }
        repeat(31) { r.acceptPcm16(silence, 320) }
        val result = r.acceptPcm16(silence, 320) as OfflineDictationPipeline.Observation.Endpoint
        assertEquals(OfflineDictationResults.Evidence.UNVERIFIED, result.evidence)
    }
}

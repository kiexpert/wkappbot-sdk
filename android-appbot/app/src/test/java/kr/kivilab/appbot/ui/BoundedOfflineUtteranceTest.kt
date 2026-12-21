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

    @Test fun resetCannotLeakAudioIntoNextUtterance() {
        val r = BoundedOfflineUtterance(Fixture()) { _, _ -> error("not a segment") }
        repeat(5) { r.acceptPcm16(voice, 320) }
        r.reset()
        repeat(35) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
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

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class LiveWordPreviewCadenceTest {
    private val pcm = ShortArray(320 * 900) { 42 }
    private val voice = ShortArray(320) { 1000 }
    private val silence = ShortArray(320)
    private class Detector : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
        override fun reset() = Unit
    }

    @Test fun realPartialUsesCurrentBorrowedPrefixAndNeverFinalizes() {
        val calls = mutableListOf<Int>()
        val preview = LiveWordPreviewCadence({ data, count ->
            assertSame(pcm, data)
            calls += count
            if (calls.size == 1) "회의" else "회의 시작"
        }, { true }, { 0 })
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 139, 139))
        assertEquals(OfflineDictationPipeline.Observation.Partial("회의"), preview.observe(pcm, 140, 140))
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 219, 219))
        assertEquals(OfflineDictationPipeline.Observation.Partial("회의 시작"), preview.observe(pcm, 220, 220))
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 300, 300))
        assertEquals(listOf(44800,70400,96000), calls)
    }

    @Test fun previewSkipsPressureAndRetriesAfterTimeoutWithoutStoppingFinal() {
        var allowed = false
        var attempts = 0
        val preview = LiveWordPreviewCadence({ _, _ -> attempts++; null }, { allowed }, { 0 })
        repeat(100) { assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 60 + it, 60 + it)) }
        assertEquals(0, attempts)
        allowed = true
        preview.observe(pcm, 160, 160)
        repeat(124) { preview.observe(pcm, 161 + it, 161 + it) }
        assertEquals(1, attempts)
        preview.observe(pcm, 285, 285)
        assertEquals(2, attempts)
        preview.reset()
        preview.observe(pcm, 140, 140)
        assertEquals(3, attempts)
    }

    @Test fun boundaryHintAdvancesOnlyARealDecode() {
        var calls = 0
        val preview = LiveWordPreviewCadence({ _, _ -> calls++; "확인" }, { true }, { 0 })
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 119, 119, true))
        assertEquals(OfflineDictationPipeline.Observation.Partial("확인"),
            preview.observe(pcm, 120, 30, true))
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 169, 60, true))
        assertSame(OfflineDictationPipeline.Observation.None, preview.observe(pcm, 170, 60, true))
        assertEquals(2, calls) // same decoded hypothesis, not fabricated words
    }

    @Test fun acousticWordGapRequestsRealPrefixBeforeRegularCadence() {
        var partialDecodes = 0
        var finals = 0
        val r = BoundedOfflineUtterance(Detector(), decode = { _, _ ->
            finals++
            OfflineDictationPipeline.Observation.Endpoint("정상 문장", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, probe = null, livePreview = LiveWordPreviewCadence({ _, count ->
            partialDecodes++
            assertEquals(120 * 320, count)
            "정상"
        }, { true }, { 0 }))
        repeat(112) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(voice, 320)) }
        repeat(7) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
        assertEquals(OfflineDictationPipeline.Observation.Partial("정상"), r.acceptPcm16(silence, 320))
        assertEquals(1, partialDecodes)
        assertEquals(0, finals)
        repeat(23) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
        assertTrue(r.acceptPcm16(silence, 320) is OfflineDictationPipeline.Observation.Endpoint)
        assertEquals(1, finals)
    }

    @Test fun vadContinuesOneFinalAfterTwoGenuinePartialUpdates() {
        val decoded = mutableListOf<Int>()
        val previews = mutableListOf<Int>()
        val r = BoundedOfflineUtterance(Detector(), decode = { data, count ->
            decoded += count
            assertTrue(data.drop(count).all { it == 0.toShort() })
            OfflineDictationPipeline.Observation.Endpoint("회의 시작입니다", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, probe = null, livePreview = LiveWordPreviewCadence({ data, count ->
            previews += count
            assertTrue(data.take(count).all { it == 1000.toShort() })
            if (previews.size == 1) "회의" else "회의 시작"
        }, { true }, { 0 }))
        val words = mutableListOf<String>()
        repeat(225) {
            val p = r.acceptPcm16(voice, 320)
            if (p is OfflineDictationPipeline.Observation.Partial) words += p.text
        }
        assertEquals(listOf("회의","회의 시작"), words)
        assertTrue(decoded.isEmpty())
        repeat(31) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
        val final = r.acceptPcm16(silence, 320)
        assertEquals(OfflineDictationPipeline.Observation.Endpoint("회의 시작입니다", OfflineDictationResults.Evidence.CONFIRMED_REVIEW), final)
        assertEquals(listOf(230 * 320), decoded)
        repeat(100) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(silence, 320)) }
        assertEquals(2, previews.size)
        repeat(140) { r.acceptPcm16(voice, 320) }
        assertEquals(3, previews.size)
        r.reset()
        repeat(35) { r.acceptPcm16(silence, 320) }
        assertEquals(1, decoded.size)
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class WordBeatBoundaryDetectorTest {
    private val voice = ShortArray(320) { 1600 }
    private val soft = ShortArray(320) { 200 }
    private val silence = ShortArray(320)

    @Test fun silenceAndShortNoiseNeverCreateAWordCue() {
        val d = WordBeatBoundaryDetector()
        repeat(50) { assertFalse(d.observe(silence, false)) }
        repeat(7) { assertFalse(d.observe(voice, true)) }
        repeat(50) { assertFalse(d.observe(silence, false)) }
        assertNull(d.estimatedSyllableFrames)
    }

    @Test fun longGapProducesOneCueBeforeEndpointAndResetClearsIt() {
        val d = WordBeatBoundaryDetector()
        repeat(10) { assertFalse(d.observe(voice, true)) }
        repeat(7) { assertFalse(d.observe(silence, false)) }
        assertTrue(d.observe(silence, false))
        repeat(50) { assertFalse(d.observe(silence, false)) }
        d.reset()
        assertNull(d.estimatedSyllableFrames)
        repeat(50) { assertFalse(d.observe(silence, false)) }
        repeat(10) { assertFalse(d.observe(voice, true)) }
        repeat(7) { assertFalse(d.observe(silence, false)) }
        assertTrue(d.observe(silence, false))
    }

    @Test fun rhythmChangesGapLengthWithoutDeclaringSyllableText() {
        val d = WordBeatBoundaryDetector()
        // Pulse onset at frame 1 then 7: an observed 120 ms interval.
        repeat(4) { assertFalse(d.observe(voice, true)) }
        repeat(2) { assertFalse(d.observe(silence, false)) }
        repeat(6) { assertFalse(d.observe(voice, true)) }
        assertEquals(6, d.estimatedSyllableFrames)
        repeat(4) { assertFalse(d.observe(silence, false)) }
        assertTrue(d.observe(silence, false))
    }

    @Test fun relativeEnergyValleyCanCueEvenDuringVadHangover() {
        val d = WordBeatBoundaryDetector()
        repeat(10) { assertFalse(d.observe(voice, true)) }
        repeat(7) { assertFalse(d.observe(soft, true)) }
        assertTrue(d.observe(soft, true))
        repeat(7) { assertFalse(d.observe(soft, true)) }
        // Even the minimum short value must not overflow the envelope.
        assertFalse(d.observe(ShortArray(320) { Short.MIN_VALUE }, true))
    }

    @Test fun stableQuietSpeechUsesRelativeEnergyNotAbsoluteThreshold() {
        val d = WordBeatBoundaryDetector()
        repeat(20) { assertFalse(d.observe(soft, true)) }
        repeat(7) { assertFalse(d.observe(silence, false)) }
        assertTrue(d.observe(silence, false))
    }
}

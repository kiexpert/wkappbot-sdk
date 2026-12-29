package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class CaptureIngressWeakInputTest {
    private fun frame(amplitude: Int) = ShortArray(320) { if (it % 2 == 0) amplitude.toShort() else (-amplitude).toShort() }
    private fun block(observation: WeakInputObservation, amplitude: Int): Boolean {
        repeat(4) { assertNull(observation.offer(frame(amplitude))) }
        return checkNotNull(observation.offer(frame(amplitude)))
    }

    @Test fun silenceAndStationaryWeakInputSettle() {
        val o = WeakInputObservation()
        repeat(20) { assertFalse(block(o, 0)) }
        assertTrue(block(o, 12))
        repeat(10) { block(o, 12) }
        repeat(20) { assertFalse(block(o, 12)) }
        o.clear()
        assertTrue(block(o, 12))
    }

    @Test fun weakRiseIsOnlyAnUnclassifiedRawCue() {
        val seen = mutableListOf<DictationLiveProgress?>()
        val capture = CaptureIngressAcoustic { seen += it }
        repeat(5) { capture.offer(frame(0)) }
        repeat(5) { capture.offer(frame(12)) }
        val marker = checkNotNull(seen.last())
        assertTrue(marker.weakInputObserved)
        assertEquals(DictationLiveProgress.Stage.UNCLASSIFIED, marker.stage)
        assertEquals("", marker.shorthand)
        assertNull(DictationChatPresentation.displayAcoustic(marker))
        assertEquals("(약한 입력 신호)…", DictationChatPresentation.pending(marker).tentative)
        capture.clear()
        seen.clear()
        repeat(5) { capture.offer(frame(0)) }
        assertNull(seen.last())
    }

    @Test fun strongFirstFrameAndCompleteGlyphUnchanged() {
        val seen = mutableListOf<DictationLiveProgress?>()
        val capture = CaptureIngressAcoustic { seen += it }
        capture.offer(frame(100))
        assertEquals("⠁", seen.single()?.shorthand)
        assertFalse(checkNotNull(seen.single()).weakInputObserved)
        repeat(4) { capture.offer(frame(100)) }
        assertEquals("⠁", seen.last()?.shorthand)
        assertFalse(checkNotNull(seen.last()).weakInputObserved)
    }

    @Test fun pulsedNoiseIsRawEnergyNotSpeech() {
        val o = WeakInputObservation()
        repeat(10) { assertFalse(block(o, 4)) }
        assertTrue(block(o, 12))
        assertFalse(block(o, 4))
        assertFalse(block(o, 200))
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationStereoTrial.Mode

/** Owner direction 2027-01-02: the Guide line is the microphone phase only (plus
 * preparation or a real failure). Route names, queue states and weak-signal counters
 * are not drawn on the shorthand-only dictation screen. */
class DictationGuidePresentationTest {
    @Test fun activeLineIsOnlyTheMicrophonePhase() {
        val line = DictationGuidePresentation.summary(Phase.ACTIVE, Mode.MONO)
        assertEquals("마이크 활성", line.text)
        assertEquals("마이크 활성", line.detail)
        assertFalse(line.error)
    }

    @Test fun routeNamesAndQueueStatesNeverReachTheScreenLine() {
        for (mode in Mode.entries) {
            val active = DictationGuidePresentation.summary(Phase.ACTIVE, mode)
            assertFalse(mode.name, active.text.contains("모노"))
            assertFalse(mode.name, active.text.contains("스테레오"))
            assertFalse(mode.name, active.text.contains("정상"))
            assertFalse(mode.name, active.text.contains("처리 중"))
            assertFalse(mode.name, active.text.contains("인식0번"))
            assertFalse(mode.name, active.text.contains("\n"))
            if (mode != Mode.INPUT_SECURITY_DENIED && mode != Mode.MONO_OPEN_FAILED) {
                assertEquals(mode.name, "마이크 활성", active.text)
                assertFalse(mode.name, active.error)
            }
        }
    }

    @Test fun offAndPreparingKeepOnlyThePhaseAndPreparationLabel() {
        assertEquals("마이크 비활성", DictationGuidePresentation.summary(Phase.OFF, Mode.MONO).text)
        val preparing = DictationGuidePresentation.summary(Phase.OFF, null, "모델 준비 중")
        assertEquals("마이크 비활성 · 모델 준비 중", preparing.text)
        assertFalse(preparing.error)
        val connection = DictationGuidePresentation.summary(Phase.OFF, Mode.MONO, "연결 준비 중")
        assertEquals("마이크 비활성 · 연결 준비 중", connection.text)
    }

    @Test fun startingAndStoppingAreTheOnlyPhaseWords() {
        assertEquals("마이크·모델 준비 중", DictationGuidePresentation.summary(Phase.STARTING, null).text)
        assertEquals("속삭속기 중지 중", DictationGuidePresentation.summary(Phase.STOPPING, null).text)
    }

    @Test fun deniedAndFailedCaptureNeverClaimAnActiveMicrophone() {
        for (mode in listOf(Mode.INPUT_SECURITY_DENIED, Mode.MONO_OPEN_FAILED)) {
            val line = DictationGuidePresentation.summary(Phase.ACTIVE, mode)
            assertEquals("마이크 중단", line.text)
            assertTrue(line.error)
            assertFalse(line.text.contains("마이크 활성"))
        }
    }

    @Test fun terminalFailureStaysVisibleAsGuidance() {
        val denied = DictationGuidePresentation.summary(Phase.OFF, Mode.INPUT_SECURITY_DENIED)
        assertEquals("마이크 비활성 · 직전 실패: 입력 접근 거부", denied.text)
        assertTrue(denied.error)
        val open = DictationGuidePresentation.summary(Phase.OFF, Mode.MONO_OPEN_FAILED)
        assertEquals("마이크 비활성 · 직전 실패: 모노 열기 실패", open.text)
        assertTrue(open.error)
        // A healthy route never leaves a stale failure or route name after stop.
        val off = DictationGuidePresentation.summary(Phase.OFF, Mode.VERIFIED_STEREO)
        assertEquals("마이크 비활성", off.text)
        assertFalse(off.error)
    }
}

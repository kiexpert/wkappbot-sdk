package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationBacklogMonitor.Level
import kr.kivilab.appbot.ui.DictationStereoTrial.Mode

class DictationGuidePresentationTest {
    @Test fun activeMonoFallbackShowsReasonAndQuietQueueInSingleLine() {
        val line = DictationGuidePresentation.summary(Phase.ACTIVE, Level.BEHIND, Mode.FALLBACK_ROUTED_DEVICE_NULL)
        assertEquals("마이크 활성 · 모노(경로 없음) · 처리 중", line.text)
        assertFalse(line.error)
        assertTrue(line.detail.contains("모델 준비됨"))
        assertTrue(line.detail.contains("스테레오 연결 경로 정보 없음 · 모노 복귀"))
        assertTrue(line.detail.contains("순차 처리 중"))
        assertFalse(line.text.contains("\n"))
    }
    @Test fun stereoIsCaptureEvidenceAndChannelZeroRecognitionOnly() {
        val line = DictationGuidePresentation.summary(Phase.ACTIVE, Level.KEEPING_UP, Mode.VERIFIED_STEREO)
        assertEquals("마이크 활성 · 스테레오·인식0번 · 정상", line.text)
        assertTrue(line.detail.contains("스테레오 캡처 확인 · 인식은 채널 0"))
        val pending = DictationGuidePresentation.summary(Phase.ACTIVE, Level.KEEPING_UP, Mode.CHECKING_CHANNELS)
        assertTrue(pending.text.contains("채널 확인 중")); assertFalse(pending.text.contains("스테레오"))
    }
    @Test fun allFixedRouteModesRemainHonestAndHaveFullDetail() {
        for (mode in Mode.entries) {
            val line = DictationGuidePresentation.summary(Phase.ACTIVE, Level.KEEPING_UP, mode)
            assertTrue(mode.name, line.detail.contains(mode.displayKorean()))
            assertFalse(mode.name, line.text.contains("\n"))
            if (mode.name.startsWith("FALLBACK_")) assertTrue(mode.name, line.text.contains("모노("))
            if (mode.name.startsWith("TRYING")) assertTrue(mode.name, line.text.contains("확인 중"))
        }
    }
    @Test fun lossRemainsVisibleEvenAfterStopAndNoStaleRouteOrPressure() {
        val off = DictationGuidePresentation.summary(Phase.OFF, Level.LOST, Mode.VERIFIED_STEREO)
        assertEquals("마이크 비활성 · 입력 누락", off.text)
        assertTrue(off.error); assertFalse(off.detail.contains("스테레오"))
        val quiet = DictationGuidePresentation.summary(Phase.OFF, Level.BEHIND, Mode.MONO)
        assertEquals("마이크 비활성", quiet.text); assertFalse(quiet.error)
    }
    @Test fun deniedAndFailedCaptureNeverClaimActiveMicrophone() {
        for (mode in listOf(Mode.MONO_OPEN_FAILED, Mode.INPUT_SECURITY_DENIED)) {
            val line = DictationGuidePresentation.summary(Phase.ACTIVE, Level.KEEPING_UP, mode)
            assertTrue(line.error); assertFalse(line.text.contains("마이크 활성")); assertFalse(line.text.contains("정상"))
        }
    }
    @Test fun terminalFailureEvidenceIsVisibleWithoutClaimingActiveOrRetainingStaleRoute() {
        for (phase in listOf(Phase.OFF, Phase.STOPPING)) {
            for (mode in listOf(Mode.INPUT_SECURITY_DENIED, Mode.MONO_OPEN_FAILED)) {
                val line = DictationGuidePresentation.summary(phase, Level.LOST, mode)
                assertTrue(line.error); assertTrue(line.text.contains("직전 실패:"))
                assertTrue(line.detail.contains(mode.displayKorean())); assertTrue(line.text.contains("입력 누락"))
                assertFalse(line.text.contains("마이크 활성")); assertFalse(line.text.contains("정상"))
            }
            for (mode in listOf(null, Mode.VERIFIED_STEREO, Mode.MONO, Mode.FALLBACK_ROUTED_DEVICE_NULL)) {
                val line = DictationGuidePresentation.summary(phase, Level.BEHIND, mode)
                assertFalse(line.error); assertFalse(line.text.contains("스테레오")); assertFalse(line.text.contains("모노"))
                assertFalse(line.text.contains("직전 실패")); assertFalse(line.text.contains("처리 중"))
            }
        }
    }
    @Test fun pendingPreparationAndUnknownRouteStayTruthful() {
        val model = DictationGuidePresentation.summary(Phase.OFF, Level.KEEPING_UP, null, "모델 준비 중")
        assertEquals("마이크 비활성 · 모델 준비 중", model.text)
        val route = DictationGuidePresentation.summary(Phase.ACTIVE, Level.KEEPING_UP, null)
        assertEquals("마이크 활성 · 경로 미확정 · 정상", route.text)
        assertFalse(route.text.contains("모노")); assertFalse(route.text.contains("스테레오"))
    }
    @Test fun emptyArchivePlaceholderOnlyWhenNoVisibleLiveOrArchiveRows() {
        assertTrue(DictationGuidePresentation.showEmptyArchive(false, false))
        assertFalse(DictationGuidePresentation.showEmptyArchive(false, true))
        assertFalse(DictationGuidePresentation.showEmptyArchive(true, false))
        assertFalse(DictationGuidePresentation.showEmptyArchive(true, true))
    }
}

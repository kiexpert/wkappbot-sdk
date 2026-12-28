package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class StereoAlternatePolicyTest {
    @Test fun onlyNewSupportedRequestsCanFollowRetryableStartupRejections() {
        val retryable=setOf(StereoCaptureContract.Failure.UNAVAILABLE,StereoCaptureContract.Failure.CONFIGURATION_NULL,
            StereoCaptureContract.Failure.ROUTED_DEVICE_NULL,StereoCaptureContract.Failure.MICROPHONES_EMPTY,
            StereoCaptureContract.Failure.METADATA_IO,StereoCaptureContract.Failure.FORMAT,StereoCaptureContract.Failure.MAPPING,
            StereoCaptureContract.Failure.OPEN_MIN_BUFFER,StereoCaptureContract.Failure.OPEN_MIN_BUFFER_BAD_VALUE,
            StereoCaptureContract.Failure.OPEN_BUILD,StereoCaptureContract.Failure.OPEN_START)
        for(reason in StereoCaptureContract.Failure.entries) assertEquals(reason.name,reason in retryable,StereoCaptureContract.mayTryAlternate(reason))
    }
    @Test fun voiceRecognitionIsOneAlternativeOnlyWhenRawUnsupportedAndFailureRetryable() {
        for (reason in StereoCaptureContract.Failure.entries) {
            for (raw in StereoCaptureContract.RawSourceSupport.entries) {
                assertEquals(reason.name, raw != StereoCaptureContract.RawSourceSupport.SUPPORTED &&
                    StereoCaptureContract.mayTryAlternate(reason),
                    StereoCaptureContract.mayTryVoiceRecognition(raw, reason))
            }
            assertFalse(reason.name, StereoCaptureContract.mayTryVoiceRecognition(null, reason))
        }
    }
    @Test fun knownIncompatibleOrConflictingRouteDoesNotJustifyForcingPreferredInput() {
        for(reason in listOf(StereoCaptureContract.Failure.FORMAT,StereoCaptureContract.Failure.MAPPING,
            StereoCaptureContract.Failure.ROUTE_DEVICE_CONFLICT,StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED,
            StereoCaptureContract.Failure.PREFERRED_ROUTE_MISMATCH,StereoCaptureContract.Failure.PREFERRED_DEVICE_REJECTED,
            StereoCaptureContract.Failure.SILENCED,StereoCaptureContract.Failure.REVOKED,StereoCaptureContract.Failure.OPEN_SECURITY))
            assertFalse(reason.name,StereoCaptureContract.mayPreferBuiltIn(reason))
        assertTrue(StereoCaptureContract.mayPreferBuiltIn(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL))
    }
    @Test fun permissionFailureDoesNotClaimMonoFallbackAndTryingNotVerified() {
        val denied=DictationStereoTrial.fallbackFor(StereoCaptureContract.Failure.OPEN_SECURITY)
        assertEquals(DictationStereoTrial.Mode.INPUT_SECURITY_DENIED,denied)
        assertTrue(denied.displayKorean().contains("입력 종료"));assertFalse(denied.displayKorean().contains("모노 복귀"))
        for(mode in listOf(DictationStereoTrial.Mode.TRYING_UNPROCESSED,DictationStereoTrial.Mode.TRYING_PREFERRED_MIC,
            DictationStereoTrial.Mode.TRYING_PREFERRED_UNPROCESSED)) {
            assertTrue(mode.displayKorean().contains("확인 중"));assertFalse(mode.displayKorean().contains("캡처 확인"))
        }
    }
}

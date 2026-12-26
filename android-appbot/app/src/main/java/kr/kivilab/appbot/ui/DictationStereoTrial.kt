package kr.kivilab.appbot.ui

/** Read-only capture negotiation state. The existing owner-authorized microphone
 * session automatically checks verified stereo; there is no separate setting. */
internal object DictationStereoTrial {
    enum class Mode { MONO, TRYING, VERIFIED_STEREO, FALLBACK_MONO, FALLBACK_UNAVAILABLE, FALLBACK_CONFIGURATION_NULL, FALLBACK_ROUTED_DEVICE_NULL,
        FALLBACK_MICROPHONES_EMPTY, FALLBACK_METADATA_IO, FALLBACK_METADATA_RUNTIME, FALLBACK_ROUTE_SESSION_MISMATCH,
        FALLBACK_ROUTE_CONFIGURATION_CHANGED, FALLBACK_ROUTE_DEVICE_INVALID, FALLBACK_ROUTE_DEVICE_CONFLICT, FALLBACK_FORMAT, FALLBACK_MAPPING, FALLBACK_SILENCED, FALLBACK_CHANGED,
        CHECKING_CHANNELS, FALLBACK_DUPLICATE_CHANNELS, FALLBACK_OPEN_MIN_BUFFER, FALLBACK_OPEN_MIN_BUFFER_BAD_VALUE, FALLBACK_OPEN_BUILD,
        FALLBACK_OPEN_START, FALLBACK_READ_ERROR, FALLBACK_READ_COUNT, FALLBACK_READ_BAD_VALUE,
        FALLBACK_READ_INVALID_OPERATION, FALLBACK_READ_DEAD_OBJECT, MONO_OPEN_FAILED,
        TRYING_UNPROCESSED, TRYING_PREFERRED_MIC, TRYING_PREFERRED_UNPROCESSED, TRYING_VOICE_RECOGNITION,
        FALLBACK_PREFERRED_DEVICE_REJECTED, FALLBACK_PREFERRED_ROUTE_MISMATCH, INPUT_SECURITY_DENIED;

        /** Fixed categories only. VERIFIED_STEREO is capture evidence, not stereo ASR or physical location. */
        fun displayKorean(): String = when (this) {
            MONO -> "현재 입력: 모노"
            TRYING -> "현재 입력: 스테레오 요청 · 경로 확인 중"
            TRYING_UNPROCESSED -> "현재 입력: 무처리 스테레오 재요청 · 경로 확인 중"
            TRYING_PREFERRED_MIC -> "현재 입력: 내장 마이크 스테레오 재요청 · 경로 확인 중"
            TRYING_PREFERRED_UNPROCESSED -> "현재 입력: 내장 마이크 무처리 스테레오 재요청 · 경로 확인 중"
            TRYING_VOICE_RECOGNITION -> "현재 입력: 음성 인식용 스테레오 재요청 · 경로 확인 중"
            CHECKING_CHANNELS -> "현재 입력: DIRECT 경로 확인 · 두 채널 신호 확인 중 (인식은 채널 0)"
            VERIFIED_STEREO -> "현재 입력: DIRECT 스테레오 캡처 확인 · 인식은 채널 0"
            FALLBACK_MONO -> "현재 입력: 스테레오 확인 실패 · 모노 복귀"
            FALLBACK_UNAVAILABLE -> "현재 입력: 스테레오 경로 확인 불가 · 모노 복귀"
            FALLBACK_CONFIGURATION_NULL -> "현재 입력: 스테레오 구성 정보 없음 · 모노 복귀"
            FALLBACK_ROUTED_DEVICE_NULL -> "현재 입력: 스테레오 연결 경로 정보 없음 · 모노 복귀"
            FALLBACK_MICROPHONES_EMPTY -> "현재 입력: 스테레오 마이크 정보 없음 · 모노 복귀"
            FALLBACK_METADATA_IO -> "현재 입력: 스테레오 정보 읽기 오류 · 모노 복귀"
            FALLBACK_METADATA_RUNTIME -> "현재 입력: 스테레오 정보 확인 오류 · 모노 복귀"
            FALLBACK_ROUTE_SESSION_MISMATCH -> "현재 입력: 스테레오 세션 불일치 · 모노 복귀"
            FALLBACK_ROUTE_CONFIGURATION_CHANGED -> "현재 입력: 스테레오 구성 변경 · 모노 복귀"
            FALLBACK_ROUTE_DEVICE_INVALID -> "현재 입력: 스테레오 입력 경로 부적합 · 모노 복귀"
            FALLBACK_ROUTE_DEVICE_CONFLICT -> "현재 입력: 스테레오 경로 정보 불일치 · 모노 복귀"
            FALLBACK_FORMAT -> "현재 입력: 스테레오 형식 불일치 · 모노 복귀"
            FALLBACK_MAPPING -> "현재 입력: 독립 채널 매핑 확인 불가 · 모노 복귀"
            FALLBACK_SILENCED -> "현재 입력: 스테레오 입력 비활성 · 모노 복귀"
            FALLBACK_CHANGED -> "현재 입력: 스테레오 경로 변경/읽기 오류 · 모노 복귀"
            FALLBACK_DUPLICATE_CHANNELS -> "현재 입력: 스테레오 채널 신호 복제 확인 · 모노 복귀"
            FALLBACK_OPEN_MIN_BUFFER -> "현재 입력: 스테레오 최소 버퍼 조회 실패 · 모노 복귀"
            FALLBACK_OPEN_MIN_BUFFER_BAD_VALUE -> "현재 입력: 스테레오 최소 버퍼 ERROR_BAD_VALUE · 모노 복귀"
            FALLBACK_OPEN_BUILD -> "현재 입력: 스테레오 녹음기 초기화 실패 · 모노 복귀"
            FALLBACK_OPEN_START -> "현재 입력: 스테레오 입력 시작 실패 · 모노 복귀"
            FALLBACK_READ_ERROR -> "현재 입력: 스테레오 데이터 읽기 오류 · 모노 복귀"
            FALLBACK_READ_COUNT -> "현재 입력: 스테레오 채널 데이터 형식 오류 · 모노 복귀"
            FALLBACK_READ_BAD_VALUE -> "현재 입력: 스테레오 읽기 ERROR_BAD_VALUE · 모노 복귀"
            FALLBACK_READ_INVALID_OPERATION -> "현재 입력: 스테레오 읽기 ERROR_INVALID_OPERATION · 모노 복귀"
            FALLBACK_READ_DEAD_OBJECT -> "현재 입력: 스테레오 읽기 ERROR_DEAD_OBJECT · 모노 복귀"
            FALLBACK_PREFERRED_DEVICE_REJECTED -> "현재 입력: 내장 마이크 경로 요청 거부 · 모노 복귀"
            FALLBACK_PREFERRED_ROUTE_MISMATCH -> "현재 입력: 요청한 마이크와 실제 경로 불일치 · 모노 복귀"
            INPUT_SECURITY_DENIED -> "현재 입력: 시스템 마이크 접근 거부 · 입력 종료"
            MONO_OPEN_FAILED -> "현재 입력: 스테레오 실패 후 모노 입력도 열지 못함 · 입력 종료"
        }
    }

    // Only fixed categories leave the capture worker. This is the last startup
    // probe result, not a device identity or a speculative reason for an old run.
    fun fallbackFor(reason: StereoCaptureContract.Failure): Mode = when (reason) {
        StereoCaptureContract.Failure.UNAVAILABLE -> Mode.FALLBACK_UNAVAILABLE
        StereoCaptureContract.Failure.CONFIGURATION_NULL -> Mode.FALLBACK_CONFIGURATION_NULL
        StereoCaptureContract.Failure.ROUTED_DEVICE_NULL -> Mode.FALLBACK_ROUTED_DEVICE_NULL
        StereoCaptureContract.Failure.MICROPHONES_EMPTY -> Mode.FALLBACK_MICROPHONES_EMPTY
        StereoCaptureContract.Failure.METADATA_IO -> Mode.FALLBACK_METADATA_IO
        StereoCaptureContract.Failure.METADATA_RUNTIME -> Mode.FALLBACK_METADATA_RUNTIME
        StereoCaptureContract.Failure.FORMAT -> Mode.FALLBACK_FORMAT
        StereoCaptureContract.Failure.MAPPING -> Mode.FALLBACK_MAPPING
        StereoCaptureContract.Failure.SILENCED -> Mode.FALLBACK_SILENCED
        StereoCaptureContract.Failure.REVOKED -> Mode.FALLBACK_MONO
        StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH -> Mode.FALLBACK_ROUTE_SESSION_MISMATCH
        StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED -> Mode.FALLBACK_ROUTE_CONFIGURATION_CHANGED
        StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID -> Mode.FALLBACK_ROUTE_DEVICE_INVALID
        StereoCaptureContract.Failure.ROUTE_DEVICE_CONFLICT -> Mode.FALLBACK_ROUTE_DEVICE_CONFLICT
        StereoCaptureContract.Failure.OPEN_MIN_BUFFER -> Mode.FALLBACK_OPEN_MIN_BUFFER
        StereoCaptureContract.Failure.OPEN_MIN_BUFFER_BAD_VALUE -> Mode.FALLBACK_OPEN_MIN_BUFFER_BAD_VALUE
        StereoCaptureContract.Failure.OPEN_BUILD -> Mode.FALLBACK_OPEN_BUILD
        StereoCaptureContract.Failure.OPEN_START -> Mode.FALLBACK_OPEN_START
        StereoCaptureContract.Failure.READ_ERROR -> Mode.FALLBACK_READ_ERROR
        StereoCaptureContract.Failure.READ_COUNT -> Mode.FALLBACK_READ_COUNT
        StereoCaptureContract.Failure.DUPLICATE_CHANNELS -> Mode.FALLBACK_DUPLICATE_CHANNELS
        StereoCaptureContract.Failure.PREFERRED_DEVICE_REJECTED -> Mode.FALLBACK_PREFERRED_DEVICE_REJECTED
        StereoCaptureContract.Failure.PREFERRED_ROUTE_MISMATCH -> Mode.FALLBACK_PREFERRED_ROUTE_MISMATCH
        StereoCaptureContract.Failure.OPEN_SECURITY -> Mode.INPUT_SECURITY_DENIED
    }
}

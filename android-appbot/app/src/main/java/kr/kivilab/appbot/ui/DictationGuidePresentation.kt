package kr.kivilab.appbot.ui

/** One compact Guide status. Full route diagnostics remain available in records/settings. */
internal object DictationGuidePresentation {
    data class Line(val text: String, val detail: String, val error: Boolean)

    fun summary(phase: DictationForegroundGate.Phase, backlog: DictationBacklogMonitor.Level,
                mode: DictationStereoTrial.Mode?, preparation: String? = null): Line {
        val active = phase == DictationForegroundGate.Phase.ACTIVE
        val routeFailed = mode == DictationStereoTrial.Mode.INPUT_SECURITY_DENIED ||
            mode == DictationStereoTrial.Mode.MONO_OPEN_FAILED
        // Only use evidence supplied in this authorized snapshot; never retain a route after stop.
        val captureInProgress = active || phase == DictationForegroundGate.Phase.STARTING
        val phaseText = when (phase) {
            DictationForegroundGate.Phase.OFF -> preparation?.let { "마이크 비활성 · $it" } ?: "마이크 비활성"
            DictationForegroundGate.Phase.STARTING -> "마이크·모델 준비 중"
            DictationForegroundGate.Phase.ACTIVE -> if (routeFailed) "마이크 중단" else "마이크 활성"
            DictationForegroundGate.Phase.STOPPING -> "받아쓰기 중지 중"
        }
        val route = when {
            captureInProgress -> mode?.let(::compactRoute) ?: if (active) "경로 미확정" else null
            routeFailed -> "직전 실패: " + compactRoute(requireNotNull(mode))
            else -> null
        }
        val queue = when (backlog) {
            DictationBacklogMonitor.Level.LOST -> "입력 누락"
            DictationBacklogMonitor.Level.BEHIND -> if (active && !routeFailed) "처리 중" else null
            DictationBacklogMonitor.Level.KEEPING_UP -> if (active && !routeFailed) "정상" else null
        }
        val detailedPhase = if (active && !routeFailed) "마이크 활성 · 모델 준비됨" else phaseText
        val detailedRoute = if (route != null) {
            if (!captureInProgress && routeFailed) "직전 시도: " + requireNotNull(mode).displayKorean()
            else mode?.displayKorean() ?: "현재 입력: 경로 미확정"
        } else null
        val detail = listOfNotNull(detailedPhase, detailedRoute,
            DictationQueuePresentation.label(backlog, active && !routeFailed)).joinToString(" · ")
        return Line(listOfNotNull(phaseText, route, queue).joinToString(" · "), detail,
            routeFailed || backlog == DictationBacklogMonitor.Level.LOST)
    }

    /** Short fixed labels preserve the actual fallback reason, not just the mode. */
    private fun compactRoute(mode: DictationStereoTrial.Mode): String = when (mode) {
        DictationStereoTrial.Mode.MONO -> "모노"
        DictationStereoTrial.Mode.TRYING, DictationStereoTrial.Mode.TRYING_UNPROCESSED,
        DictationStereoTrial.Mode.TRYING_PREFERRED_MIC, DictationStereoTrial.Mode.TRYING_PREFERRED_UNPROCESSED,
        DictationStereoTrial.Mode.TRYING_VOICE_RECOGNITION -> "스테레오 확인 중"
        DictationStereoTrial.Mode.CHECKING_CHANNELS -> "채널 확인 중·인식0번"
        DictationStereoTrial.Mode.VERIFIED_STEREO -> "스테레오·인식0번"
        DictationStereoTrial.Mode.FALLBACK_MONO -> "모노(확인 실패)"
        DictationStereoTrial.Mode.FALLBACK_UNAVAILABLE -> "모노(경로 불가)"
        DictationStereoTrial.Mode.FALLBACK_CONFIGURATION_NULL -> "모노(구성 없음)"
        DictationStereoTrial.Mode.FALLBACK_ROUTED_DEVICE_NULL -> "모노(경로 없음)"
        DictationStereoTrial.Mode.FALLBACK_MICROPHONES_EMPTY -> "모노(마이크정보 없음)"
        DictationStereoTrial.Mode.FALLBACK_METADATA_IO, DictationStereoTrial.Mode.FALLBACK_METADATA_RUNTIME -> "모노(정보 오류)"
        DictationStereoTrial.Mode.FALLBACK_ROUTE_SESSION_MISMATCH -> "모노(세션 불일치)"
        DictationStereoTrial.Mode.FALLBACK_ROUTE_CONFIGURATION_CHANGED -> "모노(구성 변경)"
        DictationStereoTrial.Mode.FALLBACK_ROUTE_DEVICE_INVALID -> "모노(경로 부적합)"
        DictationStereoTrial.Mode.FALLBACK_ROUTE_DEVICE_CONFLICT -> "모노(경로 불일치)"
        DictationStereoTrial.Mode.FALLBACK_FORMAT -> "모노(형식 불일치)"
        DictationStereoTrial.Mode.FALLBACK_MAPPING -> "모노(채널 미확인)"
        DictationStereoTrial.Mode.FALLBACK_SILENCED -> "모노(입력 비활성)"
        DictationStereoTrial.Mode.FALLBACK_CHANGED -> "모노(경로 변경/오류)"
        DictationStereoTrial.Mode.FALLBACK_DUPLICATE_CHANNELS -> "모노(채널 복제)"
        DictationStereoTrial.Mode.FALLBACK_OPEN_MIN_BUFFER, DictationStereoTrial.Mode.FALLBACK_OPEN_MIN_BUFFER_BAD_VALUE -> "모노(버퍼 오류)"
        DictationStereoTrial.Mode.FALLBACK_OPEN_BUILD -> "모노(초기화 실패)"
        DictationStereoTrial.Mode.FALLBACK_OPEN_START -> "모노(시작 실패)"
        DictationStereoTrial.Mode.FALLBACK_READ_ERROR, DictationStereoTrial.Mode.FALLBACK_READ_COUNT,
        DictationStereoTrial.Mode.FALLBACK_READ_BAD_VALUE, DictationStereoTrial.Mode.FALLBACK_READ_INVALID_OPERATION,
        DictationStereoTrial.Mode.FALLBACK_READ_DEAD_OBJECT -> "모노(읽기 오류)"
        DictationStereoTrial.Mode.FALLBACK_PREFERRED_DEVICE_REJECTED -> "모노(마이크 거부)"
        DictationStereoTrial.Mode.FALLBACK_PREFERRED_ROUTE_MISMATCH -> "모노(요청경로 불일치)"
        DictationStereoTrial.Mode.INPUT_SECURITY_DENIED -> "입력 접근 거부"
        DictationStereoTrial.Mode.MONO_OPEN_FAILED -> "모노 열기 실패"
    }

    /** No empty-archive filler when a live row is already visible. */
    fun showEmptyArchive(hasRows: Boolean, hasLive: Boolean) = !hasRows && !hasLive
}

package kr.kivilab.appbot.ui

/**
 * One compact Guide status: only the microphone phase (plus preparation or a real
 * failure). Route names, queue states, weak-signal counters and other routine status
 * phrases are not drawn on the shorthand-only dictation screen; the same numbers stay
 * available in the `dictation_status` MCP report.
 */
internal object DictationGuidePresentation {
    data class Line(val text: String, val detail: String, val error: Boolean)

    fun summary(phase: DictationForegroundGate.Phase, mode: DictationStereoTrial.Mode?,
                preparation: String? = null): Line {
        val routeFailed = mode == DictationStereoTrial.Mode.INPUT_SECURITY_DENIED ||
            mode == DictationStereoTrial.Mode.MONO_OPEN_FAILED
        val phaseText = when (phase) {
            DictationForegroundGate.Phase.OFF -> preparation?.let { "마이크 비활성 · $it" } ?: "마이크 비활성"
            DictationForegroundGate.Phase.STARTING -> "마이크·모델 준비 중"
            DictationForegroundGate.Phase.ACTIVE -> if (routeFailed) "마이크 중단" else "마이크 활성"
            DictationForegroundGate.Phase.STOPPING -> "속삭속기 중지 중"
        }
        // Only a real failure that is not already shown as "마이크 중단" stays visible;
        // it is guidance, not routine status chatter.
        val failure = if (routeFailed && mode != null && phase != DictationForegroundGate.Phase.ACTIVE)
            "직전 실패: ${failureReason(mode)}" else null
        val text = listOfNotNull(phaseText, failure).joinToString(" · ")
        return Line(text, text, routeFailed)
    }

    /** Short fixed failure label; the full mode name stays in dictation_status. */
    private fun failureReason(mode: DictationStereoTrial.Mode): String = when (mode) {
        DictationStereoTrial.Mode.INPUT_SECURITY_DENIED -> "입력 접근 거부"
        DictationStereoTrial.Mode.MONO_OPEN_FAILED -> "모노 열기 실패"
        else -> mode.displayKorean()
    }
}

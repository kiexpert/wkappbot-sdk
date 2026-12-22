package kr.kivilab.appbot.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.McpServer

/** One discreet owner-visible control, outside the memo rows. Does not start capture. */
@Composable
internal fun WhisperReviewControls() {
    if (!BuildConfig.OFFLINE_DICTATION || !McpServer.offlineDictationEngineAvailable()) return
    val store = WhisperReviewStore.current
    var mode by remember { mutableStateOf(store.mode()) }
    var phase by remember { mutableStateOf(McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF) }
    LaunchedEffect(Unit) {
        while (true) {
            mode = store.mode()
            phase = McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF
            delay(250)
        }
    }
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    val canArm = phase == DictationForegroundGate.Phase.OFF
    val text = when (mode) {
        WhisperReviewStore.Mode.OFF -> if (canArm) "속삭속기 검토 · 켜기 (실험, 다음 녹음만)" else "속삭속기 검토 · 중지 후 켤 수 있어요"
        WhisperReviewStore.Mode.NEXT_CAPTURE -> "속삭속기 검토 · 다음 녹음 준비됨 · 취소"
        WhisperReviewStore.Mode.ACTIVE -> "속삭속기 검토 · RAM 신뢰도 검토 중 · 끄기"
    }
    Text(text, style = style, color = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.fillMaxWidth().testTag("whisper_review_toggle").clickable(
            enabled = mode != WhisperReviewStore.Mode.OFF || canArm, role = Role.Button,
        ) {
            // Re-read actual state on tap; never arm midway through capture.
            if (store.mode() != WhisperReviewStore.Mode.OFF) store.off()
            else if ((McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF) ==
                DictationForegroundGate.Phase.OFF) store.armNext()
            mode = store.mode()
        })
}

/** Evidence only. Even a retry candidate is not inserted into the editable text. */
@Composable
internal fun WhisperReviewDetails(view: WhisperReviewStore.View) {
    val style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp)
    val lines = WhisperReviewPresentation.details(view)
    Text(lines, style = style, modifier = Modifier.testTag("whisper_review_details"))
}

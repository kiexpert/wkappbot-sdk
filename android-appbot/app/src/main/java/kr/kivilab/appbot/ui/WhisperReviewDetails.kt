package kr.kivilab.appbot.ui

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
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.McpServer

/** Passive status: analysis starts with the already authorized recording, not a second button. */
@Composable
internal fun WhisperReviewControls() {
    if (!BuildConfig.OFFLINE_DICTATION || !McpServer.offlineDictationEngineAvailable()) return
    val store = WhisperReviewStore.current
    var mode by remember { mutableStateOf(store.mode()) }
    var candidates by remember { mutableStateOf(store.candidateCount()) }
    LaunchedEffect(Unit) {
        while (true) {
            mode = store.mode()
            candidates = store.candidateCount()
            delay(250)
        }
    }
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    Text(if (mode == WhisperReviewStore.Mode.ACTIVE) "속삭속기 · 자동 음향 분석 중 · 약한 음향 단서 ${candidates}회" else "속삭속기 · 받아쓰기 시작 시 자동 분석",
        style = style, color = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.fillMaxWidth().testTag("whisper_review_status"))
}

/** Evidence only. Even a retry candidate is not inserted into the editable text. */
@Composable
internal fun WhisperReviewDetails(view: WhisperReviewStore.View) {
    val style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp)
    val lines = WhisperReviewPresentation.details(view)
    Text(lines, style = style, modifier = Modifier.testTag("whisper_review_details"))
}

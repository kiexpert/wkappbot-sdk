package kr.kivilab.appbot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import kr.kivilab.appbot.ui.DictationAutoStartup
import kr.kivilab.appbot.ui.DictationCaptureStopControl
import kr.kivilab.appbot.ui.DictationForegroundGate
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.DictationStartupPolicy
import kr.kivilab.appbot.ui.dictationMemoStyle
import kr.kivilab.appbot.ui.LocalCaptionPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Real production row/control, synthetic revisions and pending stages only.
 * The disposable debug emulator never starts the native microphone/model. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationFollowFixture() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf(0) }
    var setup by remember { mutableStateOf("") }
    var request by remember { mutableStateOf(-1) }
    var late by remember { mutableStateOf("") }
    DisposableEffect(context) { onDispose { DictationAutoStartup.stop(context) } }
    fun begin(stage: String) {
        DictationAutoStartup.setEnabled(context, true)
        request = DictationAutoStartup.revision
        setup = stage
        late = ""
    }
    Column(Modifier.fillMaxWidth().testTag("fixture_multi_follow").semantics { testTagsAsResourceId = true }) {
        Text("합성 가로 스크롤 · 준비 취소 QA")
        val text = "첫 문장 " + "이전 합성 문장 ".repeat(12) +
            " · 후속 토큰 ".repeat(revision * 6) + "최신 끝 $revision"
        DictationLiveSourceRow(DictationLiveRows.Row("follow-fixture", LocalCaptionPreview.View(text, ""),
            sourceState = DictationLiveRows.SourceState.ACTIVE, speakerLabel = "화자 1"),
            dictationMemoStyle(true))
        TextButton(onClick = { scope.launch { delay(100); revision++ } },
            modifier = Modifier.testTag("fixture_follow_overlap")) { Text("겹치는 합성 갱신") }
        TextButton(onClick = { revision++ }, modifier = Modifier.testTag("fixture_follow_next")) { Text("합성 갱신 $revision") }
        TextButton(onClick = { begin("MODELS") }, modifier = Modifier.testTag("fixture_prepare_models")) { Text("합성 모델 준비") }
        TextButton(onClick = { begin("CONNECTION") }, modifier = Modifier.testTag("fixture_prepare_connection")) { Text("합성 연결 준비") }
        Text(setup.ifEmpty { "IDLE" }, Modifier.testTag("fixture_prepare_stage"))
        DictationCaptureStopControl(true, DictationForegroundGate.Phase.OFF, setup.isNotEmpty(),
            DictationAutoStartup.enabled(context), true) {
            DictationAutoStartup.stop(context)
            setup = ""
        }
        TextButton(onClick = {
            late = if (DictationStartupPolicy.mayContinue(request, DictationAutoStartup.revision,
                    DictationAutoStartup.enabled(context))) "ALLOWED" else "BLOCKED"
        }, modifier = Modifier.testTag("fixture_prepare_late")) { Text("이전 요청 재확인") }
        Text(late, Modifier.testTag("fixture_prepare_late_result"))
    }
}

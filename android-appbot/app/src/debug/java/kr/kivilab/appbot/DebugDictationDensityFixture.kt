package kr.kivilab.appbot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.ui.DictationBacklogMonitor
import kr.kivilab.appbot.ui.DictationCaptureRouteLabel
import kr.kivilab.appbot.ui.DictationCaptureStopControl
import kr.kivilab.appbot.ui.DictationCompactFeed
import kr.kivilab.appbot.ui.DictationCompactGuideHeader
import kr.kivilab.appbot.ui.DictationForegroundGate
import kr.kivilab.appbot.ui.DictationGuidePresentation
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.DictationQueueStateLabel
import kr.kivilab.appbot.ui.DictationStereoTrial
import kr.kivilab.appbot.ui.HomeDictationCardFrame
import kr.kivilab.appbot.ui.LocalCaptionPreview
import kr.kivilab.appbot.ui.dictationMemoStyle

/** Before/after comparison on one actual Compose screen, same 360dp width,
 * same two CJK rows, same active control and same font scale. The legacy
 * composition is the r1499 compact layout; no microphone or model is used. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationDensityFixture() {
    var compact by remember { mutableStateOf(false) }
    var scale by remember { mutableStateOf(1f) }
    var failure by remember { mutableStateOf<DictationStereoTrial.Mode?>(null) }
    val density = LocalDensity.current.density
    val phase = DictationForegroundGate.Phase.ACTIVE
    val backlog = DictationBacklogMonitor.Level.BEHIND
    val route = DictationStereoTrial.Mode.FALLBACK_ROUTED_DEVICE_NULL
    val facts = listOf(
        DictationLiveRows.Row("density-a", LocalCaptionPreview.View("", "첫째 시험 문장"),
            sourceState = DictationLiveRows.SourceState.ACTIVE, speakerLabel = "화자 1"),
        DictationLiveRows.Row("density-b", LocalCaptionPreview.View("", "둘째 시험 문장"),
            sourceState = DictationLiveRows.SourceState.ACTIVE, speakerLabel = "화자 2"),
    )
    val control: @Composable () -> Unit = { DictationCaptureStopControl(true, phase, false, true, true) {} }
    Column(Modifier.fillMaxWidth().testTag("fixture_multi_density").semantics { testTagsAsResourceId = true }) {
        Text("합성 밀도 비교 · 수음 아님")
        Text(if (compact) "COMPACT" else "R1499", Modifier.testTag("fixture_density_variant"))
        Text("$scale", Modifier.testTag("fixture_density_scale"))
        Text("$density", Modifier.testTag("fixture_density_dpi"))
        CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
            Box(Modifier.width(360.dp)) {
                val memo = dictationMemoStyle(compact)
                if (compact) {
                    HomeDictationCardFrame("받아쓰기", null, header = {
                        if (failure == null) DictationCompactGuideHeader("받아쓰기", DictationGuidePresentation.summary(phase, backlog, route), control)
                        else DictationCompactGuideHeader("받아쓰기", DictationGuidePresentation.summary(
                            DictationForegroundGate.Phase.OFF, DictationBacklogMonitor.Level.LOST, failure))
                    }) {
                        DictationCompactFeed(facts, renderLive = { row ->
                            Box(Modifier.fillMaxWidth().testTag("fixture_density_row_${row.streamId}")) {
                                DictationLiveSourceRow(row, memo)
                            }
                        }) {
                            if (DictationGuidePresentation.showEmptyArchive(false, facts.isNotEmpty()))
                                Text(stringResource(R.string.dictation_home_empty), Modifier.testTag("fixture_density_empty"))
                        }
                    }
                } else {
                    // Published r1499 exact layout structure and typography.
                    HomeDictationCardFrame("받아쓰기", null) {
                        Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(1.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("마이크 활성 · 모델 준비됨", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                                control()
                            }
                            DictationQueueStateLabel(phase, backlog)
                            DictationCaptureRouteLabel(route)
                        }
                        Column(Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.dictation_orientation_reference), style = memo)
                            Text("실시간 속기", style = MaterialTheme.typography.labelSmall)
                            facts.forEach { row ->
                                Box(Modifier.fillMaxWidth().testTag("fixture_density_row_${row.streamId}")) {
                                    DictationLiveSourceRow(row, memo)
                                }
                            }
                            Text(stringResource(R.string.dictation_home_empty), Modifier.testTag("fixture_density_empty"))
                        }
                    }
                }
            }
        }
        TextButton(onClick = { compact = !compact }, modifier = Modifier.testTag("fixture_density_toggle")) { Text("밀도 비교") }
        TextButton(onClick = { scale = 1.3f; compact = false }, modifier = Modifier.testTag("fixture_density_scale_large")) { Text("큰 글씨 비교") }
        if (compact) TextButton(onClick = {
            failure = if (failure == DictationStereoTrial.Mode.INPUT_SECURITY_DENIED)
                DictationStereoTrial.Mode.MONO_OPEN_FAILED else DictationStereoTrial.Mode.INPUT_SECURITY_DENIED
        }, modifier = Modifier.testTag("fixture_density_failure")) { Text("종료 실패 증거 비교") }
    }
}

package kr.kivilab.appbot.ui

import androidx.compose.ui.text.style.TextAlign
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import android.os.CancellationSignal
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect
import kr.kivilab.appbot.McpServer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R

@Composable
internal fun DictationNoiseSummaryRow(summary: String, folded: Boolean, memoStyle: TextStyle,
    onToggle: () -> Unit) {
    val action = if (folded) "원문 펼치기" else "후보 원문 접기"
    Text("$summary · $action", modifier = Modifier.fillMaxWidth().testTag("dictation_noise_summary")
        .clickable(role = Role.Button, onClickLabel = action, onClick = onToggle),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = memoStyle, softWrap = true)
}

@Composable
internal fun DictationStatusEventRow(event: DictationStatusEvents.Event, count: Int, memoStyle: TextStyle) {
    val statusText = event.text + if (count > 1) " ×$count" else ""
    Text(statusText, modifier = Modifier.fillMaxWidth().testTag("dictation_status_event"),
        color = if (event.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = memoStyle, softWrap = true)
}

@Composable
internal fun DictationLiveSourceRow(
    row: DictationLiveRows.Row,
    memoStyle: TextStyle,
    stageLabels: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    acousticEvidence: DictationAcousticEvidence.View? = null,
    unassignedTail: DictationLiveProgress? = null,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val neutralShadow = if (row.streamId == null) dictationNeutralShadow(memoStyle) else null
    val tentativeShadow = if (row.streamId == null) dictationNeutralShadow(memoStyle, color) else null
    val progress = row.displayProgress()
    val pending = !row.hasText
    val line = if (pending) DictationChatPresentation.pending(progress, row.displaySpeakerLabel()) else DictationChatPresentation.live(row)
    val attached = DictationChatPresentation.attachedAcoustic(row)
    val unassignedCode = unassignedTail?.takeIf { it.stage == DictationLiveProgress.Stage.UNCLASSIFIED }
        ?.let(DictationChatPresentation::displayAcoustic)
    val rhythm = DictationChatPresentation.rhythmLabel(row.progress)
    val running = stageLabels.takeIf { !row.hasSpeakerHint }.orEmpty()
    val label = when (line.state) {
        DictationChatPresentation.State.PARTIAL -> stringResource(R.string.dictation_live_unconfirmed)
        DictationChatPresentation.State.UNCLASSIFIED -> stringResource(R.string.dictation_unclassified_live)
        DictationChatPresentation.State.WAITING -> stringResource(R.string.dictation_waiting_live)
        DictationChatPresentation.State.COLLECTING -> stringResource(R.string.dictation_collecting_live,
            checkNotNull(progress).tenths / 10, progress.tenths % 10)
        else -> stringResource(R.string.dictation_decoding_live)
    }
    val spatialLabel = acousticEvidence?.let { stringResource(R.string.dictation_acoustic_space_unresolved) }
    // One actual composable and scroll state for progress/partial transitions.
    val scroll = rememberDictationTailScroll()
    val tag = if (spatialLabel == null) Modifier else Modifier.testTag("dictation_acoustic_space_unresolved")
    Row(modifier.fillMaxWidth().testTag(if (pending) "local_dictation_live_progress" else "local_dictation_live_preview")
        .semantics { stateDescription = (listOfNotNull(label, "음향 속기 코드".takeIf { line.acoustic || attached != null },
            spatialLabel, "미확정 음향 · 화자 미배정".takeIf { unassignedCode != null }) + running).distinct().joinToString(" · ") }, verticalAlignment = Alignment.CenterVertically) {
        // The name is never part of the horizontal scroll, even while stages run.
        // Move the acoustic marker with its entire scrollable code, not the name.
        val fixedPrefix = if (line.acoustic) line.prefix.removeSuffix("=") else line.prefix
        Text(fixedPrefix, modifier = Modifier.testTag("local_dictation_live_speaker_label"),
            color = color, style = memoStyle.copy(shadow = tentativeShadow),
            maxLines = 1, softWrap = false)
        if (row.view.words.isNotEmpty()) {
            val before = (if (running.isEmpty()) "" else running.joinToString(" · ", prefix = "(", postfix = ") · ")) +
                rhythm?.let { "$it · " }.orEmpty()
            DictationLiveLanes(row.view.words, attached, before, unassignedCode, memoStyle, color, neutralShadow,
                tentativeShadow, Modifier.weight(1f))
        } else {
            DictationLeftEllipsis(scroll, memoStyle, color)
            Text(buildAnnotatedString {
                if (running.isNotEmpty()) withStyle(SpanStyle(color = color)) {
                    append(running.joinToString(" · ", prefix = "(", postfix = ") · "))
                }
                if (line.state == DictationChatPresentation.State.UNCLASSIFIED && !row.hasSpeakerHint) {
                    withStyle(SpanStyle(color = color)) { append("미확정 음향 · ") }
                }
                rhythm?.let { withStyle(SpanStyle(color = color)) { append("$it · ") } }
                withStyle(SpanStyle(shadow = neutralShadow)) { append(line.stable) }
                withStyle(SpanStyle(color = color, shadow = tentativeShadow)) {
                    append((if (line.acoustic) "=" else "") +
                        (if (attached == null) line.tentative else "${line.tentative} =$attached"))
                }
                if (unassignedCode != null) withStyle(SpanStyle(color = color)) {
                    append(" · 미확정 음향(미배정) =$unassignedCode")
                }
                spatialLabel?.let { withStyle(SpanStyle(fontSize = 11.sp)) { append(" · $it") } }
            }, modifier = Modifier.weight(1f).testTag("dictation_live_horizontal_body")
                .horizontalScroll(scroll).semantics {
                    stateDescription = if (scroll.value >= scroll.maxValue) "최신 부분" else "이전 부분"
                }.then(tag),
                style = memoStyle, maxLines = 1, softWrap = false)
        }
    }
}

/**
 * Streaming words, one line per logical capture-channel lane: start, centre or end aligned. A lane is the louder input channel
 * while the word was spoken, not a measured position and not a speaker identity. Mono stays in the centre lane, aligned to the start.
 */
@Composable
private fun DictationLiveLanes(words: List<LiveWord>, attached: String?, before: String, unassignedCode: String?,
    style: TextStyle, color: Color, stableShadow: Shadow?, tentativeShadow: Shadow?, modifier: Modifier) {
    val lanes = DictationChatPresentation.lanes(words, attached)
    val mono = lanes.map { it.lane } == listOf(LiveWordLane.CENTER)
    Column(modifier.testTag("dictation_live_horizontal_body")) {
        lanes.forEachIndexed { index, (lane, own, token) ->
            val shown = own.takeLast(LIVE_LANE_WORDS)
            val description = when (lane) {
                LiveWordLane.LEFT -> "왼쪽 입력 채널"
                LiveWordLane.CENTER -> if (mono) "실시간 단어" else "가운데 입력 채널"
                LiveWordLane.RIGHT -> "오른쪽 입력 채널"
            }
            Text(buildAnnotatedString {
                if (index == 0 && before.isNotEmpty()) withStyle(SpanStyle(color = color)) { append(before) }
                if (own.size > shown.size) withStyle(SpanStyle(color = color)) { append("… ") }
                shown.forEachIndexed { i, word ->
                    if (i > 0) append(" ")
                    if (word.stable) withStyle(SpanStyle(shadow = stableShadow)) { append(word.text) }
                    else withStyle(SpanStyle(color = color, shadow = tentativeShadow)) { append(word.text) }
                }
                if (token != null) withStyle(SpanStyle(color = color, shadow = tentativeShadow)) { append(" $token") }
            }, modifier = Modifier.fillMaxWidth().testTag("dictation_live_lane_${lane.name.lowercase()}")
                .semantics { stateDescription = description },
                style = style, textAlign = when {
                    mono || lane == LiveWordLane.LEFT -> TextAlign.Start
                    lane == LiveWordLane.CENTER -> TextAlign.Center
                    else -> TextAlign.End
                })
        }
        // Unassigned sound belongs to no channel lane: its own line under them.
        if (unassignedCode != null) Text("미확정 음향(미배정) =$unassignedCode", color = color, style = style)
    }
}

private const val LIVE_LANE_WORDS = 8

@Composable
internal fun dictationNeutralShadow(style: TextStyle, foreground: Color =
    if (style.color == Color.Unspecified) LocalContentColor.current else style.color): Shadow? {
    val surface = MaterialTheme.colorScheme.surface
    if (surface == Color.Unspecified || foreground == Color.Unspecified ||
        surface.alpha != 1f || foreground.alpha != 1f) return null
    val density = LocalDensity.current
    val appearance = DictationNeutralShadow.appearance(surface.luminance(), foreground.luminance(), density.fontScale)
        ?: return null
    return with(density) {
        Shadow(Color.Gray.copy(alpha = appearance.alpha), Offset(0f, appearance.offsetDp.dp.toPx()),
            appearance.blurDp.dp.toPx())
    }
}

@Composable
internal fun DictationLiveProgressRow(
    progress: DictationLiveProgress?,
    memoStyle: androidx.compose.ui.text.TextStyle,
    acousticEvidence: DictationAcousticEvidence.View? = null,
    stageLabels: List<String> = emptyList(),
) {
    // The diagnostic fixture uses the same row renderer as the owner timeline.
    DictationLiveSourceRow(DictationLiveRows.Row(null, LocalCaptionPreview.View("", ""), progress,
        DictationLiveRows.SourceState.ACTIVE), memoStyle, stageLabels, acousticEvidence = acousticEvidence)
}

/** Fixed-width slot avoids maxValue/layout oscillation when the marker appears.
 * Invisible at the leftmost position and absent from accessibility when hidden. */
@Composable
internal fun DictationLeftEllipsis(scroll: ScrollState, style: TextStyle, color: Color) {
    val clipped = scroll.value > 0
    Text("…", color = if (clipped) color else Color.Transparent,
        style = style, maxLines = 1, softWrap = false,
        modifier = if (clipped) Modifier.testTag("dictation_left_ellipsis")
            else Modifier.clearAndSetSemantics {})
}

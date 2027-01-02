package kr.kivilab.appbot.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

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

/**
 * One line of pure shorthand (owner direction 2027-01-02): the recognized Hangul text
 * of this row, or the whisper-token glyph bar of its still-unread acoustic audio. A row with
 * recognized text never repeats a token beside it; a row with neither draws nothing
 * (no waiting/collecting placeholder, no speaker placeholder label, no guess text).
 *
 * [stageLabels] and [acousticEvidence] are kept for existing debug-fixture callers; the
 * shorthand screen does not draw them.
 */
@Composable
internal fun DictationLiveSourceRow(
    row: DictationLiveRows.Row,
    memoStyle: TextStyle,
    stageLabels: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    acousticEvidence: DictationAcousticEvidence.View? = null,
    unassignedTail: DictationLiveProgress? = null,
) {
    val line = DictationShorthandPresentation.liveLine(row, unassignedTail) ?: return
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val foreground = if (line.token) color else LocalContentColor.current
    val shadow = dictationNeutralShadow(memoStyle, foreground)
    // One actual composable and scroll state for progress/partial transitions.
    val scroll = rememberDictationTailScroll()
    val tag = if (line.token) "local_dictation_live_progress" else "local_dictation_live_preview"
    Row(modifier.fillMaxWidth().testTag(tag)
        .semantics { stateDescription = if (line.token) "속삭토큰" else "인식된 글자" },
        verticalAlignment = Alignment.CenterVertically) {
        DictationLeftEllipsis(scroll, memoStyle, color)
        Text(line.text, modifier = Modifier.weight(1f).testTag("dictation_live_horizontal_body")
            .horizontalScroll(scroll).semantics {
                stateDescription = if (scroll.value >= scroll.maxValue) "최신 부분" else "이전 부분"
            },
            color = if (line.token) color else Color.Unspecified,
            style = if (shadow != null) memoStyle.copy(shadow = shadow) else memoStyle,
            maxLines = 1, softWrap = false)
    }
}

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
    memoStyle: TextStyle,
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

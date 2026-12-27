package kr.kivilab.appbot.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle

/** Logical capture-channel lanes, not physical speaker identities.
 * Every lane is a single independently scrollable line. The parent owns
 * the fixed speaker label; removing/reordering a lane cannot move another
 * lane's scroll state. The existing preview admission bounds the hypothesis
 * to 1600 chars, so keep its words instead of discarding the reading anchor.
 */
@Composable
internal fun DictationLiveLanes(words: List<LiveWord>, style: TextStyle, color: Color, stableShadow: Shadow?,
    tentativeShadow: Shadow?, modifier: Modifier, tail: String? = null) {
    val lanes = words.map { it.lane }.distinct().sorted()
    val mono = lanes == listOf(LiveWordLane.CENTER)
    // The newest acoustic code follows the newest word, in that word's lane only.
    val newestLane = words.lastOrNull()?.lane
    Column(modifier.testTag("dictation_live_horizontal_body")) {
        lanes.forEach { lane ->
            key(lane) {
                val scroll = rememberDictationTailScroll()
                val description = when (lane) {
                    LiveWordLane.LEFT -> "왼쪽 입력 채널"
                    LiveWordLane.CENTER -> if (mono) "실시간 단어" else "가운데 입력 채널"
                    LiveWordLane.RIGHT -> "오른쪽 입력 채널"
                }
                val alignment = when {
                    mono || lane == LiveWordLane.LEFT -> TextAlign.Start
                    lane == LiveWordLane.CENTER -> TextAlign.Center
                    else -> TextAlign.End
                }
                Row(Modifier.fillMaxWidth().testTag("dictation_lane_viewport_${lane.name.lowercase()}"), verticalAlignment = Alignment.CenterVertically) {
                    DictationLeftEllipsis(scroll, style, color)
                    BoxWithConstraints(Modifier.weight(1f)) {
                        // The minimum viewport width keeps short words aligned.
                        // Content wider than the viewport scrolls, never wraps.
                        Text(buildAnnotatedString {
                            words.filter { it.lane == lane }.forEachIndexed { i, word ->
                                if (i > 0) append(" ")
                                val display = word.text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                                if (word.stable) withStyle(SpanStyle(shadow = stableShadow)) { append(display) }
                                else withStyle(SpanStyle(color = color, shadow = tentativeShadow)) { append(display) }
                            }
                            // A sentence awaiting its final keeps its own correcting label as the last word.
                            if (lane == newestLane && words.last().text != SingleRouteLivePresentation.CORRECTING) {
                                withStyle(SpanStyle(color = color, shadow = tentativeShadow)) { append(" " + DictationChatPresentation.wordsState(tail)) }
                            }
                        }, modifier = Modifier.fillMaxWidth().testTag("dictation_live_lane_${lane.name.lowercase()}")
                            .horizontalScroll(scroll).widthIn(min = maxWidth).semantics {
                                stateDescription = description + " · " +
                                    if (scroll.value >= scroll.maxValue) "최신 부분" else "이전 부분"
                            }, style = style, textAlign = alignment, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

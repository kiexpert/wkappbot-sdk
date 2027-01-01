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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.ui.DictationLiveLanes
import kr.kivilab.appbot.ui.LiveWord
import kr.kivilab.appbot.ui.LiveWordLane
import kr.kivilab.appbot.ui.dictationMemoStyle

/**
 * Actual streaming lane renderer inputs, synthetic only; never starts microphone.
 * The shipped wkhush-only dictation screen draws no streaming words (its composition has
 * no live-word stream), so this fixture exercises the retained lane renderer directly.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationLaneScrollFixture() {
    var scale by remember { mutableStateOf(1f) }
    var revision by remember { mutableStateOf(0) }
    val density = LocalDensity.current.density
    fun laneWords(lane: LiveWordLane): List<LiveWord> {
        val suffix = lane.name
        val words = if (revision == 0 || lane == LiveWordLane.LEFT) listOf("짧은 $suffix")
            else List(14) { i -> "합성단어$i-$suffix" } + List(revision) { i -> "최신끝${i + 1}-$suffix" }
        return words.mapIndexed { i, text -> LiveWord(text, i < words.lastIndex, lane) }
    }
    val words = listOf(LiveWordLane.LEFT, LiveWordLane.CENTER, LiveWordLane.RIGHT).flatMap(::laneWords)
    Column(Modifier.fillMaxWidth().testTag("fixture_lane_scroll").semantics { testTagsAsResourceId = true }) {
        Text("합성 스트리밍 표시 QA · 실제 수음 아님")
        Text("$scale", Modifier.testTag("fixture_lane_scale"))
        Text("$revision", Modifier.testTag("fixture_lane_revision"))
        CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
            Box(Modifier.width(360.dp).testTag("fixture_lane_row")) {
                val style = dictationMemoStyle(true)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("화자 1 : ", modifier = Modifier.testTag("local_dictation_live_speaker_label"),
                        style = style, maxLines = 1, softWrap = false)
                    DictationLiveLanes(words, style, MaterialTheme.colorScheme.onSurfaceVariant, null, null,
                        Modifier.weight(1f))
                }
            }
        }
        TextButton(onClick = { revision++ }, modifier = Modifier.testTag("fixture_lane_next")) { Text("합성 단어 추가") }
        TextButton(onClick = { scale = 1.3f; revision = 0 }, modifier = Modifier.testTag("fixture_lane_large")) { Text("큰 글자") }
    }
}

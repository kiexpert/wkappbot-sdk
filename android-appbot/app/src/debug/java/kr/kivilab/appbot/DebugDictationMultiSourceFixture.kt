package kr.kivilab.appbot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import kr.kivilab.appbot.ui.DictationLiveProgress
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.LocalCaptionPreview

/** Actual production row renderer, synthetic provider observations only.
 * This is not an ASR or diarization test; never starts microphone or accesses user data. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationMultiSourceFixture() {
    var revision by remember { mutableStateOf(0) }
    val active = DictationLiveRows.SourceState.ACTIVE
    fun view(a: String, b: String = "") = LocalCaptionPreview.View(a, b)
    fun progress(vararg values: String) = DictationLiveProgress.collecting(5, values[revision])
    val a = DictationLiveRows.Row("fixture-a", when (revision) {
        0 -> view("첫째 준비")
        1 -> view("첫째 준비", " 완료")
        else -> view("첫째 전송", " 시작")
    }, progress("▂", "▃", "▄"), active, trackId = "track-a", speakerLabel = "화자 1")
    val d = DictationLiveRows.Row("fixture-d", when (revision) {
        0 -> view("셋째 확인")
        1 -> view("셋째 장치", " 점검")
        else -> view("셋째 점검", " 완료")
    }, progress("⠁", "⠃", "⠇"), active, trackId = "track-d", speakerLabel = "화자 2")
    val unknown = DictationLiveRows.Row(null, view(""),
        DictationLiveProgress.unclassified("▁"), active, trackId = "track-b")
    val provisional = DictationLiveRows.Row(null, view("둘째 연결", " 중"),
        progress = DictationLiveProgress.collecting(5, "▂"), sourceState = active,
        trackId = "track-b", provisionalStreamId = "fixture-b", speakerLabel = "화자 3")
    val confirmed = DictationLiveRows.Row("fixture-c", view("둘째 연결", " 완료"),
        progress = DictationLiveProgress.collecting(5, "⡇"), sourceState = active,
        trackId = "track-b", provisionalStreamId = "fixture-b", speakerLabel = "화자 3")
    // Include old snapshots deliberately to exercise de-duplication on attachment/reassignment.
    val rows = when (revision) {
        0 -> listOf(a, d, unknown)
        1 -> listOf(a, d, unknown, provisional)
        else -> listOf(a, d, unknown, provisional, confirmed)
    }
    val snapshot = DictationLiveRows.Snapshot(rows, null)
    Surface {
        Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
            Text("합성 화자 동시 표시 QA (${revision + 1}/3)")
            for (row in snapshot.renderRows()) key(row.key) {
                val suffix = row.displayStreamId ?: "unassigned"
                Box(Modifier.fillMaxWidth().testTag("fixture_multi_row_$suffix")) {
                    DictationLiveSourceRow(row, MaterialTheme.typography.bodyMedium)
                }
            }
            if (revision < 2) {
                TextButton(onClick = { revision++ }, modifier = Modifier.testTag("fixture_multi_next")) {
                    Text("다음 합성 갱신")
                }
            }
        }
    }
}

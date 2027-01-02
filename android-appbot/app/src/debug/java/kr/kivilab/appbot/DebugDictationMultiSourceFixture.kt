package kr.kivilab.appbot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import kr.kivilab.appbot.ui.DictationLiveStrip
import kr.kivilab.appbot.ui.DictationCompactFeed
import kr.kivilab.appbot.ui.DictationCompactGuideHeader
import kr.kivilab.appbot.ui.DictationGuidePresentation
import kr.kivilab.appbot.ui.DictationShorthandPresentation
import kr.kivilab.appbot.ui.dictationMemoStyle
import kr.kivilab.appbot.ui.DictationForegroundGate
import kr.kivilab.appbot.ui.DictationBacklogMonitor
import kr.kivilab.appbot.ui.DictationStereoTrial
import kr.kivilab.appbot.ui.DictationFeedOrder
import kr.kivilab.appbot.ui.DictationStatusEvents
import kr.kivilab.appbot.ui.DictationStatusEventRow
import kr.kivilab.appbot.ui.HomeDictationCardFrame
import kr.kivilab.appbot.ui.LocalCaptionPreview

/** Actual production row renderer, synthetic provider observations only.
 * This is not an ASR or diarization test; never starts microphone or accesses user data.
 * Since 2027-01-02 each row shows pure shorthand only: recognized text (stable) or the
 * whisper-token glyph bar of unread audio. A recognized row never repeats its token beside it. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationMultiSourceFixture() {
    var revision by remember { mutableStateOf(0) }
    var compact by remember { mutableStateOf(true) }
    val active = DictationLiveRows.SourceState.ACTIVE
    fun view(a: String, b: String = "") = LocalCaptionPreview.View(a, b)
    fun progress(vararg values: String) = DictationLiveProgress.collecting(5, values[revision])
    val a = DictationLiveRows.Row("fixture-a", when (revision) {
        0 -> view("첫째 준비")
        1 -> view("첫째 준비 완료")
        2 -> view("첫째 전송 시작")
        else -> view("")
    }, if (revision < 3) progress("▂", "▃", "▄") else null, active, trackId = "track-a")
    val d = DictationLiveRows.Row("fixture-d", when (revision) {
        0 -> view("셋째 확인")
        1 -> view("셋째 장치 점검")
        else -> view("셋째 점검 완료")
    }, if (revision < 3) progress("⠁", "⠃", "⠇") else DictationLiveProgress.collecting(5, "⠇"), active, trackId = "track-d")
    val unknown = DictationLiveRows.Row(null, view(""),
        DictationLiveProgress.unclassified("▁"), active, trackId = "track-b")
    val provisional = DictationLiveRows.Row(null, view("둘째 연결", " 중"),
        progress = DictationLiveProgress.collecting(5, "▂"), sourceState = active,
        trackId = "track-b", provisionalStreamId = "fixture-b", speakerCandidate = true)
    val confirmed = DictationLiveRows.Row("fixture-c", view("둘째 연결 완료"),
        progress = DictationLiveProgress.collecting(5, "⡇"), sourceState = active,
        trackId = "track-b", provisionalStreamId = "fixture-b", speakerLabel = "화자 3")
    // Include old snapshots deliberately to exercise de-duplication on attachment/reassignment.
    val rows = when (revision) {
        0 -> listOf(a, d, unknown)
        1 -> listOf(a, d, unknown, provisional)
        2 -> listOf(a, d, unknown, provisional, confirmed)
        3 -> listOf(a, d, unknown, provisional, confirmed.copy(sourceState = DictationLiveRows.SourceState.ENDED))
        else -> emptyList()
    }
    val snapshot = DictationLiveRows.Snapshot(rows, null)
    val aliases = remember { DictationLiveRows.UnknownAliases() }
    val displayRows = aliases.project(snapshot)
    val renderLive: @Composable (DictationLiveRows.Row) -> Unit = { row ->
        val suffix = row.displayStreamId ?: "unassigned"
        val tail = snapshot.unassignedTail()?.takeIf { it.hostKey == row.key }?.progress
        if (DictationShorthandPresentation.liveLine(row, tail) != null) {
            Box(Modifier.fillMaxWidth().testTag("fixture_multi_row_$suffix")) {
                DictationLiveSourceRow(row, dictationMemoStyle(compact), unassignedTail = tail)
            }
        }
    }
    Surface {
        Column(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
            if (compact) {
                HomeDictationCardFrame("합성 가이드 화면 QA", null, header = {
                    DictationCompactGuideHeader("합성 가이드 화면 QA", DictationGuidePresentation.summary(
                        DictationForegroundGate.Phase.ACTIVE, DictationStereoTrial.Mode.MONO))
                }) {
                    DictationCompactFeed(displayRows, renderLive = renderLive) {
                        val status = DictationStatusEvents { 1L }
                        repeat(3) {
                            status.backlog(DictationBacklogMonitor.Level.BEHIND)
                            status.backlog(DictationBacklogMonitor.Level.KEEPING_UP)
                        }
                        // Simulated prior session loss; normal queue pressure in the
                        // current session must remain a single technical status.
                        status.backlog(DictationBacklogMonitor.Level.LOST)
                        repeat(10) { status.backlog(DictationBacklogMonitor.Level.LOST) }
                        status.backlog(DictationBacklogMonitor.Level.KEEPING_UP)
                        status.backlog(DictationBacklogMonitor.Level.BEHIND)
                        for (event in DictationFeedOrder.compactStatus(status.snapshot())) {
                            DictationStatusEventRow(event, 1, MaterialTheme.typography.bodyMedium)
                        }
                        Text("합성 기록 1")
                        Text("합성 기록 2")
                    }
                    TextButton(onClick = { compact = false }, modifier = Modifier.testTag("fixture_full_records")) {
                        Text("합성 전체 기록 보기")
                    }
                }
            } else {
                Text("합성 화자 동시 표시 QA (${revision + 1}/5)")
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("fixture_multi_archive")) {
                    items(100) { i -> Text("합성 기록 $i", Modifier.testTag("fixture_archive_row_$i")) }
                }
                DictationLiveStrip(displayRows, Modifier.heightIn(max = 180.dp), renderLive)
                if (revision < 4) {
                    TextButton(onClick = { revision++ }, modifier = Modifier.testTag("fixture_multi_next")) {
                        Text("다음 합성 갱신")
                    }
                }
            }
        }
    }
}

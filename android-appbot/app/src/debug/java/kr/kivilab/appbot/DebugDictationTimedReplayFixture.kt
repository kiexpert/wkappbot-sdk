package kr.kivilab.appbot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.delay
import kr.kivilab.appbot.ui.DictationLiveProgress
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.LocalCaptionPreview

/**
 * Replay actual native decoder candidates from prerecorded synthetic isolated-source
 * prefixes.tsv, not mixed audio, live microphone input, diarization or model quality.
 * The schedule and compact acoustic glyphs are artificial and test presentation only.
 * Six seconds between revisions allows a slow CI emulator to assert screenshots.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DebugDictationTimedReplayFixture() {
    var aRevision by remember { mutableStateOf(false) }
    var dRevision by remember { mutableStateOf(false) }
    var bRevision by remember { mutableStateOf(0) }
    // Independent coroutine clocks: no test button, shared revision or awaiting another source.
    LaunchedEffect("track-b") {
        delay(6_000)
        bRevision = 1
        delay(18_000)
        bRevision = 2
    }
    LaunchedEffect("track-a") { delay(12_000); aRevision = true }
    LaunchedEffect("track-d") { delay(18_000); dRevision = true }

    val active = DictationLiveRows.SourceState.ACTIVE
    fun view(text: String) = LocalCaptionPreview.View("", text)
    fun progress(code: String) = DictationLiveProgress.collecting(5, code)
    val a = DictationLiveRows.Row("fixture-a", view(if (aRevision)
        "The morning train arrives at the central station. Please keep a ticket ready."
        else "The morning dream arrived at the center"), progress(if (aRevision) "▃" else "▂"),
        active, trackId = "track-a", speakerLabel = "화자 1")
    val d = DictationLiveRows.Row("fixture-d", view(if (dRevision)
        "The bloomer book is lying beside the open window, coated on the table."
        else "The bloomer book is lying beside"), progress(if (dRevision) "⠇" else "⠁"),
        active, trackId = "track-d", speakerLabel = "화자 2")
    val unknown = DictationLiveRows.Row(null, view(""), DictationLiveProgress.unclassified("▁"),
        active, trackId = "track-b")
    val provisional = DictationLiveRows.Row(null, view("Power Engineering Project"), progress("⠃"),
        active, trackId = "track-b", provisionalStreamId = "fixture-b", speakerLabel = "화자 3")
    val confirmed = DictationLiveRows.Row("fixture-c",
        view("Our engineering project improves voicing speech the next"), progress("⡇"),
        active, trackId = "track-b", provisionalStreamId = "fixture-b", speakerLabel = "화자 3")
    val observations = listOf(a, d, unknown) + when (bRevision) {
        0 -> emptyList(); 1 -> listOf(provisional); else -> listOf(provisional, confirmed)
    }
    Surface {
        Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
            Text("합성 원음 디코더 후보 자동 재생 QA")
            Text("실시간 수음·화자분리 아님")
            val snapshot = DictationLiveRows.Snapshot(observations, null)
            for (row in snapshot.presentationRows()) key(row.key) {
                val suffix = row.displayStreamId ?: "unassigned"
                Box(Modifier.fillMaxWidth().testTag("fixture_multi_row_$suffix")) {
                    DictationLiveSourceRow(row, MaterialTheme.typography.bodyMedium,
                        unassignedTail = snapshot.unassignedTail()?.takeIf { it.hostKey == row.key }?.progress)
                }
            }
        }
    }
}

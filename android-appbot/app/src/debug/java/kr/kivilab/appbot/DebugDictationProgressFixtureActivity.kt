package kr.kivilab.appbot

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kr.kivilab.appbot.ui.dictationNeutralShadow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import kr.kivilab.appbot.ui.DictationAcousticEvidence
import kr.kivilab.appbot.ui.dictationAcousticBackdrop
import kr.kivilab.appbot.ui.DictationLiveProgress
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveProgressRow
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.LocalCaptionPreview
import kr.kivilab.appbot.ui.DictationFeedOrder
import kr.kivilab.appbot.ui.DictationStatusEvents
import kr.kivilab.appbot.ui.DictationNoiseSummaryRow
import kr.kivilab.appbot.ui.DictationStatusEventRow
import kr.kivilab.appbot.ui.WhisperReviewStore
import kr.kivilab.appbot.ui.WhisperReviewPresentation
import kr.kivilab.appbot.ui.WhisperSoundCode
import kr.kivilab.appbot.ui.DeferredRecognitionQueue

/** Debug-only synthetic presentation fixture: never starts capture or reads owner data. */
class DebugDictationProgressFixtureActivity : ComponentActivity() {
    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        if (intent.getBooleanExtra("fixture_lane_scroll", false)) {
            setContent { MaterialTheme { DebugDictationLaneScrollFixture() } }
            return
        }
        if (intent.getBooleanExtra("fixture_multi_density", false)) {
            setContent { MaterialTheme { DebugDictationDensityFixture() } }
            return
        }
        if (intent.getBooleanExtra("fixture_multi_follow", false)) {
            setContent { MaterialTheme { DebugDictationFollowFixture() } }
            return
        }
        if (intent.getBooleanExtra("fixture_multi_replay", false)) {
            setContent { MaterialTheme { DebugDictationTimedReplayFixture() } }
            return
        }
        if (intent.getBooleanExtra("fixture_multi_source", false)) {
            setContent { MaterialTheme { DebugDictationMultiSourceFixture() } }
            return
        }
        setContent {
            MaterialTheme {
                var progress by remember { mutableStateOf<DictationLiveProgress?>(DictationLiveProgress.unclassified("▁")) }
                var active by remember { mutableStateOf(true) }
                var showVisual by remember { mutableStateOf(false) }
                var showShadow by remember { mutableStateOf(false) }
                var showSources by remember { mutableStateOf(false) }
                var showNoise by remember { mutableStateOf(false) }
                val visual = if (showVisual) DictationAcousticEvidence.project(progress) else null
                Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
                    if (showNoise) {
                        noiseSamples()
                    } else if (showSources) {
                        sourceSamples()
                        TextButton(onClick = { showNoise = true }) { Text("fixture noise rows") }
                    } else if (showShadow) {
                        shadowSamples()
                        TextButton(onClick = { showSources = true }) { Text("fixture source rows") }
                    } else {
                        Box(Modifier.fillMaxWidth().dictationAcousticBackdrop(visual, MaterialTheme.colorScheme.onSurfaceVariant)) {
                            if (DictationLiveRows.Snapshot(emptyList(), progress, active).showProgressSlot())
                                DictationLiveProgressRow(progress, MaterialTheme.typography.bodyMedium, visual)
                        }
                        TextButton(onClick = { progress = DictationLiveProgress.collecting(5, "▃") },
                            modifier = Modifier.testTag("fixture_confirm_vad")) { Text("fixture VAD transition") }
                        TextButton(onClick = { showVisual = true; progress = DictationLiveProgress.unclassified("▁") },
                            modifier = Modifier.testTag("fixture_show_mono_evidence")) { Text("fixture show mono evidence") }
                        TextButton(onClick = { progress = DictationLiveProgress.collecting(5) }) { Text("fixture processing empty") }
                        TextButton(onClick = { active = false; progress = null }) { Text("fixture stop capture") }
                        TextButton(onClick = { progress = null }, modifier = Modifier.testTag("fixture_clear_progress")) {
                            Text("fixture clear progress")
                        }
                        TextButton(onClick = { showShadow = true }) { Text("fixture shadow samples") }
                    }
                }
            }
        }
    }
    /** Synthetic producer keys only; never a claim of actual diarization. */
    @Composable
    private fun sourceSamples() {
        val empty = LocalCaptionPreview.View("", "")
        var step by remember { mutableStateOf(0) }
        val active = DictationLiveRows.SourceState.ACTIVE
        val a = DictationLiveRows.Row("synthetic-a",
            if (step == 2) LocalCaptionPreview.View("", "첫째 테스트 " + "아주 긴 발언 ".repeat(12).trim()) else empty,
            if (step >= 3) null else DictationLiveProgress.collecting(5, if (step >= 1) "▁▂" else "▁"),
            if (step == 4) DictationLiveRows.SourceState.ENDED else active, unknownOrdinal = 1)
        val b = DictationLiveRows.Row("synthetic-b",
            if (step >= 2) empty else LocalCaptionPreview.View("", "둘째 테스트"),
            DictationLiveProgress.collecting(5, "▃"), active, unknownOrdinal = 2)
        val unknown = DictationLiveRows.Row(null, empty, DictationLiveProgress.unclassified("▄"), active)
        val snapshot = DictationLiveRows.Snapshot(if (step >= 5) emptyList() else listOf(a,b,unknown),
            null, captureActive = step < 5)
        for (row in snapshot.displayRows()) {
            androidx.compose.runtime.key(row.key) {
                val tag = when (row.streamId) { "synthetic-a" -> "a"; "synthetic-b" -> "b"; else -> "unknown" }
                DictationLiveSourceRow(row, MaterialTheme.typography.bodyMedium,
                    stageLabels = if (row.streamId == null) listOf("음향 수집 중", "인식 중") else emptyList(),
                    modifier = Modifier.testTag("fixture_source_$tag"))
            }
        }
        TextButton(onClick = { step = 1 }) { Text("fixture update first") }
        TextButton(onClick = { step = 2 }) { Text("fixture text and token swap") }
        TextButton(onClick = { step = 3 }) { Text("fixture first token gap") }
        TextButton(onClick = { step = 4 }) { Text("fixture first source ends") }
        TextButton(onClick = { step = 5 }) { Text("fixture revoke sources") }
    }

    /** Synthetic facts only; no archive access or owner audio. */
    @Composable
    private fun noiseSamples() {
        val silent = DeferredRecognitionQueue.Key("synthetic-noise", 1, 1)
        val weak = DeferredRecognitionQueue.Key("synthetic-noise", 2, 2)
        val facts = listOf(
            WhisperReviewStore.View(silent, .1, 1, true, noiseHint =
                WhisperSoundCode.hint(ShortArray(673), 673)),
            WhisperReviewStore.View(weak, .1, 1, true, noiseHint = WhisperSoundCode.Hint.DIFFUSE),
        )
        val entries = listOf(silent to "synthetic digital silence original", weak to "synthetic weak whisper original")
        var mode by remember { mutableStateOf(WhisperReviewPresentation.FoldMode.AUTO) }
        val hidden = WhisperReviewPresentation.hiddenNoiseKeys(facts, mode)
        val style = MaterialTheme.typography.bodyMedium
        DictationNoiseSummaryRow(checkNotNull(WhisperReviewPresentation.noiseSummary(facts)), hidden.isNotEmpty(), style) {
            mode = if (hidden.isNotEmpty()) WhisperReviewPresentation.FoldMode.EXPANDED
                else WhisperReviewPresentation.FoldMode.OWNER_FOLDED
        }
        for (entry in WhisperReviewPresentation.afterOwnerFold(entries, hidden, true) { it.first })
            Text(entry.second, style = style)
        val events = (1L..3L).map { DictationStatusEvents.Event(it,it,"합성 안내") to 1 }
        val merged = DictationFeedOrder.coalesceAdjacentStatus(events,
            { it.first.text to it.first.error }, { item,count -> item.first to count })
        for ((event,count) in merged) DictationStatusEventRow(event,count,style)
    }

    @Composable
    private fun shadowSamples() {
        val density = LocalDensity.current.density
        for ((name, dark, scale) in listOf(Triple("light", false, 1f),
            Triple("dark", true, 1f), Triple("large", false, 1.6f))) {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxWidth()) {
                    CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                        val memo = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                            lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center,
                                trim = LineHeightStyle.Trim.Both),
                        )
                        val foreground = MaterialTheme.colorScheme.onSurface
                        val shadow = checkNotNull(dictationNeutralShadow(memo, foreground))
                        Column {
                            Text("익명 : 한글 ABC!", color = foreground, style = memo,
                                maxLines = 1, softWrap = false, modifier = Modifier.testTag("shadow_plain_$name"))
                            Text("익명 : 한글 ABC!", color = foreground, style = memo.copy(shadow = shadow),
                                maxLines = 1, softWrap = false, modifier = Modifier.testTag("shadow_applied_$name"))
                        }
                    }
                }
            }
        }
    }

}

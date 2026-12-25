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

/** Debug-only synthetic presentation fixture: never starts capture or reads owner data. */
class DebugDictationProgressFixtureActivity : ComponentActivity() {
    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        setContent {
            MaterialTheme {
                var progress by remember { mutableStateOf<DictationLiveProgress?>(DictationLiveProgress.unclassified("▁")) }
                var active by remember { mutableStateOf(true) }
                var showVisual by remember { mutableStateOf(false) }
                val visual = if (showVisual) DictationAcousticEvidence.project(progress) else null
                Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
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
                }
            }
        }
    }
}

package kr.kivilab.appbot

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import kr.kivilab.appbot.ui.DictationLiveProgress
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
                Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
                    progress?.let { DictationLiveProgressRow(it, MaterialTheme.typography.bodyMedium) }
                    TextButton(onClick = { progress = DictationLiveProgress.collecting(5, "▃") },
                        modifier = Modifier.testTag("fixture_confirm_vad")) { Text("fixture VAD transition") }
                    TextButton(onClick = { progress = null }, modifier = Modifier.testTag("fixture_clear_progress")) {
                        Text("fixture clear progress")
                    }
                }
            }
        }
    }
}

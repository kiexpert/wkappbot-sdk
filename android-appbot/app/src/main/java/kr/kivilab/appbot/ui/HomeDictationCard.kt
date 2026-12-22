package kr.kivilab.appbot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.R
import kr.kivilab.appbot.BuildConfig

@Composable
internal fun HomeDictationCard(visible: Boolean, draft: AiNotificationDraft, onOpen: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().testTag("home_dictation_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(stringResource(R.string.dictation_home_title), style = MaterialTheme.typography.titleLarge)
            val subtitle = if (BuildConfig.OFFLINE_DICTATION) "동의 후 모델을 자동으로 준비하고 앱을 열면 시작해요"
                else stringResource(R.string.dictation_home_archive_only)
            Text(subtitle, style = MaterialTheme.typography.labelMedium)
            DictationCanaryControls(compact = true)
            if (visible) PrivateDictationTimeline(draft, Modifier.fillMaxWidth(), compact = true) {}
            TextButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp).testTag("home_dictation_open")) {
                Text(stringResource(R.string.dictation_home_open), color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DictationRecordsScreen(visible: Boolean, draft: AiNotificationDraft, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.dictation_home_title)) },
            actions = { DictationPinnedStop() },
            navigationIcon = {
                TextButton(onClick = onBack, modifier = Modifier.testTag("dictation_records_back")) {
                    Text(stringResource(R.string.settings_back))
                }
            },
        )
    }) { padding ->
        if (visible) {
            // Git confirmation and in-flight save state must survive LazyColumn
            // recycling when new dictation rows arrive and the timeline follows its tail.
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 8.dp, vertical = 4.dp)) {
                DictationLocalGitControls()
                PrivateDictationTimeline(draft, Modifier.weight(1f).fillMaxWidth(), followTranscript = true) {
                    DictationCanaryControls(compact = true)
                }
            }
        } else if (BuildConfig.OFFLINE_DICTATION) {
            // Hiding transcript text must never remove the owner's Stop control.
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) { DictationCanaryControls() }
        }
    }
}

@Composable
internal fun DictationPinnedStop() {
    if (!BuildConfig.OFFLINE_DICTATION) return
    val context = LocalContext.current
    var phase by remember { mutableStateOf(DictationForegroundGate.Phase.OFF) }
    LaunchedEffect(Unit) {
        while (true) {
            phase = kr.kivilab.appbot.McpServer.instance?.dictationCanaryPhase
                ?: DictationForegroundGate.Phase.OFF
            delay(250)
        }
    }
    if (phase != DictationForegroundGate.Phase.OFF) {
        TextButton(
            enabled = phase != DictationForegroundGate.Phase.STOPPING,
            onClick = { DictationAutoStartup.stop(context) },
            modifier = Modifier.testTag("dictation_pinned_stop"),
        ) { Text("받아쓰기 중지") }
    }
}

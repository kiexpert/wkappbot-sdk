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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R
import kr.kivilab.appbot.BuildConfig

@Composable
internal fun HomeDictationCardFrame(title: String, subtitle: String?, header: (@Composable () -> Unit)? = null,
                                    content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth().testTag("home_dictation_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            if (header != null) header() else {
                Text(title, style = MaterialTheme.typography.titleLarge)
                subtitle?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
            }
            content()
        }
    }
}

@Composable
internal fun HomeDictationCard(visible: Boolean, draft: AiNotificationDraft, onOpen: () -> Unit) {
    // Default-OFF opt-in (appbot_ui_slot/enabled): null -> the existing home card below, unchanged.
    val slotDoc = rememberUiSlotHomeDoc()
    val subtitle = if (BuildConfig.OFFLINE_DICTATION) null
        else stringResource(R.string.dictation_home_archive_only)
    val title = stringResource(R.string.dictation_home_title)
    val header: (@Composable () -> Unit)? = if (BuildConfig.OFFLINE_DICTATION) {
        { DictationCanaryControls(compact = true, timelineStatus = visible, showStop = true,
            showGuideState = true, guideTitle = title) }
    } else null
    HomeDictationCardFrame(title, subtitle, header) {
        if (slotDoc != null) {
            UiSlotSurface(slotDoc, Modifier.fillMaxWidth(), onAction = { action ->
                if (action == "wkhush.records") onOpen()
            })
        } else {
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
    val export = rememberRank15Export()
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.dictation_home_title)) },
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
                Rank15ExportControls(export)
                // Keep capture-route/fallback status visible while archive rows scroll.
                DictationCanaryControls(compact = true, timelineStatus = true)
                PrivateDictationTimeline(draft, Modifier.weight(1f).fillMaxWidth(), followTranscript = true) {}
            }
        } else if (BuildConfig.OFFLINE_DICTATION) {
            // Stop is available under Home > Advanced > Offline dictation and the microphone notification.
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) { DictationCanaryControls() }
        }
    }
}

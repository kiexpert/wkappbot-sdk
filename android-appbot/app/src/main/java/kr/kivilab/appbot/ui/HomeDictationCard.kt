package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R
import kr.kivilab.appbot.BuildConfig

@Composable
internal fun HomeDictationCard(visible: Boolean, onOpen: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var data by remember(context, visible) { mutableStateOf(HomeDictationPeek.initial(visible)) }
    LaunchedEffect(context, visible) {
        if (!visible) return@LaunchedEffect
        while (true) {
            data = withContext(Dispatchers.IO) {
                try {
                    val latest = PrivateDictationArchive.openExisting(context)?.use {
                        it.recent(1).firstOrNull()?.displayedText()
                    }
                    HomeDictationPeek.resolved(true, latest)
                } catch (_: SQLiteException) {
                    HomeDictationPeek.resolved(true, null, failed = true)
                }
            }
            delay(1500)
        }
    }
    val peek = if (visible) data else HomeDictationPeek.initial(false)
    Card(
        Modifier.fillMaxWidth().testTag("home_dictation_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.dictation_home_title), style = MaterialTheme.typography.titleLarge)
            val subtitle = if (BuildConfig.DICTATION_CANARY) "실험 빌드 · 기록 화면에서 시작·중지"
                else stringResource(R.string.dictation_home_archive_only)
            Text(subtitle, style = MaterialTheme.typography.labelMedium)
            if (peek.latest != null) {
                Text(stringResource(R.string.dictation_home_last_final), style = MaterialTheme.typography.labelSmall)
                Text(peek.latest, style = MaterialTheme.typography.bodyLarge, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("home_dictation_final"))
            } else {
                val copy = when (peek.phase) {
                    HomeDictationPeek.Phase.Loading -> R.string.dictation_home_loading
                    HomeDictationPeek.Phase.Unavailable -> R.string.dictation_archive_unavailable
                    else -> R.string.dictation_home_empty
                }
                Text(stringResource(copy), style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp).testTag("home_dictation_open")) {
                Text(stringResource(R.string.dictation_home_open), color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DictationRecordsScreen(visible: Boolean, onBack: () -> Unit) {
    val emptyDraft = remember { AiNotificationDraft() }
    BackHandler(onBack = onBack)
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
            PrivateDictationTimeline(emptyDraft, Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                DictationCanaryControls()
                Text(stringResource(R.string.dictation_records_hint), style = MaterialTheme.typography.bodyMedium)
            }
        } else if (BuildConfig.DICTATION_CANARY) {
            // Hiding transcript text must never remove the owner's Stop control.
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) { DictationCanaryControls() }
        }
    }
}

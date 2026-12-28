package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R
import kr.kivilab.appbot.SessionLogs

/** The owner's own way to clear the recorded sessions: a count, a button and a confirmation. No tool reaches this. */
@Composable
fun SessionRecordsCard() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var count by remember { mutableStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { count = withContext(Dispatchers.IO) { SessionLogs.get(ctx).recordCount() } }
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_records_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_records_title))
            Text(stringResource(R.string.settings_records_count, count), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = count > 0, onClick = { asking = true }) { Text(stringResource(R.string.settings_records_clear)) }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(stringResource(R.string.settings_records_confirm_title, count)) },
        text = { Text(stringResource(R.string.settings_records_confirm_text)) },
        confirmButton = {
            TextButton(onClick = {
                asking = false
                scope.launch { count = withContext(Dispatchers.IO) { SessionLogs.get(ctx).run { clearRecords(); recordCount() } } }
            }) { Text(stringResource(R.string.settings_records_confirm)) }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(R.string.settings_records_cancel)) } },
    )
}

package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.NoticeApps
import kr.kivilab.appbot.R

@Composable
internal fun NoticeAppsRow() {
    val context = LocalContext.current
    var picked by remember { mutableStateOf(NoticeApps.picked(context)) }
    var choosing by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    Column(Modifier.testTag("notice_apps")) {
        Text(stringResource(R.string.notice_apps_title), style = MaterialTheme.typography.titleSmall)
        Text(if (picked.isEmpty()) stringResource(R.string.notice_apps_none) else stringResource(R.string.notice_apps_some, picked.size),
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { choosing = true }, modifier = Modifier.testTag("notice_apps_pick")) { Text(stringResource(R.string.notice_apps_pick)) }
    }
    if (!choosing) return
    LaunchedEffect(Unit) { apps = withContext(Dispatchers.IO) { runCatching { NoticeApps.launchable(context) }.getOrDefault(emptyList()) } }
    AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(R.string.notice_apps_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(apps, key = { it.second }) { (label, pkg) ->
                    Row(Modifier.fillMaxWidth().toggleable(pkg in picked) { on ->
                        picked = if (on) picked + pkg else picked - pkg
                        NoticeApps.set(context, picked)
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = pkg in picked, onCheckedChange = null)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.notice_apps_done)) } },
    )
}

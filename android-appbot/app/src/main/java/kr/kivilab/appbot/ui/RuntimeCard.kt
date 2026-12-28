package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import kr.kivilab.appbot.R
import kr.kivilab.appbot.RuntimeHost

/** Whether python3 and node run at all, and whether one of each is kept waiting (both on by default). */
@Composable
internal fun RuntimeCard() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(RuntimeHost.keepWarm(context)) }
    var enabled by remember { mutableStateOf(RuntimeHost.enabled(context)) }
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_runtime_card")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.settings_runtimes_label), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.settings_runtimes_summary), style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = enabled,
                onCheckedChange = { enabled = it; RuntimeHost.setEnabled(context, it) },
                modifier = Modifier.testTag("settings_runtimes_enabled_switch"),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.settings_warm_runtimes_label), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.settings_warm_runtimes_summary), style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = on,
                enabled = enabled,
                onCheckedChange = { on = it; RuntimeHost.setKeepWarm(context, it) },
                modifier = Modifier.testTag("settings_runtime_switch"),
            )
        }
    }
}

package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R

private data class ConsentRow(
    val label: String,
    val description: String,
    val checked: Boolean,
    val locked: Boolean,
    val testTag: String,
    val onCheckedChange: ((Boolean) -> Unit)? = null,
)

/**
 * First-run (and on-demand, via Home's "하는 일 다시 보기") screen: a clear tool list instead of
 * a wall-of-text dialog. The two accessibility-driven tools are always-on and locked -- Android
 * grants them atomically as part of enabling the one Accessibility Service, so a switch that
 * claimed to disable just one of them would be lying. The remote-connection tunnel is the one
 * row with a real, independent switch, wired to the same [onTunnelToggle] the Home screen uses.
 */
@Composable
fun ConsentScreen(
    tunnelOn: Boolean,
    onTunnelToggle: (Boolean) -> Unit,
    onContinue: () -> Unit,
) {
    val rows = listOf(
        ConsentRow(
            label = stringResource(R.string.consent_tool_read_label),
            description = stringResource(R.string.consent_tool_read_desc) + "\n" + stringResource(R.string.consent_locked_hint),
            checked = true,
            locked = true,
            testTag = "consent_row_read",
        ),
        ConsentRow(
            label = stringResource(R.string.consent_tool_act_label),
            description = stringResource(R.string.consent_tool_act_desc) + "\n" + stringResource(R.string.consent_locked_hint),
            checked = true,
            locked = true,
            testTag = "consent_row_act",
        ),
        ConsentRow(
            label = stringResource(R.string.tunnel_title),
            description = stringResource(R.string.consent_tool_tunnel_desc),
            checked = tunnelOn,
            locked = false,
            testTag = "consent_tunnel_switch",
            onCheckedChange = onTunnelToggle,
        ),
    )

    Scaffold { padding ->
        Column(modifier = Modifier.padding(padding)) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(stringResource(R.string.consent_title), style = MaterialTheme.typography.headlineSmall)
                }
                item {
                    Text(stringResource(R.string.consent_intro), style = MaterialTheme.typography.bodyMedium)
                }
                items(rows) { row -> ConsentRowCard(row) }
                item {
                    Text(stringResource(R.string.consent_kill_switch_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
            HorizontalDivider()
            Button(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("consent_continue_button"),
            ) {
                Text(stringResource(R.string.consent_ok_button))
            }
        }
    }
}

@Composable
private fun ConsentRowCard(row: ConsentRow) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(row.label, style = MaterialTheme.typography.titleMedium)
                Text(row.description, style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = row.checked,
                onCheckedChange = row.onCheckedChange,
                enabled = !row.locked,
                modifier = Modifier.testTag(row.testTag),
            )
        }
    }
}

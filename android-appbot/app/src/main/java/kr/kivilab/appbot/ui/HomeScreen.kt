package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R
import kr.kivilab.appbot.TunnelManager

/** One row of the five-step setup checklist (see MainActivity.refreshChecklist). */
data class ChecklistRowUi(
    val label: String,
    val hint: String,
    val buttonLabel: String?,
    val done: Boolean,
    val testTag: String,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    a11yEnabled: Boolean,
    onA11yRowClick: () -> Unit,
    mcpRunning: Boolean,
    onMcpToggle: (Boolean) -> Unit,
    tunnelState: TunnelManager.State,
    tunnelUrl: String?,
    tunnelErrorText: String?,
    onTunnelToggle: (Boolean) -> Unit,
    endpoint: String,
    token: String,
    onCopyToken: () -> Unit,
    checklistRows: List<ChecklistRowUi>,
    statusJsonText: String,
    onCheckStatus: () -> Unit,
    onCopyStatus: () -> Unit,
    versionName: String,
    updateLatestVersionName: String?,
    updateLastError: String?,
    onReviewConsent: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name))
                        Text(stringResource(R.string.app_tagline), style = MaterialTheme.typography.bodySmall)
                    }
                },
                actions = {
                    TextButton(onClick = onReviewConsent) {
                        Text(stringResource(R.string.home_consent_review_button))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, top = padding.calculateTopPadding(), end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                ServiceStateCard(
                    a11yEnabled = a11yEnabled,
                    onA11yRowClick = onA11yRowClick,
                    mcpRunning = mcpRunning,
                    onMcpToggle = onMcpToggle,
                    tunnelState = tunnelState,
                    tunnelUrl = tunnelUrl,
                    tunnelErrorText = tunnelErrorText,
                    onTunnelToggle = onTunnelToggle,
                )
            }
            item { TokenRow(endpoint = endpoint, token = token, onCopyToken = onCopyToken) }
            item {
                Text(stringResource(R.string.checklist_title), style = MaterialTheme.typography.titleMedium)
            }
            items(checklistRows) { ChecklistItemCard(it) }
            item {
                StatusSection(
                    statusJsonText = statusJsonText,
                    onCheckStatus = onCheckStatus,
                    onCopyStatus = onCopyStatus,
                )
            }
            item {
                HorizontalDivider()
                VersionFooter(versionName, updateLatestVersionName, updateLastError)
            }
        }
    }
}

@Composable
private fun ServiceStateCard(
    a11yEnabled: Boolean,
    onA11yRowClick: () -> Unit,
    mcpRunning: Boolean,
    onMcpToggle: (Boolean) -> Unit,
    tunnelState: TunnelManager.State,
    tunnelUrl: String?,
    tunnelErrorText: String?,
    onTunnelToggle: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.home_service_title), style = MaterialTheme.typography.titleMedium)

            ToggleRow(
                label = stringResource(R.string.home_a11y_label),
                hint = if (a11yEnabled) stringResource(R.string.home_a11y_hint_on) else stringResource(R.string.home_a11y_hint_off),
                checked = a11yEnabled,
                // Android gives no API to flip this from inside the app; any tap opens Accessibility
                // settings instead, same as the checklist's own row for this gate.
                onCheckedChange = { onA11yRowClick() },
                testTag = "home_a11y_switch",
            )
            ToggleRow(
                label = stringResource(R.string.home_mcp_label),
                hint = if (mcpRunning) stringResource(R.string.home_mcp_hint_on) else stringResource(R.string.home_mcp_hint_off),
                checked = mcpRunning,
                onCheckedChange = onMcpToggle,
                testTag = "home_mcp_switch",
            )
            ToggleRow(
                label = stringResource(R.string.tunnel_switch_label),
                hint = tunnelHint(tunnelState, tunnelUrl, tunnelErrorText),
                checked = tunnelState == TunnelManager.State.STARTING || tunnelState == TunnelManager.State.RUNNING,
                onCheckedChange = onTunnelToggle,
                testTag = "home_tunnel_switch",
            )
        }
    }
}

@Composable
private fun tunnelHint(state: TunnelManager.State, url: String?, errorText: String?): String {
    val stateLabel = stringResource(
        when (state) {
            TunnelManager.State.IDLE -> R.string.tunnel_state_idle
            TunnelManager.State.STARTING -> R.string.tunnel_state_starting
            TunnelManager.State.RUNNING -> R.string.tunnel_state_running
            TunnelManager.State.ERROR -> R.string.tunnel_state_error
        }
    )
    return buildString {
        append(stateLabel)
        url?.let { append(" · ").append(it) }
        errorText?.let { append(" · ").append(it) }
    }
}

@Composable
private fun ToggleRow(label: String, hint: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, testTag: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, modifier = Modifier.testTag(testTag))
    }
}

@Composable
private fun TokenRow(endpoint: String, token: String, onCopyToken: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_endpoint_title), style = MaterialTheme.typography.titleMedium)
            SelectionContainer { Text(endpoint, style = MaterialTheme.typography.bodyMedium) }
            HorizontalDivider()
            Text(stringResource(R.string.home_token_title), style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(token, style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(onClick = onCopyToken, modifier = Modifier.testTag("home_token_copy_button")) {
                    Text(stringResource(R.string.home_token_copy_cd))
                }
            }
        }
    }
}

@Composable
private fun ChecklistItemCard(row: ChecklistRowUi) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                row.label + "  [" + stringResource(if (row.done) R.string.checklist_status_done else R.string.checklist_status_pending) + "]",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(row.hint, style = MaterialTheme.typography.bodySmall)
            if (!row.done && row.buttonLabel != null) {
                Button(onClick = row.onClick, modifier = Modifier.testTag(row.testTag)) {
                    Text(row.buttonLabel)
                }
            }
        }
    }
}

@Composable
private fun StatusSection(statusJsonText: String, onCheckStatus: () -> Unit, onCopyStatus: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCheckStatus, modifier = Modifier.testTag("status_check_button")) {
                    Text(stringResource(R.string.status_check_button))
                }
                Button(onClick = onCopyStatus, modifier = Modifier.testTag("status_copy_button")) {
                    Text(stringResource(R.string.status_copy_button))
                }
            }
            SelectionContainer { Text(statusJsonText, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun VersionFooter(versionName: String, latestVersionName: String?, lastError: String?) {
    Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.home_version_prefix, versionName), style = MaterialTheme.typography.bodySmall)
        val updateText = when {
            lastError != null -> stringResource(R.string.home_update_error_prefix, lastError)
            latestVersionName != null && latestVersionName != versionName -> stringResource(R.string.home_update_available, latestVersionName)
            latestVersionName != null -> stringResource(R.string.home_update_latest)
            else -> stringResource(R.string.home_update_checking)
        }
        Text(updateText, style = MaterialTheme.typography.bodySmall)
    }
}

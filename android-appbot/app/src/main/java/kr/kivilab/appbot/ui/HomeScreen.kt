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
    onOpenAppInfoSettings: () -> Unit,
    mcpRunning: Boolean,
    onMcpToggle: (Boolean) -> Unit,
    tunnelState: TunnelManager.State,
    tunnelUrl: String?,
    tunnelErrorText: String?,
    onTunnelToggle: (Boolean) -> Unit,
    eyeOverlayRunning: Boolean,
    onEyeOverlayToggle: (Boolean) -> Unit,
    checklistRows: List<ChecklistRowUi>,
    versionName: String,
    updateLatestVersionName: String?,
    updateLastError: String?,
    onReviewConsent: () -> Unit,
    onOpenSettings: () -> Unit,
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
                    TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("home_settings_button")) {
                        Text(stringResource(R.string.home_settings_button))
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
                    eyeOverlayRunning = eyeOverlayRunning,
                    onEyeOverlayToggle = onEyeOverlayToggle,
                )
            }
            // Owner's own real-device report (2026-11-29): the accessibility toggle alone left
            // them stuck on Android 13+'s Restricted Settings gate, not knowing there even was a
            // second step. A dedicated, prominent card -- not buried as items 1/2 of the five-row
            // checklist below -- with both buttons together and the actual tap-order quirk
            // (some phones only reveal the restricted-settings menu item after the accessibility
            // toggle has already been tried once). Gone the moment the service connects, same
            // a11yEnabled state the checklist and ServiceStateCard above already use.
            if (!a11yEnabled) {
                item { AccessibilityHelpCard(onOpenAppInfoSettings = onOpenAppInfoSettings, onOpenAccessibilitySettings = onA11yRowClick) }
            }
            item {
                Text(stringResource(R.string.checklist_title), style = MaterialTheme.typography.titleMedium)
            }
            items(checklistRows) { ChecklistItemCard(it) }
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
    eyeOverlayRunning: Boolean,
    onEyeOverlayToggle: (Boolean) -> Unit,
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
            ToggleRow(
                label = stringResource(R.string.home_eye_overlay_label),
                hint = if (eyeOverlayRunning) stringResource(R.string.home_eye_overlay_hint_on) else stringResource(R.string.home_eye_overlay_hint_off),
                checked = eyeOverlayRunning,
                onCheckedChange = onEyeOverlayToggle,
                testTag = "home_eye_overlay_switch",
            )
        }
    }
}

@Composable
private fun AccessibilityHelpCard(onOpenAppInfoSettings: () -> Unit, onOpenAccessibilitySettings: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_a11y_help_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.home_a11y_help_guide), style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = onOpenAppInfoSettings,
                modifier = Modifier.fillMaxWidth().testTag("home_a11y_help_step1_button"),
            ) {
                Text(stringResource(R.string.home_a11y_help_step1_button))
            }
            Button(
                onClick = onOpenAccessibilitySettings,
                modifier = Modifier.fillMaxWidth().testTag("home_a11y_help_step2_button"),
            ) {
                Text(stringResource(R.string.home_a11y_help_step2_button))
            }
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

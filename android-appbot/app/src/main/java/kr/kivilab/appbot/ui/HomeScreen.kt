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
    a11yWizardDismissed: Boolean,
    a11yWizardStep1Done: Boolean,
    a11yWizardStep2Done: Boolean,
    onA11yWizardStep1: () -> Unit,
    onA11yWizardStep2: () -> Unit,
    onA11yWizardStep3: () -> Unit,
    onA11yWizardDone: () -> Unit,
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
            // second step. A dedicated, prominent 3-step wizard -- not buried as items 1/2 of the
            // five-row checklist below -- gated on a11yWizardDismissed (not a11yEnabled directly)
            // so it can show one final "완료" state on the same recomposition the service turns
            // on, instead of vanishing in that same frame.
            if (!a11yWizardDismissed) {
                item {
                    AccessibilityWizardCard(
                        step1Done = a11yWizardStep1Done,
                        step2Done = a11yWizardStep2Done,
                        step3Done = a11yEnabled,
                        onStep1Click = onA11yWizardStep1,
                        onStep2Click = onA11yWizardStep2,
                        onStep3Click = onA11yWizardStep3,
                        onDoneClick = onA11yWizardDone,
                    )
                }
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
private fun AccessibilityWizardCard(
    step1Done: Boolean,
    step2Done: Boolean,
    step3Done: Boolean,
    onStep1Click: () -> Unit,
    onStep2Click: () -> Unit,
    onStep3Click: () -> Unit,
    onDoneClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // step3Done (the service actually enabled) is the one terminal signal: Android
            // itself refuses to add a service to enabled_accessibility_services while Restricted
            // Settings still blocks it, so a real device can never reach step3Done without step2
            // already having happened -- step1/step2 stay purely progressive checkmarks, not a
            // second gate on top of this one, so a CI/debug shortcut that flips the service on
            // directly (bypassing the UI flow steps 1-2 drive) still correctly reaches "done".
            if (step3Done) {
                Text(
                    stringResource(R.string.home_a11y_wizard_done_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.testTag("home_a11y_wizard_done_title"),
                )
                Button(onClick = onDoneClick, modifier = Modifier.fillMaxWidth().testTag("home_a11y_wizard_done_button")) {
                    Text(stringResource(R.string.home_a11y_wizard_done_button))
                }
                return@Card
            }
            Text(stringResource(R.string.home_a11y_wizard_title), style = MaterialTheme.typography.titleMedium)
            AccessibilityWizardStep(
                label = stringResource(R.string.home_a11y_wizard_step1_label),
                hint = stringResource(R.string.home_a11y_wizard_step1_hint),
                buttonLabel = stringResource(R.string.home_a11y_wizard_step1_button),
                done = step1Done,
                labelTestTag = "home_a11y_wizard_step1_label",
                buttonTestTag = "home_a11y_wizard_step1_button",
                onClick = onStep1Click,
            )
            AccessibilityWizardStep(
                label = stringResource(R.string.home_a11y_wizard_step2_label),
                hint = stringResource(R.string.home_a11y_wizard_step2_hint),
                buttonLabel = stringResource(R.string.home_a11y_wizard_step2_button),
                done = step2Done,
                labelTestTag = "home_a11y_wizard_step2_label",
                buttonTestTag = "home_a11y_wizard_step2_button",
                onClick = onStep2Click,
            )
            AccessibilityWizardStep(
                label = stringResource(R.string.home_a11y_wizard_step3_label),
                hint = stringResource(R.string.home_a11y_wizard_step3_hint),
                buttonLabel = stringResource(R.string.home_a11y_wizard_step3_button),
                done = step3Done,
                labelTestTag = "home_a11y_wizard_step3_label",
                buttonTestTag = "home_a11y_wizard_step3_button",
                onClick = onStep3Click,
            )
            HorizontalDivider()
            Text(
                stringResource(R.string.home_a11y_wizard_advanced_note),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("home_a11y_wizard_advanced_note"),
            )
        }
    }
}

@Composable
private fun AccessibilityWizardStep(
    label: String,
    hint: String,
    buttonLabel: String,
    done: Boolean,
    labelTestTag: String,
    buttonTestTag: String,
    onClick: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label + if (done) " " + stringResource(R.string.checklist_status_done) else "",
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag(labelTestTag),
        )
        Text(hint, style = MaterialTheme.typography.bodySmall)
        Button(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(buttonTestTag)) {
            Text(buttonLabel)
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

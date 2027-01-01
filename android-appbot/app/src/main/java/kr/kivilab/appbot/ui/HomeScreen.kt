package kr.kivilab.appbot.ui

import android.os.Build

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CardDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R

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
internal fun HomeScreen(
    a11yEnabled: Boolean,
    onA11yRowClick: () -> Unit,
    a11yWizardRestrictedDone: Boolean,
    onA11yWizardRestricted: () -> Unit,
    onA11yWizardEnable: () -> Unit,
    mcpRunning: Boolean,
    onMcpToggle: (Boolean) -> Unit,
    eyeOverlayRunning: Boolean,
    onEyeOverlayToggle: (Boolean) -> Unit,
    checklistRows: List<ChecklistRowUi>,
    connectedAis: List<String>,
    unpairedCount: Int,
    unpairedLatestAgeSeconds: Long?,
    versionName: String,
    updateLatestVersionName: String?,
    updateLastError: String?,
    onReviewConsent: () -> Unit,
    advancedOpen: Boolean,
    onAdvancedOpenChange: (Boolean) -> Unit,
    homeTextVisible: Boolean,
    notificationDraft: AiNotificationDraft,
    onOpenDictation: () -> Unit,
    onOpenSlotFullscreen: (Int) -> Unit,
    onOpenSessionFullscreen: (String) -> Unit,
    updateCard: @Composable () -> Unit,
    settingsContent: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    val chat = rememberAppChat()
    // The advanced section shows the pairing code and new tokens: a capture refuses while it is open.
    androidx.compose.runtime.SideEffect { kr.kivilab.appbot.OwnPage.current.report(kr.kivilab.appbot.OwnPage.ADVANCED, advancedOpen) }
    Scaffold(
        bottomBar = { AppChatBar(chat) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name))
                        Text(stringResource(R.string.app_tagline), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                actions = {
                    // Keep setup reachable at any scroll position or display height.
                    TextButton(
                        onClick = { onAdvancedOpenChange(!advancedOpen) },
                        modifier = Modifier.testTag("home_advanced_toggle"),
                    ) {
                        Text(stringResource(if (advancedOpen) R.string.home_advanced_close else R.string.home_advanced_open))
                    }
                },
            )
        },
    ) { padding ->
        // The expanded state is owned by the Activity so that coming back from the AI-notifications screen (opened from inside the section) lands on the open section.
        val listState = rememberLazyListState()
        // The vertical activity feed: sessions + browser tabs + features, newest first, live re-sorted.
        val activity = rememberHomeActivityState(onOpenSlotFullscreen, onOpenSessionFullscreen)
        val activityItems = 1 + if (activity.cards.isEmpty()) 1 else activity.cards.size
        // Opening Advanced scrolls it into view: its rows must be composed for the setup scripts and the owner alike.
        val wizardShown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !a11yEnabled
        val activityItemsNow = androidx.compose.runtime.rememberUpdatedState(activityItems)
        LaunchedEffect(advancedOpen, wizardShown) {
            if (advancedOpen) listState.animateScrollToItem(advancedItemIndex(wizardShown, activityItemsNow.value))
        }
        // A new bubble scrolls the list to the newest line, like a chat; the first composition does not move the list.
        var seenLines by remember { mutableIntStateOf(chat.lines.size) }
        LaunchedEffect(chat.lines.size) {
            if (chat.lines.size > seenLines) listState.animateScrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            seenLines = chat.lines.size
        }
        val pending = checklistRows.filter {
            !it.done && it.buttonLabel != null && !(wizardShown && (it.testTag == "checklist_button_1" || it.testTag == "checklist_button_2"))
        }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, top = padding.calculateTopPadding(), end = 16.dp, bottom = padding.calculateBottomPadding() + 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "home_summary") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HomeDictationCard(homeTextVisible, notificationDraft, onOpenDictation)
                    StatusHeroCard(a11yEnabled && mcpRunning, connectedAis, unpairedCount, unpairedLatestAgeSeconds)
                }
            }
            // Recently used AI sessions, browser tabs (slot 1..9) and features: one vertical list, newest first.
            homeActivityCards(activity)
            item(key = "home_needs_attention") { NeedsAttentionCard(pending) }
            // Android 13+ sideload setup guide. Android settings control the actual permission.
            if (wizardShown) {
                item {
                    AccessibilityWizardCard(
                        step1Done = a11yWizardRestrictedDone,
                        onStep1Click = onA11yWizardRestricted,
                        onStep2Click = onA11yWizardEnable,
                    )
                }
            }
            // The update card remains on Home; expanded settings follow below it.
            item { updateCard() }
            if (advancedOpen) {
                item {
                    ServiceStateCard(
                        a11yEnabled = a11yEnabled,
                        onA11yRowClick = onA11yRowClick,
                        mcpRunning = mcpRunning,
                        onMcpToggle = onMcpToggle,
                        eyeOverlayRunning = eyeOverlayRunning,
                        onEyeOverlayToggle = onEyeOverlayToggle,
                    )
                }
                // Everything the old Settings screen held, inline below the row (token, port, tunnel, sessions, pairing, bridge, ...).
                settingsContent()
                item(key = "dictation_settings") { DictationCanaryControls(showStop = true) }
                item {
                    TextButton(onClick = onReviewConsent, modifier = Modifier.fillMaxWidth().testTag("home_consent_review_button")) {
                        Text(stringResource(R.string.home_consent_review_button))
                    }
                }
                item { VersionFooter(versionName, updateLatestVersionName, updateLastError) }
            }
            // Chat history last: the newest bubble sits at the bottom of the list, just above the prompt bar.
            appChatFeed(chat)
        }
    }
}

/** One big answer to "is it working": connected to an AI or not, and which AIs. */
internal enum class HomeAiStatus { NeedsSetup, WaitingForAi, Connected }

internal fun homeAiStatus(servicesReady: Boolean, aiNames: List<String>): HomeAiStatus = when {
    !servicesReady -> HomeAiStatus.NeedsSetup
    aiNames.none { it.isNotBlank() } -> HomeAiStatus.WaitingForAi
    else -> HomeAiStatus.Connected
}

@Composable
private fun StatusHeroCard(
    servicesReady: Boolean,
    ais: List<String>,
    unpairedCount: Int,
    unpairedLatestAgeSeconds: Long?,
) {
    val names = ais.map(String::trim).filter(String::isNotEmpty).distinct()
    val status = homeAiStatus(servicesReady, names)
    val container = MaterialTheme.colorScheme.surfaceVariant
    val onContainer = MaterialTheme.colorScheme.onSurfaceVariant
    val title = when (status) {
        HomeAiStatus.NeedsSetup -> R.string.home_status_needs_setup
        HomeAiStatus.WaitingForAi, HomeAiStatus.Connected -> R.string.home_status_ready
    }
    val detail = when (status) {
        HomeAiStatus.NeedsSetup -> stringResource(R.string.home_status_setup_detail)
        HomeAiStatus.WaitingForAi -> stringResource(R.string.home_status_waiting)
        HomeAiStatus.Connected -> {
            val people = names.map { stringResource(R.string.home_status_ai_name, it) }.joinToString(", ")
            stringResource(R.string.home_status_connected_detail, people)
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("home_status_card"),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = onContainer),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.testTag("home_status_title"))
            // Existing status facts stay accessible, but no longer compete with the main dictation card.
            Text(detail, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("home_status_detail"))

            if (unpairedCount > 0 && unpairedLatestAgeSeconds != null) {
                val age = UnpairedActivityLabels.age(unpairedLatestAgeSeconds)
                val unit = when (age.unit) {
                    UnpairedActivityLabels.Unit.SECOND -> R.string.home_activity_seconds
                    UnpairedActivityLabels.Unit.MINUTE -> R.string.home_activity_minutes
                    UnpairedActivityLabels.Unit.HOUR -> R.string.home_activity_hours
                    UnpairedActivityLabels.Unit.DAY -> R.string.home_activity_days
                    UnpairedActivityLabels.Unit.MONTH -> R.string.home_activity_months
                    UnpairedActivityLabels.Unit.YEAR -> R.string.home_activity_years
                }
                Text(
                    stringResource(
                        R.string.home_status_unpaired_recent,
                        UnpairedActivityLabels.count(unpairedCount),
                        stringResource(unit, age.amount),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("home_status_unpaired_recent"),
                )
            }
        }
    }
}

/** Only what is still missing, each row taking the owner straight to the exact system screen. */
@Composable
private fun NeedsAttentionCard(pending: List<ChecklistRowUi>) {
    Card(modifier = Modifier.fillMaxWidth().testTag("home_needs_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (pending.isEmpty()) {
                Text(stringResource(R.string.home_all_set), style = MaterialTheme.typography.titleMedium)
                return@Card
            }
            Text(stringResource(R.string.home_needs_title), style = MaterialTheme.typography.titleMedium)
            pending.forEach { row ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.label, style = MaterialTheme.typography.bodyLarge)
                    Text(row.hint, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = row.onClick, modifier = Modifier.fillMaxWidth().testTag(row.testTag)) {
                        Text(row.buttonLabel ?: "")
                    }
                }
                HorizontalDivider()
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
    onStep1Click: () -> Unit,
    onStep2Click: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_a11y_wizard_title), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("home_a11y_wizard_title"))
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
                done = false,
                labelTestTag = "home_a11y_wizard_step2_label",
                buttonTestTag = "home_a11y_wizard_step2_button",
                onClick = onStep2Click,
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

/** Index of the update item right above the Advanced section: hero, the activity feed (title + rows/empty), needs card, then the wizard when it is still shown, then the update card. */
private fun advancedItemIndex(wizardShown: Boolean, activityItems: Int): Int = 1 + activityItems + 1 + if (wizardShown) 1 else 0

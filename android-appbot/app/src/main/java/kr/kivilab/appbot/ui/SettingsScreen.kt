package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R
import kr.kivilab.appbot.UpdateManager

/** One named bearer token (step 7: identity) -- never the raw value kept any longer than shown. */
data class TokenUi(val token: String, val name: String)

/** One live session (this run only) under a named token -- see ClientSessions' own doc comment. */
data class SessionUi(
    val name: String,
    val clientInfo: String?,
    val toolCallCount: Int,
    val lastToolCallAtEpochMs: Long?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    chatGptPairingCode: String?,
    chatGptPairingSeconds: Long,
    onGenerateChatGptCode: () -> Unit,
    onRevokeChatGpt: () -> Unit,
    deviceBridgeState: String,
    deviceBridgeId: String,
    deviceBridgeError: String?,
    onDeviceBridgeToggle: (Boolean) -> Unit,
    onCopyDeviceBridgeKey: () -> Unit,
    endpoint: String,
    eventsEndpoint: String,
    tunnelUrl: String?,
    tunnelErrorText: String?,
    namedTunnelIsSet: Boolean,
    namedTunnelTokenSuffix: String,
    namedTunnelEnabled: Boolean,
    onNamedTunnelToggle: (Boolean) -> Unit,
    onSaveNamedTunnelToken: (String) -> Unit,
    onClearNamedTunnelToken: () -> Unit,
    tokens: List<TokenUi>,
    onCopyToken: (TokenUi) -> Unit,
    onAddToken: (name: String) -> Unit,
    onRevokeToken: (TokenUi) -> Unit,
    sessions: List<SessionUi>,
    skipAdEnabled: Boolean,
    skipAdPressCount: Int,
    onSkipAdToggle: (Boolean) -> Unit,
    installedVersionCode: Long,
    latestVersionCode: Long?,
    updateInstallPhase: UpdateManager.InstallPhase,
    updateDownloadPercent: Int,
    updateErrorText: String?,
    onInstallUpdate: () -> Unit,
    onRecheckUpdate: () -> Unit,
    statusJsonText: String,
    onCheckStatus: () -> Unit,
    onCopyStatus: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack, modifier = Modifier.testTag("settings_back_button")) {
                        Text(stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, top = padding.calculateTopPadding(), end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item { ConnectionInfoCard(endpoint, eventsEndpoint, tunnelUrl, tunnelErrorText) }
            item { ChatGptPairingCard(chatGptPairingCode, chatGptPairingSeconds, onGenerateChatGptCode, onRevokeChatGpt) }
            item { DeviceBridgeCard(deviceBridgeState, deviceBridgeId, deviceBridgeError, onDeviceBridgeToggle, onCopyDeviceBridgeKey) }
            item {
                NamedTunnelCard(
                    isSet = namedTunnelIsSet,
                    tokenSuffix = namedTunnelTokenSuffix,
                    enabled = namedTunnelEnabled,
                    onToggle = onNamedTunnelToggle,
                    onSaveToken = onSaveNamedTunnelToken,
                    onClearToken = onClearNamedTunnelToken,
                )
            }
            item { Text(stringResource(R.string.settings_tokens_title), style = MaterialTheme.typography.titleMedium) }
            items(tokens) { TokenCard(it, canRevoke = tokens.size > 1, onCopyToken, onRevokeToken) }
            item { AddTokenCard(onAddToken) }
            item { Text(stringResource(R.string.settings_sessions_title), style = MaterialTheme.typography.titleMedium) }
            if (sessions.isEmpty()) {
                item { Text(stringResource(R.string.settings_sessions_empty), style = MaterialTheme.typography.bodySmall) }
            } else {
                items(sessions) { SessionCard(it) }
            }
            item { Text(stringResource(R.string.settings_automations_title), style = MaterialTheme.typography.titleMedium) }
            item { SkipAdCard(skipAdEnabled, skipAdPressCount, onSkipAdToggle) }
            item {
                UpdateCard(
                    installedVersionCode = installedVersionCode,
                    latestVersionCode = latestVersionCode,
                    installPhase = updateInstallPhase,
                    downloadPercent = updateDownloadPercent,
                    errorText = updateErrorText,
                    onInstall = onInstallUpdate,
                    onRecheck = onRecheckUpdate,
                )
            }
            item {
                StatusCard(statusJsonText, onCheckStatus, onCopyStatus)
            }
        }
    }
}

@Composable
private fun DeviceBridgeCard(
    state: String,
    id: String,
    error: String?,
    onToggle: (Boolean) -> Unit,
    onCopyKey: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("device_bridge_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cloudflare 고정 연결", style = MaterialTheme.typography.titleMedium)
            Text("기기 ID: $id", modifier = Modifier.testTag("device_bridge_id"))
            Text("연결 상태: $state", modifier = Modifier.testTag("device_bridge_state"))
            error?.let { Text("연결 오류: $it", style = MaterialTheme.typography.bodySmall) }
            Text("고정 주소: https://wkappbot-mcp.kiexpert.workers.dev/mcp",
                 style = MaterialTheme.typography.bodySmall)
            Text("첫 연결: 아래 버튼으로 키를 복사한 뒤 GitHub Actions 비밀값 APPBOT_DEVICE_KEY에 등록하세요. 임시 터널과 별도 도메인은 필요 없습니다. 기기 키를 채팅에 붙여 넣지 마세요.",
                 style = MaterialTheme.typography.bodySmall)
            Button(onClick = onCopyKey, modifier = Modifier.testTag("device_bridge_copy_key")) {
                Text("기기 연결키 복사")
            }
            Button(onClick = { onToggle(state == "OFF" || state == "ERROR") },
                   modifier = Modifier.testTag("device_bridge_toggle")) {
                Text(if (state == "OFF" || state == "ERROR") "고정 연결 시작" else "고정 연결 중지")
            }
            Text("원격 접근은 이 버튼을 누른 후에만 시작하며 MCP 서버 중지 시 함께 종료됩니다.",
                 style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ChatGptPairingCard(
    code: String?,
    seconds: Long,
    onGenerate: () -> Unit,
    onRevoke: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("chatgpt_oauth_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("ChatGPT OAuth 연결", style = MaterialTheme.typography.titleMedium)
            Text("ChatGPT 웹에서 이 폰의 Cloudflare URL + /mcp를 등록한 후, 승인 화면이 열리면 이 폰에서 일회용 코드를 생성해 입력하세요. 화면 읽기와 터치, 입력 권한이 허용됩니다.",
                style = MaterialTheme.typography.bodySmall)
            if (code != null && seconds > 0) {
                SelectionContainer {
                    Text(code, style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("chatgpt_pairing_code"))
                }
                Text("유효 시간: $seconds 초 (한 번 사용하면 무효)", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onGenerate, modifier = Modifier.testTag("chatgpt_generate_code")) {
                    Text("승인 코드 생성")
                }
                TextButton(onClick = onRevoke, modifier = Modifier.testTag("chatgpt_revoke_oauth")) {
                    Text("ChatGPT 연결 폐기")
                }
            }
        }
    }
}

@Composable
private fun ConnectionInfoCard(endpoint: String, eventsEndpoint: String, tunnelUrl: String?, tunnelErrorText: String?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_connection_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.home_endpoint_title), style = MaterialTheme.typography.bodySmall)
            SelectionContainer { Text(endpoint, style = MaterialTheme.typography.bodyMedium) }
            Text(stringResource(R.string.settings_events_endpoint_title), style = MaterialTheme.typography.bodySmall)
            SelectionContainer { Text(eventsEndpoint, style = MaterialTheme.typography.bodyMedium) }
            if (tunnelUrl != null || tunnelErrorText != null) {
                HorizontalDivider()
                Text(stringResource(R.string.tunnel_title), style = MaterialTheme.typography.bodySmall)
                tunnelUrl?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodyMedium) } }
                tunnelErrorText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun NamedTunnelCard(
    isSet: Boolean,
    tokenSuffix: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onSaveToken: (String) -> Unit,
    onClearToken: () -> Unit,
) {
    var tokenInput by remember { mutableStateOf("") }
    var guideExpanded by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.settings_named_tunnel_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("settings_named_tunnel_switch"),
                )
            }
            Text(stringResource(R.string.settings_named_tunnel_hint), style = MaterialTheme.typography.bodySmall)
            if (isSet) {
                Text(
                    stringResource(R.string.settings_named_tunnel_set_status, tokenSuffix),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onClearToken, modifier = Modifier.testTag("settings_named_tunnel_clear_button")) {
                    Text(stringResource(R.string.settings_named_tunnel_clear_button))
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = { Text(stringResource(R.string.settings_named_tunnel_token_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (tokenInput.isNotBlank()) { onSaveToken(tokenInput); tokenInput = "" }
                        }),
                        modifier = Modifier.weight(1f).testTag("settings_named_tunnel_token_field"),
                    )
                    Button(
                        onClick = { if (tokenInput.isNotBlank()) { onSaveToken(tokenInput); tokenInput = "" } },
                        modifier = Modifier.testTag("settings_named_tunnel_save_button"),
                    ) {
                        Text(stringResource(R.string.settings_named_tunnel_save_button))
                    }
                }
            }
            TextButton(
                onClick = { guideExpanded = !guideExpanded },
                modifier = Modifier.testTag("settings_named_tunnel_guide_toggle"),
            ) {
                Text(stringResource(R.string.settings_named_tunnel_guide_title))
            }
            if (guideExpanded) {
                Text(stringResource(R.string.settings_named_tunnel_guide_steps), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun TokenCard(entry: TokenUi, canRevoke: Boolean, onCopyToken: (TokenUi) -> Unit, onRevokeToken: (TokenUi) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleMedium)
            SelectionContainer { Text(entry.token, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onCopyToken(entry) }, modifier = Modifier.testTag("token_copy_${entry.name}")) {
                    Text(stringResource(R.string.settings_token_copy))
                }
                if (canRevoke) {
                    TextButton(onClick = { onRevokeToken(entry) }, modifier = Modifier.testTag("token_revoke_${entry.name}")) {
                        Text(stringResource(R.string.settings_token_revoke))
                    }
                }
            }
        }
    }
}

@Composable
private fun AddTokenCard(onAddToken: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.settings_add_token_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) { onAddToken(name); name = "" } }),
                modifier = Modifier.weight(1f).testTag("settings_add_token_field"),
            )
            Button(
                onClick = { if (name.isNotBlank()) { onAddToken(name); name = "" } },
                modifier = Modifier.testTag("settings_add_token_button"),
            ) {
                Text(stringResource(R.string.settings_add_token_button))
            }
        }
    }
}

@Composable
private fun SessionCard(session: SessionUi) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(session.name, style = MaterialTheme.typography.titleMedium)
            session.clientInfo?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text(
                stringResource(R.string.settings_session_tool_calls, session.toolCallCount),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun SkipAdCard(enabled: Boolean, pressCount: Int, onToggle: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_skip_ad_label), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.settings_skip_ad_press_count, pressCount),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag("settings_skip_ad_switch"),
            )
        }
    }
}

@Composable
private fun UpdateCard(
    installedVersionCode: Long,
    latestVersionCode: Long?,
    installPhase: UpdateManager.InstallPhase,
    downloadPercent: Int,
    errorText: String?,
    onInstall: () -> Unit,
    onRecheck: () -> Unit,
) {
    val isNewer = latestVersionCode != null && latestVersionCode > installedVersionCode
    val busy = installPhase !in setOf(UpdateManager.InstallPhase.IDLE, UpdateManager.InstallPhase.ERROR, UpdateManager.InstallPhase.DONE, UpdateManager.InstallPhase.AWAITING_PERMISSION)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_update_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_update_installed, installedVersionCode),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                if (latestVersionCode != null) {
                    stringResource(R.string.settings_update_latest, latestVersionCode)
                } else {
                    stringResource(R.string.settings_update_latest_unknown)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            val phaseText = when (installPhase) {
                UpdateManager.InstallPhase.CHECKING -> stringResource(R.string.settings_update_checking)
                UpdateManager.InstallPhase.DOWNLOADING -> stringResource(R.string.settings_update_downloading, downloadPercent)
                UpdateManager.InstallPhase.VERIFYING -> stringResource(R.string.settings_update_verifying)
                UpdateManager.InstallPhase.AWAITING_PERMISSION -> stringResource(R.string.settings_update_awaiting_permission)
                UpdateManager.InstallPhase.AWAITING_CONFIRMATION -> stringResource(R.string.settings_update_awaiting_confirmation)
                UpdateManager.InstallPhase.DONE -> stringResource(R.string.settings_update_done)
                UpdateManager.InstallPhase.ERROR -> errorText?.let { stringResource(R.string.home_update_error_prefix, it) }
                UpdateManager.InstallPhase.IDLE -> null
            }
            phaseText?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("settings_update_phase_text"))
            }
            if (installPhase == UpdateManager.InstallPhase.DOWNLOADING) {
                LinearProgressIndicator(
                    progress = { downloadPercent / 100f },
                    modifier = Modifier.fillMaxWidth().testTag("settings_update_progress"),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onInstall,
                    enabled = !busy,
                    modifier = Modifier.testTag("settings_update_install_button"),
                ) {
                    Text(
                        if (isNewer) stringResource(R.string.settings_update_install_button)
                        else stringResource(R.string.settings_update_reinstall_button),
                    )
                }
                if (!isNewer) {
                    TextButton(onClick = onRecheck, modifier = Modifier.testTag("settings_update_recheck_link")) {
                        Text(stringResource(R.string.settings_update_recheck_link))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(statusJsonText: String, onCheckStatus: () -> Unit, onCopyStatus: () -> Unit) {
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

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.CoreHost
import kr.kivilab.appbot.CoreCommandGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R
import kr.kivilab.appbot.UpdateManager
import kr.kivilab.appbot.VisibleWindows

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
    onOpenAiNotifications: () -> Unit,
    chatGptPairingCode: String?,
    chatGptPairingSeconds: Long,
    onGenerateChatGptCode: () -> Unit,
    onRevokeChatGpt: () -> Unit,
    deviceBridgeEnabled: Boolean,
    deviceBridgeState: String,
    deviceBridgeId: String,
    deviceBridgeError: String?,
    onDeviceBridgeToggle: (Boolean) -> Unit,
    onCopyDeviceBridgeKey: () -> Unit,
    endpoint: String,
    eventsEndpoint: String,
    tokens: List<TokenUi>,
    onCopyToken: (TokenUi) -> Unit,
    onAddToken: (name: String) -> Unit,
    onRevokeToken: (TokenUi) -> Unit,
    onRotateToken: (TokenUi) -> Unit,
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
) {
    val inspectLab = kr.kivilab.appbot.DeviceChecks.isDebugBuild(LocalContext.current)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                actions = {
                    TextButton(onClick = onOpenAiNotifications, modifier = Modifier.testTag("settings_ai_notifications_button")) {
                        Text(stringResource(R.string.ai_notify_title))
                    }
                },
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
            item { ConnectionInfoCard(endpoint, eventsEndpoint) }
            if (android.os.Build.VERSION.SDK_INT >= 34) item { WindowCaptureCard() }
            item { CoreCard() }
            item { ChatGptPairingCard(chatGptPairingCode, chatGptPairingSeconds, onGenerateChatGptCode, onRevokeChatGpt) }
            if (inspectLab) item { WindowInspectLab() }
            item { DeviceBridgeCard(deviceBridgeEnabled, deviceBridgeState, deviceBridgeId, deviceBridgeError, onDeviceBridgeToggle, onCopyDeviceBridgeKey) }
            item { Text(stringResource(R.string.settings_tokens_title), style = MaterialTheme.typography.titleMedium) }
            items(tokens) { TokenCard(it, canRevoke = tokens.size > 1, onCopyToken, onRevokeToken, onRotateToken) }
            item { AddTokenCard(onAddToken) }
            item { Text(stringResource(R.string.settings_sessions_title), style = MaterialTheme.typography.titleMedium) }
            if (sessions.isEmpty()) {
                item { Text(stringResource(R.string.settings_sessions_empty), style = MaterialTheme.typography.bodySmall) }
            } else {
                items(sessions) { SessionCard(it) }
            }
            item { Text(stringResource(R.string.settings_automations_title), style = MaterialTheme.typography.titleMedium) }
            item {
                VideoAdCard(
                    skipEnabled = skipAdEnabled,
                    skipPressCount = skipAdPressCount,
                    onSkipToggle = onSkipAdToggle,
                )
            }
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
            item { OwnerGitDisconnectLink() }
        }
    }
}

@Composable
private fun OwnerGitDisconnectLink() {
    if (!kr.kivilab.appbot.BuildConfig.OWNER_GIT_RELEASE) return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var revoked by remember { mutableStateOf(false) }
    TextButton(enabled = !revoked, onClick = {
        scope.launch {
            revoked = withContext(Dispatchers.IO) {
                runCatching { kr.kivilab.appbot.OwnerGitWorkspace.revoke(ctx.applicationContext) }.getOrDefault(false)
            }
        }
    }) { Text(if (revoked) "GitHub 연결을 해제했어요" else "GitHub 연결 해제") }
}

@Composable
private fun DeviceBridgeCard(
    enabled: Boolean,
    state: String,
    id: String,
    error: String?,
    onToggle: (Boolean) -> Unit,
    onCopyKey: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("device_bridge_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cloudflare 고정 연결", style = MaterialTheme.typography.titleMedium)
            Text("기기 ID (device ID): $id", modifier = Modifier.testTag("device_bridge_id"))
            Text("고정 연결: ${if (enabled) "유지" else "꺼짐"} / 상태: $state", modifier = Modifier.testTag("device_bridge_state"))
            error?.let { Text("연결 오류: $it", style = MaterialTheme.typography.bodySmall) }
            Text("고정 주소: https://wkappbot-mcp.kiexpert.workers.dev/mcp",
                 style = MaterialTheme.typography.bodySmall)
            Text("첫 연결: 아래 버튼으로 키를 복사한 뒤 GitHub Actions 비밀값 APPBOT_DEVICE_KEY에 등록하세요. 임시 터널과 별도 도메인은 필요 없습니다. 기기 키를 채팅에 붙여 넣지 마세요.",
                 style = MaterialTheme.typography.bodySmall)
            Button(onClick = onCopyKey, modifier = Modifier.testTag("device_bridge_copy_key")) {
                Text("기기 연결키 복사")
            }
            Button(onClick = { onToggle(!enabled) },
                   modifier = Modifier.testTag("device_bridge_toggle")) {
                Text(if (enabled) "고정 연결 중지" else "고정 연결 시작")
            }
            Text("원격 연결은 명시적으로 켠 경우에만 업데이트 후 다시 연결됩니다. MCP 서버 중지 시 자동 복원도 해제됩니다.",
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
            Text("ChatGPT 웹에서 이 폰의 Cloudflare URL + /mcp를 등록한 후, 승인 화면이 열리면 이 폰에서 페어링 코드(pairing code)를 생성해 입력하세요. 화면 읽기와 터치, 입력 권한이 허용됩니다.",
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
                    Text("페어링 코드 생성 (pairing code)")
                }
                TextButton(onClick = onRevoke, modifier = Modifier.testTag("chatgpt_revoke_oauth")) {
                    Text("ChatGPT 연결 폐기")
                }
            }
        }
    }
}

@Composable
private fun ConnectionInfoCard(endpoint: String, eventsEndpoint: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_connection_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.home_endpoint_title), style = MaterialTheme.typography.bodySmall)
            SelectionContainer { Text(endpoint, style = MaterialTheme.typography.bodyMedium) }
            Text(stringResource(R.string.settings_events_endpoint_title), style = MaterialTheme.typography.bodySmall)
            SelectionContainer { Text(eventsEndpoint, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun TokenCard(entry: TokenUi, canRevoke: Boolean, onCopyToken: (TokenUi) -> Unit,
                      onRevokeToken: (TokenUi) -> Unit, onRotateToken: (TokenUi) -> Unit) {
    var confirmRotate by remember(entry.token) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleMedium)
            SelectionContainer { Text(entry.token, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onCopyToken(entry) }, modifier = Modifier.testTag("token_copy_${entry.name}")) {
                    Text(stringResource(R.string.settings_token_copy))
                }
                TextButton(onClick = { confirmRotate = true }, modifier = Modifier.testTag("token_rotate_${entry.name}")) {
                    Text(stringResource(R.string.ai_pairing_rotate))
                }
                if (canRevoke) {
                    TextButton(onClick = { onRevokeToken(entry) }, modifier = Modifier.testTag("token_revoke_${entry.name}")) {
                        Text(stringResource(R.string.settings_token_revoke))
                    }
                }
            }
            if (confirmRotate) {
                Text(stringResource(R.string.ai_pairing_rotate_detail))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { confirmRotate = false; onRotateToken(entry) },
                        modifier = Modifier.testTag("token_rotate_confirm_${entry.name}")) {
                        Text(stringResource(R.string.ai_pairing_rotate))
                    }
                    TextButton(onClick = { confirmRotate = false }) {
                        Text(stringResource(android.R.string.cancel))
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
private fun VideoAdCard(
    skipEnabled: Boolean,
    skipPressCount: Int,
    onSkipToggle: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_video_ad_card")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.settings_skip_ad_label), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.settings_skip_ad_summary), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.settings_skip_ad_press_count, skipPressCount),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = skipEnabled,
                onCheckedChange = onSkipToggle,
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

/** Show the live guarded version without a developer action; keep the signed-update control. */
@Composable
private fun CoreCard() {
    val ctx = LocalContext.current.applicationContext
    var version by remember(ctx) { mutableStateOf<String?>(null) }
    var loading by remember(ctx) { mutableStateOf(true) }
    var checking by remember(ctx) { mutableStateOf(false) }
    var updateOutcome by remember(ctx) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(ctx) {
        version = withContext(Dispatchers.IO) { CoreCommandGate.readVersion(ctx) }
        loading = false
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_core_title), style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    loading -> stringResource(R.string.settings_core_loading)
                    version != null -> stringResource(R.string.settings_core_running, version.orEmpty())
                    else -> stringResource(R.string.settings_core_unavailable)
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("core_versions_text"),
            )
            Button(
                enabled = !loading && !checking,
                onClick = {
                    checking = true
                    updateOutcome = null
                    scope.launch {
                        try {
                            val (outcome, activeVersion) = withContext(Dispatchers.IO) {
                                val result = CoreHost.checkNow(ctx, null, null)
                                result.optString("outcome") to CoreCommandGate.readVersion(ctx)
                            }
                            version = activeVersion
                            updateOutcome = outcome
                        } finally { checking = false }
                    }
                },
                modifier = Modifier.testTag("core_check_button"),
            ) { Text(stringResource(R.string.settings_core_check_button)) }
            val updateMessage = if (checking) R.string.settings_core_checking else when (updateOutcome) {
                "switched" -> R.string.settings_core_updated
                "uptodate" -> R.string.settings_core_no_update
                null -> null
                else -> R.string.settings_core_update_unavailable
            }
            updateMessage?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun WindowCaptureCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(VisibleWindows.captureEnabled(ctx)) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("MCP 창 캡처 허용")
                Switch(checked = enabled, onCheckedChange = {
                    VisibleWindows.setCaptureEnabled(ctx, it)
                    enabled = it
                }, modifier = Modifier.testTag("settings_window_capture_switch"))
            }
            Text("Android가 허용한 앱 창만 캡처합니다. 보호 화면이나 비밀번호 입력칸이 감지되면 거부합니다.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

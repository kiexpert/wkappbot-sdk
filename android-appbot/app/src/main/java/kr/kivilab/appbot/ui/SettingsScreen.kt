package kr.kivilab.appbot.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.CoreHost
import kr.kivilab.appbot.CoreCommandGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R
import kr.kivilab.appbot.MediaCodecPcmProbe
import kr.kivilab.appbot.UpdateManager
import kr.kivilab.appbot.WindowCapture

/** One named bearer token (step 7: identity) -- never the raw value kept any longer than shown. */
data class TokenUi(val id: String, val name: String, val secret: String?, val ownerWrite: Boolean = false)

/** One live session (this run only) under a named token -- see ClientSessions' own doc comment. */
data class SessionUi(
    val name: String,
    val clientInfo: String?,
    val toolCallCount: Int,
    val lastToolCallAtEpochMs: Long?,
)

/**
 * The technical detail the old Settings screen held, now inline on Home under "고급 설정" (owner 2026-12-18: one screen only).
 * Every control keeps its testTag. The update card moved to Home itself (see [UpdateCard]).
 */
fun androidx.compose.foundation.lazy.LazyListScope.settingsItems(
    onOpenAiNotifications: () -> Unit,
    chatGptPairingCode: String?,
    chatGptPairingSeconds: Long,
    onGenerateChatGptCode: () -> Unit,
    onCopyChatGptCode: () -> Unit,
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
    onRevokeOwnerWrite: (TokenUi) -> Unit,
    sessions: List<SessionUi>,
    skipAdEnabled: Boolean,
    skipAdPressCount: Int,
    onSkipAdToggle: (Boolean) -> Unit,

) {
            item {
                TextButton(onClick = onOpenAiNotifications, modifier = Modifier.testTag("settings_ai_notifications_button")) {
                    Text(stringResource(R.string.ai_notify_title))
                }
            }
            item { ConnectionInfoCard(endpoint, eventsEndpoint) }
            item { CoreCard() }
            item { PcmProbeCard() }
            item { ChatGptPairingCard(chatGptPairingCode, chatGptPairingSeconds, onGenerateChatGptCode, onCopyChatGptCode, onRevokeChatGpt) }
            item { DeviceBridgeCard(deviceBridgeEnabled, deviceBridgeState, deviceBridgeId, deviceBridgeError, onDeviceBridgeToggle, onCopyDeviceBridgeKey) }
            item { Text(stringResource(R.string.settings_tokens_title), style = MaterialTheme.typography.titleMedium) }
            items(tokens) { TokenCard(it, canRevoke = tokens.size > 1, onCopyToken, onRevokeToken, onRotateToken, onRevokeOwnerWrite) }
            item { AddTokenCard(onAddToken) }
            item { Text(stringResource(R.string.settings_sessions_title), style = MaterialTheme.typography.titleMedium) }
            if (sessions.isEmpty()) {
                item { Text(stringResource(R.string.settings_sessions_empty), style = MaterialTheme.typography.bodySmall) }
            } else {
                items(sessions) { SessionCard(it) }
            }
            item { SessionRecordsCard() }
            item { Text(stringResource(R.string.settings_automations_title), style = MaterialTheme.typography.titleMedium) }
            item {
                VideoAdCard(
                    skipEnabled = skipAdEnabled,
                    skipPressCount = skipAdPressCount,
                    onSkipToggle = onSkipAdToggle,
                )
            }
            item { Text(stringResource(R.string.settings_devtools_title), style = MaterialTheme.typography.titleMedium) }
            item { SkillsLockPairingCard() }
            item { AiBellNudgeCard() }
            item { WkadbCard() }
            item { RuntimeCard() }
            item { DictationClipRingCard() }
            if (android.os.Build.VERSION.SDK_INT >= 34) item { WindowCaptureCard() }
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatGptPairingCard(
    code: String?,
    seconds: Long,
    onGenerate: () -> Unit,
    onCopy: () -> Unit,
    onRevoke: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("chatgpt_oauth_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("ChatGPT OAuth 연결", style = MaterialTheme.typography.titleMedium)
            Text("ChatGPT 웹에서 이 폰의 Cloudflare URL + /mcp를 등록한 후, 승인 화면이 열리면 이 폰에서 페어링 코드(pairing code)를 생성해 입력하세요. 화면 읽기와 터치, 입력 권한이 허용됩니다.",
                style = MaterialTheme.typography.bodySmall)
            if (code != null && seconds > 0) {
                // The code appears above the button that made it: with the card's top scrolled off, only "copy" was on screen.
                val codeView = remember { BringIntoViewRequester() }
                LaunchedEffect(code) {
                    withFrameNanos { }  // the new row is placed after this frame
                    codeView.bringIntoView()
                }
                Text(code, style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.bringIntoViewRequester(codeView).testTag("chatgpt_pairing_code"))
                Button(onClick = onCopy, modifier = Modifier.testTag("chatgpt_copy_code")) { Text("코드 복사") }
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
                      onRevokeToken: (TokenUi) -> Unit, onRotateToken: (TokenUi) -> Unit, onRevokeOwnerWrite: (TokenUi) -> Unit) {
    var confirmRotate by remember(entry.id) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleMedium)
            val secret = entry.secret
            if (secret != null) SelectionContainer { Text(secret, style = MaterialTheme.typography.bodyMedium) }
            Text(stringResource(if (secret != null) R.string.settings_token_shown_once else R.string.settings_token_hidden),
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onCopyToken(entry) }, enabled = entry.secret != null, modifier = Modifier.testTag("token_copy_${entry.name}")) {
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
            if (entry.ownerWrite) {
                Text(stringResource(R.string.settings_token_owner_write), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { onRevokeOwnerWrite(entry) }, modifier = Modifier.testTag("token_owner_write_revoke_${entry.name}")) {
                    Text(stringResource(R.string.settings_token_owner_write_revoke))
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
internal fun UpdateCard(
    installedVersionCode: Long,
    latestVersionCode: Long?,
    installPhase: UpdateManager.InstallPhase,
    downloadPercent: Int,
    errorText: String?,
    onInstall: () -> Unit,
    onRecheck: () -> Unit,
    mcpInstallEnabled: Boolean,
    onMcpInstallChanged: (Boolean) -> Unit,
) {
    val isNewer = latestVersionCode != null && latestVersionCode > installedVersionCode
    val busy = installPhase !in setOf(UpdateManager.InstallPhase.IDLE, UpdateManager.InstallPhase.ERROR, UpdateManager.InstallPhase.DONE, UpdateManager.InstallPhase.AWAITING_PERMISSION, UpdateManager.InstallPhase.AWAITING_CONFIRMATION)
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
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("MCP 업데이트 요청 허용", modifier = Modifier.weight(1f))
                Switch(checked = mcpInstallEnabled, onCheckedChange = onMcpInstallChanged,
                    modifier = Modifier.testTag("settings_mcp_update_switch"))
            }
            Text("서명된 앱 업데이트만 준비하며, 설치는 휴대폰에서 확인합니다.", style = MaterialTheme.typography.bodySmall)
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

/** The only place the single-window capture opt-in is set (default off). */
@Composable
private fun WindowCaptureCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(WindowCapture.enabled(ctx)) }
    var notice by remember { mutableStateOf<String?>(null) }
    var askedAt by rememberSaveable { mutableStateOf<Long?>(null) }
    val ownerLock = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        notice = WindowCapture.enableAfterOwnerLock(ctx, askedAt, result.resultCode == Activity.RESULT_OK)?.message
        askedAt = null
        enabled = WindowCapture.enabled(ctx)
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("MCP 창 캡처 허용", modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { on ->
                    if (!on) {
                        WindowCapture.disable(ctx)
                        enabled = false
                        notice = null
                    } else {
                        val blocked = WindowCapture.enableBlocked(ctx)
                        notice = blocked?.message
                        if (blocked == null) WindowCapture.ownerLockIntent(ctx)?.let {
                            askedAt = WindowCapture.generation(ctx)
                            ownerLock.launch(it)
                        }
                    }
                }, modifier = Modifier.testTag("settings_window_capture_switch"))
            }
            Text("켜면 AI가 다른 창에 가려진 앱 창의 내용도 캡처할 수 있어요. 보호 화면, 비밀번호 입력칸, 민감 정보가 감지되면 거부합니다.",
                style = MaterialTheme.typography.bodySmall)
            Text("켤 때는 휴대폰 잠금 확인이 필요해요.", style = MaterialTheme.typography.bodySmall)
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("settings_window_capture_notice")) }
        }
    }
}

/** Owner boundary for the app-private dictation clip ring: newest clips, total size and one full delete. */
@Composable
private fun DictationClipRingCard() {
    val ctx = LocalContext.current.applicationContext
    var summary by remember { mutableStateOf<DictationClipSummary?>(null) }
    var clips by remember { mutableStateOf<List<DictationClipMeta>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val store = AndroidDictationClipRing.open(ctx)
                store?.summary() to store?.entries()?.takeLast(5)?.reversed().orEmpty()
            }.getOrNull()
        }
        summary = loaded?.first
        clips = loaded?.second ?: emptyList()
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("속기 최근 문장 오디오 (폰 로컬)", style = MaterialTheme.typography.titleMedium)
            val s = summary
            Text(
                if (s == null) "목록을 읽는 중…"
                else "문장 ${s.count}개 / 최대 ${s.max}개 · ${s.totalBytes / 1024} KB · 폰 안에만 보관하고 밖으로 보내지 않아요",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("settings_clip_ring_summary"),
            )
            if (s != null && (s.skippedFiller > 0 || s.skippedNonspeech > 0)) {
                Text(
                    "제외됨: 추임새 ${s.skippedFiller}개 · 코골이/비발화 ${s.skippedNonspeech}개",
                    style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    modifier = Modifier.testTag("settings_clip_ring_skipped"),
                )
            }
            clips.forEach { clip ->
                val time = remember(clip.atMs) {
                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(clip.atMs))
                }
                val size = if (clip.bytes < 1024) "${clip.bytes} B" else "${clip.bytes / 1024} KB"
                Text(
                    "$time · ${clip.durationMs / 1000.0}초 · ${clip.format.uppercase()} · $size · ${clip.text.replace('\n', ' ').take(40)}",
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.testTag("settings_clip_ring_row"),
                )
            }
            Text("최근 100문장의 실제 소리만 잘라 보관해요. 모두 폰 안에만 있고 AI 도구로 오디오를 내보내지 않아요.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(
                onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            withContext(Dispatchers.IO) { AndroidDictationClipRing.deleteAll(ctx) }
                            busy = false
                            reload++
                        }
                    }
                },
                enabled = !busy && (s?.count ?: 0) > 0,
                modifier = Modifier.testTag("settings_clip_ring_delete_all"),
            ) { Text("전체 삭제") }
        }
    }
}

/** The only place the on-device PCM probe opt-in is set (default off). No tool can turn it on. */
@Composable
private fun PcmProbeCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(MediaCodecPcmProbe.ownerEnabled(ctx)) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("통화녹음 PCM 분석 (온디바이스)", modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { on ->
                    MediaCodecPcmProbe.setOwnerEnabled(ctx, on)
                    enabled = on
                }, modifier = Modifier.testTag("settings_pcm_probe_switch"))
            }
            Text("켜면 AI가 이 폰의 오디오 파일을 읽기 전용으로 디코딩해 길이·음량·음절 리듬·Rank15 요약 숫자만 볼 수 있어요. 파일명·전화번호·원음은 응답에도 로그에도 남기지 않고 폰 밖으로 보내지 않아요.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

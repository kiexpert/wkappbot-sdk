package kr.kivilab.appbot.ui

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.DeviceChecks
import kr.kivilab.appbot.McpServer

private tailrec fun Context.findDictationOwner(): ComponentActivity? =
    if (this is ComponentActivity) this else if (this is ContextWrapper && baseContext !== this)
        baseContext.findDictationOwner() else null

@Composable
internal fun DictationCanaryControls(compact: Boolean = false) {
    if (!BuildConfig.OFFLINE_DICTATION) return
    if (!McpServer.offlineDictationEngineAvailable()) {
        if (!compact) Text("이 기기에서는 받아쓰기 엔진을 사용할 수 없어요.")
        return
    }
    val owner = LocalContext.current.findDictationOwner() ?: return
    var phase by remember { mutableStateOf(DictationForegroundGate.Phase.OFF) }
    var status by remember { mutableStateOf("") }
    var backlog by remember { mutableStateOf(DictationBacklogMonitor.Level.KEEPING_UP) }
    var whisperPhase by remember { mutableStateOf(ExplicitWhisperWindow.Phase.IDLE) }
    var pendingPermissionRevision by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(owner) {
        while (true) {
            val previous = phase
            phase = McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF
            if (previous == DictationForegroundGate.Phase.STARTING && phase == DictationForegroundGate.Phase.OFF) {
                status = "마이크 또는 모델 준비에 실패했어요."
            }
            backlog = DictationBacklog.level
            whisperPhase = McpServer.instance?.whisperWindowView()?.phase ?: ExplicitWhisperWindow.Phase.IDLE
            delay(250)
        }
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingPermissionRevision
        pendingPermissionRevision = null
        if (request == DictationAutoStartup.revision) {
            if (granted) {
                status = ""
                DictationAutoStartup.setEnabled(owner, true)
            } else status = "마이크를 사용하지 않았어요."
        }
    }
    val enabled = DictationAutoStartup.enabled(owner)
    val setup = DictationAutoStartup.setup
    val preparing = setup == DictationAutoStartup.Setup.MODELS || setup == DictationAutoStartup.Setup.CONNECTION
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (!compact) {
            Text("오프라인 받아쓰기", style = MaterialTheme.typography.titleMedium)
            Text("켜면 필요한 모델(약 ${DictationCanaryModels.downloadMegabytes}MB)을 한 번 받습니다. 이후 앱봇을 열면 받아쓰기가 자동 시작돼요. 녹음은 저장하거나 전송하지 않아요.")
        }
        when (phase) {
            DictationForegroundGate.Phase.ACTIVE -> Text("받아쓰는 중")
            DictationForegroundGate.Phase.STARTING -> Text("마이크와 모델 준비 중")
            DictationForegroundGate.Phase.STOPPING -> Text("받아쓰기 중지 중")
            DictationForegroundGate.Phase.OFF -> when (setup) {
                DictationAutoStartup.Setup.MODELS -> Text("받아쓰기 모델 준비 중")
                DictationAutoStartup.Setup.CONNECTION -> Text("받아쓰기 연결 준비 중")
                DictationAutoStartup.Setup.FAILED_MODEL -> Text("모델을 받지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요.")
                DictationAutoStartup.Setup.FAILED_START -> Text("받아쓰기를 시작하지 못했어요. 앱봇 연결과 권한을 확인해 주세요.")
                else -> Unit
            }
        }
        if (phase == DictationForegroundGate.Phase.ACTIVE) {
            val ready = whisperPhase in setOf(ExplicitWhisperWindow.Phase.IDLE,ExplicitWhisperWindow.Phase.REVIEW_READY,ExplicitWhisperWindow.Phase.DISCARDED)
            val label = when (whisperPhase) {
                ExplicitWhisperWindow.Phase.WAITING -> "속삭속기 · 새 입력 준비 중"
                ExplicitWhisperWindow.Phase.CAPTURING -> "지금 5초간 속삭이세요"
                ExplicitWhisperWindow.Phase.DECODING -> "속삭속기 · 인식 중"
                ExplicitWhisperWindow.Phase.REVIEW_READY -> "속삭속기 · 검토 저장됨 · 다시 5초"
                ExplicitWhisperWindow.Phase.DISCARDED -> "속삭속기 · 다시 시도"
                else -> "속삭속기 5초"
            }
            TextButton(enabled = ready, onClick = {
                if (McpServer.instance?.requestWhisperWindow(owner) == true)
                    whisperPhase = ExplicitWhisperWindow.Phase.WAITING
                else status = "현재 마이크 상태를 확인해 주세요."
            }) { Text(label) }
        }
        // Never drop speech silently: "lost" stays on screen after Stop, until the next session.
        when (backlog) {
            DictationBacklogMonitor.Level.LOST ->
                Text("받아쓰기가 너무 밀려 일부 음성이 빠졌어요.", color = MaterialTheme.colorScheme.error)
            DictationBacklogMonitor.Level.BEHIND -> if (phase == DictationForegroundGate.Phase.ACTIVE)
                Text("받아쓰기가 밀리고 있어요. 잠시 천천히 말해 주세요.")
            DictationBacklogMonitor.Level.KEEPING_UP -> Unit
        }
        if (enabled || phase != DictationForegroundGate.Phase.OFF) {
            TextButton(
                enabled = phase != DictationForegroundGate.Phase.STOPPING,
                onClick = { status = ""; DictationAutoStartup.stop(owner) },
            ) { Text("받아쓰기 중지") }
        }
        if (!preparing && phase == DictationForegroundGate.Phase.OFF) {
            TextButton(enabled = pendingPermissionRevision == null, onClick = {
                status = ""
                if (!DeviceChecks.hasNotificationPermission(owner)) {
                    status = "받아쓰기 상태와 중지를 표시하려면 기존 앱봇 알림을 허용해 주세요."
                } else if (owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingPermissionRevision = DictationAutoStartup.revision
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    DictationAutoStartup.setEnabled(owner, true)
                }
            }) { Text(if (enabled) "받아쓰기 다시 시작" else "자동 받아쓰기 켜기") }
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}

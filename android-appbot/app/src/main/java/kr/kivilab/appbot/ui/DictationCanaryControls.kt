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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.DeviceChecks
import kr.kivilab.appbot.McpServer

private tailrec fun Context.findDictationOwner(): ComponentActivity? =
    if (this is ComponentActivity) this else if (this is ContextWrapper && baseContext !== this)
        baseContext.findDictationOwner() else null

@Composable
internal fun DictationCanaryControls(compact: Boolean = false, timelineStatus: Boolean = false, showStop: Boolean = false, showGuideState: Boolean = false) {
    if (!BuildConfig.OFFLINE_DICTATION) return
    if (!McpServer.offlineDictationEngineAvailable()) {
        if (!compact || showGuideState) Text("이 기기에서는 받아쓰기 엔진을 사용할 수 없어요.")
        return
    }
    val owner = LocalContext.current.findDictationOwner() ?: return
    var phase by remember { mutableStateOf(DictationForegroundGate.Phase.OFF) }
    var status by remember { mutableStateOf("") }
    var backlog by remember { mutableStateOf(DictationBacklogMonitor.Level.KEEPING_UP) }
    var acousticCandidates by remember { mutableStateOf(0) }
    var stereoMode by remember { mutableStateOf<DictationStereoTrial.Mode?>(null) }
    var pendingPermissionRevision by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(owner) {
        while (true) {
            val previous = phase
            phase = McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF
            if (previous == DictationForegroundGate.Phase.STARTING && phase == DictationForegroundGate.Phase.OFF) {
                status = "마이크 또는 모델 준비에 실패했어요."
            }
            backlog = DictationBacklog.level
            acousticCandidates = WhisperReviewStore.current.candidateCount()
            stereoMode = McpServer.instance?.dictationStereoMode()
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
    val captureControl: @Composable () -> Unit = {
        DictationCaptureStopControl(showStop, phase, preparing, enabled, showGuideState) {
            status = ""; DictationAutoStartup.stop(owner)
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
    }
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        if (!compact) {
            Text("오프라인 받아쓰기", style = MaterialTheme.typography.titleMedium)
            Text("켜면 필요한 모델(약 ${DictationCanaryModels.downloadMegabytes}MB)을 한 번 받습니다. 이후 앱봇을 열면 받아쓰기가 자동 시작돼요. 음성 파일은 저장하거나 전송하지 않아요.")
        }
        if (showGuideState) {
            DictationGuideStateLabel(phase, backlog, captureControl)
            if (phase == DictationForegroundGate.Phase.OFF && !enabled && !preparing)
                Text("동의 후 모델을 자동으로 준비하고 앱을 열면 시작해요", style = MaterialTheme.typography.labelMedium)
        }
        if ((!showGuideState || phase == DictationForegroundGate.Phase.OFF) &&
            (compact || !timelineStatus || phase == DictationForegroundGate.Phase.OFF)) when (phase) {
            DictationForegroundGate.Phase.ACTIVE -> Text("받아쓰는 중 · 자동 음향 분석" +
                if (acousticCandidates > 0) " · 약한 음향 단서 ${acousticCandidates}회" else "",
                style = MaterialTheme.typography.labelMedium)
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
        // Routine capture/decoder pressure is one current technical state, never
        // a transcript warning. A latched loss remains visible even after Stop.
        if (!showGuideState) DictationQueueStateLabel(phase, backlog)
        stereoMode?.let { DictationCaptureRouteLabel(it) }
        if (showGuideState && phase == DictationForegroundGate.Phase.ACTIVE && stereoMode == null)
            Text("현재 입력: 경로 미확정", style = MaterialTheme.typography.labelMedium)
        if (!showGuideState) captureControl()
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}


/** In the compact Guide, preparation can be cancelled before mic activation. */
@Composable
internal fun DictationCaptureStopControl(showStop: Boolean, phase: DictationForegroundGate.Phase,
    preparing: Boolean, enabled: Boolean, guide: Boolean, onStop: () -> Unit) {
    val off = phase == DictationForegroundGate.Phase.OFF
    if (!DictationStartupPolicy.showStop(showStop, off, preparing, enabled, guide)) return
    val pending = off && preparing
    TextButton(enabled = phase != DictationForegroundGate.Phase.STOPPING, onClick = onStop,
        modifier = Modifier.testTag(if (pending) "dictation_cancel_preparation" else "dictation_stop_capture")) {
        Text(if (pending) "준비 취소" else "받아쓰기 중지")
    }
}

@Composable
internal fun DictationCaptureRouteLabel(mode: DictationStereoTrial.Mode) {
    Text(mode.displayKorean(), modifier = androidx.compose.ui.Modifier.testTag("dictation_capture_route_status"),
        style = MaterialTheme.typography.labelMedium)
}


/** Current authorized lifecycle/pressure, not archived phase events or model promises. */
@Composable
internal fun DictationGuideStateLabel(phase: DictationForegroundGate.Phase, backlog: DictationBacklogMonitor.Level,
    control: @Composable () -> Unit = {}) {
    val label = when (phase) {
        DictationForegroundGate.Phase.OFF -> "마이크 비활성"
        DictationForegroundGate.Phase.STARTING -> "마이크와 모델 준비 중"
        DictationForegroundGate.Phase.ACTIVE -> "마이크 활성 · 모델 준비됨"
        DictationForegroundGate.Phase.STOPPING -> "받아쓰기 중지 중"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f).testTag("dictation_guide_current_state"),
            style = MaterialTheme.typography.labelMedium)
        control()
    }
    DictationQueueStateLabel(phase, backlog)
}

@Composable
internal fun DictationQueueStateLabel(phase: DictationForegroundGate.Phase, backlog: DictationBacklogMonitor.Level) {
    DictationQueuePresentation.label(backlog, phase == DictationForegroundGate.Phase.ACTIVE)?.let { label ->
        Text(label, modifier = Modifier.testTag("dictation_guide_queue_state"),
            color = if (backlog == DictationBacklogMonitor.Level.LOST) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium)
    }
}

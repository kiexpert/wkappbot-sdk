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
import androidx.compose.ui.Modifier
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

/**
 * Dictation screen controls (owner direction 2027-01-02): no switch or display toggle
 * remains, and only the shorthand stream plus the mandatory capture buttons and the
 * microphone/permission guidance are drawn. Queue/route labels, weak-signal counters,
 * the speaker-model download row and routine phase phrases were removed.
 */
@Composable
internal fun DictationCanaryControls(compact: Boolean = false, timelineStatus: Boolean = false, showStop: Boolean = false, showGuideState: Boolean = false, guideTitle: String? = null) {
    if (!BuildConfig.OFFLINE_DICTATION) return
    if (!McpServer.offlineDictationEngineAvailable()) {
        if (showGuideState && guideTitle != null) Text(guideTitle, style = MaterialTheme.typography.titleLarge)
        if (!compact || showGuideState) Text("이 기기에서는 속삭속기 엔진을 사용할 수 없어요.")
        return
    }
    val owner = LocalContext.current.findDictationOwner() ?: return
    var phase by remember { mutableStateOf(DictationForegroundGate.Phase.OFF) }
    var status by remember { mutableStateOf("") }
    // Only used to surface a real capture failure; the route name itself is not drawn.
    var stereoMode by remember { mutableStateOf<DictationStereoTrial.Mode?>(null) }
    var pendingPermissionRevision by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(owner) {
        while (true) {
            val previous = phase
            phase = McpServer.instance?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF
            if (previous == DictationForegroundGate.Phase.STARTING && phase == DictationForegroundGate.Phase.OFF) {
                status = "마이크 준비에 실패했어요."
            }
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
                    status = "속삭속기 상태와 중지를 표시하려면 기존 앱봇 알림을 허용해 주세요."
                } else if (owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingPermissionRevision = DictationAutoStartup.revision
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    DictationAutoStartup.setEnabled(owner, true)
                }
            }) { Text(if (enabled) "속삭속기 다시 시작" else "자동 속삭속기 켜기") }
        }
    }
    val preparation = when (setup) {
        DictationAutoStartup.Setup.MODELS -> "모델 준비 중"
        DictationAutoStartup.Setup.CONNECTION -> "연결 준비 중"
        else -> null
    }
    val guideLine = DictationGuidePresentation.summary(phase, stereoMode, preparation)
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        if (!compact) Text("오프라인 속삭속기", style = MaterialTheme.typography.titleMedium)
        if (showGuideState) {
            DictationCompactGuideHeader(guideTitle ?: "속삭속기", guideLine, captureControl)
        } else {
            // Records/advanced context: phase line only, then the capture buttons.
            Text(guideLine.text, modifier = Modifier.testTag("dictation_guide_current_state"),
                color = if (guideLine.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = dictationMonoStyle(MaterialTheme.typography.labelMedium))
            captureControl()
        }
        // A start that failed is guidance the owner must see: one fixed line on the status side, not routine chatter.
        val notice = status.ifEmpty {
            if (setup == DictationAutoStartup.Setup.FAILED_START && phase == DictationForegroundGate.Phase.OFF)
                "속삭속기를 시작하지 못했어요. 앱봇 연결과 권한을 확인해 주세요." else ""
        }
        if (notice.isNotEmpty()) Text(notice, style = dictationMonoStyle(MaterialTheme.typography.bodySmall))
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
        Text(if (pending) "준비 취소" else "속삭속기 중지")
    }
}

package kr.kivilab.appbot.ui

import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.material3.Switch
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.DeviceChecks
import kr.kivilab.appbot.McpServer

private tailrec fun Context.findDictationOwner(): ComponentActivity? =
    if (this is ComponentActivity) this else if (this is ContextWrapper && baseContext !== this)
        baseContext.findDictationOwner() else null

@Composable
internal fun DictationCanaryControls(compact: Boolean = false, timelineStatus: Boolean = false, showStop: Boolean = false, showGuideState: Boolean = false, guideTitle: String? = null) {
    if (!BuildConfig.OFFLINE_DICTATION) return
    if (!McpServer.offlineDictationEngineAvailable()) {
        if (showGuideState && guideTitle != null) Text(guideTitle, style = MaterialTheme.typography.titleLarge)
        if (!compact || showGuideState) Text("이 기기에서는 속삭속기 엔진을 사용할 수 없어요.")
        return
    }
    val owner = LocalContext.current.findDictationOwner() ?: return
    var streamPackaged by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { streamPackaged = withContext(Dispatchers.IO) { DictationStreamEngine.packaged } }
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
    var externalAsr by remember { mutableStateOf(DictationAutoStartup.externalAsrEnabled(owner)) }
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
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        if (!compact) {
            Text("오프라인 속삭속기", style = MaterialTheme.typography.titleMedium)
            Text("켜면 필요한 모델(약 ${if (externalAsr) DictationCanaryModels.externalAsrDownloadMegabytes else DictationCanaryModels.downloadMegabytes}MB)을 한 번 받습니다. 이후 앱봇을 열면 속삭속기가 자동 시작돼요. 음성 파일은 저장하거나 전송하지 않아요.")
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("외부 ASR 실험 모드 (whisper.cpp·SenseVoice, 기본 OFF)", modifier = Modifier.weight(1f))
                Switch(checked = externalAsr, onCheckedChange = { on ->
                    externalAsr = on
                    DictationAutoStartup.setExternalAsrEnabled(owner, on)
                }, modifier = Modifier.testTag("dictation_external_asr_switch"))
            }
            Text("기본은 속삭토큰(음향) 전용이라 외부 문장 모델이 결과에 개입하지 않아요. 켜면 예전 whisper 최종문·SenseVoice 라이브·퓨전이 별도 텍스트 모드로만 돌고(다음 시작부터), 속삭토큰 결과에는 섞이지 않아요.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (showGuideState) {
            val preparation = when (setup) {
                DictationAutoStartup.Setup.MODELS -> "모델 준비 중"
                DictationAutoStartup.Setup.CONNECTION -> "연결 준비 중"
                else -> null
            }
            DictationCompactGuideHeader(guideTitle ?: "속삭속기",
                DictationGuidePresentation.summary(phase, backlog, stereoMode, preparation), captureControl)
            if (phase == DictationForegroundGate.Phase.OFF && !enabled && !preparing)
                Text("동의 후 모델을 자동으로 준비하고 앱을 열면 시작해요", style = MaterialTheme.typography.labelMedium)
        }
        if ((!showGuideState || phase == DictationForegroundGate.Phase.OFF) &&
            (compact || !timelineStatus || phase == DictationForegroundGate.Phase.OFF)) when (phase) {
            DictationForegroundGate.Phase.ACTIVE -> Text("속삭속기 중 · 자동 음향 분석" +
                if (acousticCandidates > 0) " · 약한 음향 단서 ${acousticCandidates}회" else "",
                style = MaterialTheme.typography.labelMedium)
            DictationForegroundGate.Phase.STARTING -> Text("마이크와 모델 준비 중")
            DictationForegroundGate.Phase.STOPPING -> Text("속삭속기 중지 중")
            DictationForegroundGate.Phase.OFF -> when (setup) {
                DictationAutoStartup.Setup.MODELS -> if (!showGuideState) Text("속삭속기 모델 준비 중")
                DictationAutoStartup.Setup.CONNECTION -> if (!showGuideState) Text("속삭속기 연결 준비 중")
                DictationAutoStartup.Setup.FAILED_MODEL -> Text("모델을 받지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요.")
                DictationAutoStartup.Setup.FAILED_START -> Text("속삭속기를 시작하지 못했어요. 앱봇 연결과 권한을 확인해 주세요.")
                else -> Unit
            }
        }
        // Routine capture/decoder pressure is one current technical state, never
        // a transcript warning. A latched loss remains visible even after Stop.
        if (!showGuideState) {
            DictationQueueStateLabel(phase, backlog)
            stereoMode?.let { DictationCaptureRouteLabel(it) }
            captureControl()
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
        if (streamPackaged) DictationStreamDownloadRow()
    }
}

/** The live model files and native handles have separate readiness states. */
@Composable
private fun DictationStreamDownloadRow() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<LiveModelFiles?>(null) }
    var wordReady by remember { mutableStateOf(false) }
    var speakerReady by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf<Int?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(context) { files = DictationModelDownload.liveFiles(context) }
    LaunchedEffect(context) {
        while (true) {
            wordReady = DictationStreamEngine.current() != null
            speakerReady = SpeakerEmbeddingEngine.ready
            delay(250)
        }
    }
    val state = files
    if (state == null) {
        Text("실시간 단어·화자 모델 확인 중", style = MaterialTheme.typography.labelMedium)
        return
    }
    fun label(name: String, bytes: StreamModelIntegrity.FilesState, nativeReady: Boolean): String = when (bytes) {
        StreamModelIntegrity.FilesState.VERIFIED -> "$name 파일 확인됨 · " + if (nativeReady) "엔진 준비됨" else "엔진 미가동"
        StreamModelIntegrity.FilesState.VERIFIED_IDENTITY_UNAVAILABLE -> "$name 파일 확인됨 · 안전한 로드 검증 불가"
        StreamModelIntegrity.FilesState.INVALID_OR_MISSING -> "$name 파일 미확인"
    }
    Text(label("단어", state.words, wordReady) + " / " + label("화자", state.speaker, speakerReady),
        style = MaterialTheme.typography.labelMedium)
    val missing = state.missing
    val name = if (missing == listOf(DictationCanaryModels.speaker)) "화자 구분 모델" else "실시간 단어·화자 모델"
    val running = percent
    if (running != null) {
        Text("$name 받는 중 $running%", style = MaterialTheme.typography.labelMedium)
        return
    }
    if (!state.needsCheck) return
    TextButton(onClick = {
        failed = false
        percent = 0
        scope.launch {
            try {
                val ok = DictationModelDownload.prepareStreaming(context) { value -> percent = value }
                files = DictationModelDownload.liveFiles(context)
                failed = !ok
            } finally { percent = null }
        }
    }) { Text(if (missing.isEmpty()) "모델 다시 확인" else "$name 받기 (약 ${DictationCanaryModels.megabytes(missing)}MB)") }
    if (failed) Text("모델을 확인하지 못했어요. 다시 눌러 주세요.", style = MaterialTheme.typography.bodySmall)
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

@Composable
internal fun DictationCaptureRouteLabel(mode: DictationStereoTrial.Mode) {
    Text(mode.displayKorean(), modifier = androidx.compose.ui.Modifier.testTag("dictation_capture_route_status"),
        style = MaterialTheme.typography.labelMedium)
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

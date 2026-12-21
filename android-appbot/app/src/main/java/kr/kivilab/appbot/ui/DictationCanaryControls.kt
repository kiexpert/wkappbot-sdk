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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.McpServer

private tailrec fun Context.findDictationOwner(): ComponentActivity? =
    if (this is ComponentActivity) this else if (this is ContextWrapper && baseContext !== this)
        baseContext.findDictationOwner() else null

@Composable
internal fun DictationCanaryControls() {
    if (!BuildConfig.OFFLINE_DICTATION) return
    if (!McpServer.offlineDictationEngineAvailable()) {
        Text("이 기기에서는 받아쓰기 엔진을 사용할 수 없어요.")
        return
    }
    val owner = LocalContext.current.findDictationOwner() ?: return
    val scope = rememberCoroutineScope()
    var asrReady by remember { mutableStateOf(false) }
    var vadReady by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf(DictationForegroundGate.Phase.OFF) }
    var mcpReady by remember { mutableStateOf(false) }
    LaunchedEffect(owner) {
        while (true) {
            val previous = phase
            val service = McpServer.instance
            mcpReady = service?.running == true
            phase = service?.dictationCanaryPhase ?: DictationForegroundGate.Phase.OFF
            if (previous == DictationForegroundGate.Phase.STARTING && phase == DictationForegroundGate.Phase.OFF) {
                status = "마이크 또는 모델 준비에 실패했어요."
            }
            val saved = withContext(Dispatchers.IO) {
                DictationCanaryModels.exists(owner, DictationCanaryModels.asr) to
                    DictationCanaryModels.exists(owner, DictationCanaryModels.vad)
            }
            asrReady = saved.first
            vadReady = saved.second
            delay(400)
        }
    }
    val importSpeech = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    DictationCanaryModels.importOwnerSelection(owner, uri, DictationCanaryModels.asr)
                }
                busy = false
                status = if (imported) "음성인식 모델을 확인했어요." else "선택한 음성인식 모델을 검증하지 못했어요."
            }
        }
    }
    val importSilero = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    DictationCanaryModels.importOwnerSelection(owner, uri, DictationCanaryModels.vad)
                }
                busy = false
                status = if (imported) "발화 감지 모델을 확인했어요." else "선택한 발화 감지 모델을 검증하지 못했어요."
            }
        }
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = if (granted) "마이크가 허용됐어요. 받아쓰기 시작을 눌러주세요." else "마이크를 사용하지 않았어요."
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("오프라인 받아쓰기", style = MaterialTheme.typography.titleMedium)
        Text("허락받은 음성만 받아써 주세요. 녹음은 저장하지 않고, 확인한 문장만 키보드에 표시해요.")
        if (!mcpReady) Text("기존 앱봇 연결을 켠 뒤 시작할 수 있어요.")
        TextButton(enabled = !busy && phase == DictationForegroundGate.Phase.OFF,
            onClick = { importSpeech.launch(arrayOf("*/*")) }) {
            Text(if (asrReady) "음성인식 모델 다시 선택" else "음성인식 모델 선택")
        }
        TextButton(enabled = !busy && phase == DictationForegroundGate.Phase.OFF,
            onClick = { importSilero.launch(arrayOf("*/*")) }) {
            Text(if (vadReady) "발화 감지 모델 다시 선택" else "발화 감지 모델 선택")
        }
        if (phase == DictationForegroundGate.Phase.OFF) {
            TextButton(enabled = mcpReady && asrReady && vadReady && !busy, onClick = {
                if (owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    val service = McpServer.instance
                    if (service?.startDictationCanary(owner) == true) {
                        status = ""
                        phase = service.dictationCanaryPhase
                    } else status = "마이크를 시작할 수 없어요. 기존 앱봇 상태와 권한을 확인해 주세요."
                }
            }) { Text("받아쓰기 시작") }
        } else {
            Text(when (phase) {
                DictationForegroundGate.Phase.ACTIVE -> "받아쓰는 중"
                DictationForegroundGate.Phase.STARTING -> "마이크와 모델 준비 중"
                else -> "받아쓰기 중지 중"
            })
            TextButton(onClick = { McpServer.instance?.stopDictationCanary() }) { Text("받아쓰기 중지") }
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}

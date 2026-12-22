package kr.kivilab.appbot.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kr.kivilab.appbot.McpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DictationLocalGitControls() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DictationLocalGit.Outcome?>(null) }
    TextButton(enabled = !busy, onClick = { confirm = true }) { Text("기기 내 Git 저장") }
    result?.let {
        Text(when (it) {
            DictationLocalGit.Outcome.SAVED -> "기기 내 Git 저장 완료"
            DictationLocalGit.Outcome.UNCHANGED -> "이미 같은 내용이 저장돼 있어요"
            DictationLocalGit.Outcome.EMPTY -> "저장할 받아쓰기 기록이 없어요"
            DictationLocalGit.Outcome.UNAVAILABLE -> "기기 내 Git 저장 실패 또는 미지원"
            DictationLocalGit.Outcome.PAUSE_REQUIRED -> "이 기기의 SQLite는 녹음 종료 후 저장할 수 있어요"
        })
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("현재 받아쓰기 기록 저장") },
        text = { Text("원문과 수정 내용 전체를 앱의 비공개 Git 기록에 저장합니다. 외부 전송과 자동 교정은 없습니다. 원문을 나중에 지워도 과거 Git 기록은 남고 앱 데이터 삭제 시 기록도 삭제됩니다.") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("취소") } },
        confirmButton = { TextButton(onClick = {
            confirm = false; busy = true
            scope.launch {
                try { result = withContext(Dispatchers.IO) { DictationLocalGit.save(context) {
                    McpServer.instance?.dictationCanaryPhase.let { it == null || it == DictationForegroundGate.Phase.OFF }
                } } }
                finally { busy = false }
            }
        }) { Text("저장") } },
    )
}

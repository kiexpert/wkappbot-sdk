package kr.kivilab.appbot.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.OwnerDbUpload
import kr.kivilab.appbot.OwnerGitWorkspace
import kr.kivilab.appbot.SignInCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NO_DATABASE = "아직 속삭토큰 DB가 없어요"
private const val SIGN_IN = "GitHub 로그인이 끝났어요. 앱봇에서 다시 로그인해 주세요"
private const val CANCELLED = "취소했어요"

/** One short line for the owner. */
internal fun Rank15LocalExport.Result.line(): String = when (this) {
    Rank15LocalExport.Result.Cancelled -> CANCELLED
    is Rank15LocalExport.Result.Saved -> "${rows}행 저장 완료"
    is Rank15LocalExport.Result.Failed -> when (problem) {
        Rank15LocalExport.Problem.NO_DATABASE -> NO_DATABASE
        Rank15LocalExport.Problem.COPY_FAILED -> "DB 사본을 만들지 못했어요"
        Rank15LocalExport.Problem.WRITE_FAILED -> "저장하지 못했어요. 만들어진 파일은 지워 주세요"
    }
    is Rank15LocalExport.Result.Sent -> when (end) {
        OwnerDbUpload.End.SENT -> "${rows}행 전송 완료 (${OwnerDbUpload.BRANCH} 브랜치)"
        OwnerDbUpload.End.SIGN_IN -> SIGN_IN
        OwnerDbUpload.End.NOT_COVERED -> "이 로그인으로는 그 저장소에 쓸 수 없어요"
        OwnerDbUpload.End.NOT_PRIVATE -> "공개 저장소라서 보내지 않았어요"
        OwnerDbUpload.End.VISIBILITY_UNKNOWN -> "비공개인지 확인하지 못해 보내지 않았어요"
        OwnerDbUpload.End.TOO_LARGE -> "파일이 커서 보낼 수 없어요. 내보내기를 써 주세요"
        OwnerDbUpload.End.REFUSED -> "GitHub가 거절했어요"
        OwnerDbUpload.End.FAILED -> "전송을 확인하지 못했어요. 다시 눌러 주세요"
    }
}

/**
 * The phone's own lock screen. The accessibility tools can press a button of this app, so a press alone does not show
 * that the owner is here; the lock does.
 */
@Suppress("DEPRECATION")
private fun ownerLock(context: Context, what: String): Intent? = context.getSystemService(KeyguardManager::class.java)
    ?.takeIf { it.isDeviceSecure }?.createConfirmDeviceCredentialIntent("속삭토큰 DB", what)

/** What the buttons need across the lock screen and the picker, while the screen hides its contents. */
internal class Rank15ExportState(val message: String?, val busy: Boolean, val offer: Rank15ExportState.Offer?,
                                 val save: () -> Unit, val askSend: () -> Unit, val send: (String?) -> Unit) {
    class Offer(val rows: Long, val repositories: List<String>)
}

/** Call it outside the part that is removed on pause, or the picker's answer is lost. */
@Composable
internal fun rememberRank15Export(): Rank15ExportState {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var offer by remember { mutableStateOf<Rank15ExportState.Offer?>(null) }
    var target by rememberSaveable { mutableStateOf<String?>(null) }

    fun work(run: () -> String?) {
        busy = true
        message = null
        scope.launch {
            try { message = withContext(Dispatchers.IO) { run() } } finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")) { place ->
        work {
            Rank15LocalExport.of(context).save(place) { context.contentResolver.openOutputStream(it, "wt") }.line()
        }
    }
    val lockForSave = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        if (answer.resultCode != Activity.RESULT_OK) message = CANCELLED
        else if (runCatching { picker.launch(Rank15LocalCandidateSchema.DB_NAME) }.isFailure) message = "저장 화면을 열지 못했어요"
    }
    val lockForSend = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        val repo = target.takeIf { answer.resultCode == Activity.RESULT_OK }
        target = null
        work {
            Rank15LocalExport.of(context).send(repo) { name, file -> OwnerGitWorkspace.sendOwnerDb(context, name, file) }.line()
        }
    }
    fun confirm(what: String, launch: (Intent) -> Unit) {
        val lock = ownerLock(context, what)
        if (lock == null) message = "휴대폰 화면 잠금을 먼저 설정해 주세요"
        else if (runCatching { launch(lock) }.isFailure) message = "본인 확인을 열지 못했어요"
    }
    return Rank15ExportState(message, busy, offer,
        save = {
            busy = true
            message = null
            scope.launch {
                val found = try { withContext(Dispatchers.IO) { Rank15LocalExport.of(context).exists() } } finally { busy = false }
                if (found) { confirm("DB를 파일로 내보냅니다.", { lockForSave.launch(it) }) } else { message = NO_DATABASE }
            }
        },
        askSend = {
            work {
                val rows = Rank15LocalExport.of(context).rows()
                val names = OwnerGitWorkspace.enrolledRepositories(context)
                when {
                    rows == null -> NO_DATABASE
                    names.isEmpty() -> "앱봇에서 GitHub에 먼저 로그인해 주세요"
                    else -> when (OwnerGitWorkspace.signInProblem(context, names.first())) {
                        null -> { offer = Rank15ExportState.Offer(rows, names); null }
                        SignInCause.RENEW_LATER -> "GitHub에 연결하지 못했어요. 다시 눌러 주세요"
                        else -> SIGN_IN
                    }
                }
            }
        },
        send = { repo ->
            val rows = offer?.rows
            offer = null
            if (repo == null || rows == null) { message = CANCELLED } else {
                target = repo
                confirm("$repo 저장소로 ${rows}행을 보냅니다.", { lockForSend.launch(it) })
            }
        })
}

@Composable
internal fun Rank15ExportControls(state: Rank15ExportState) {
    if (!BuildConfig.OFFLINE_DICTATION) return
    Row {
        TextButton(enabled = !state.busy, onClick = state.save, modifier = Modifier.testTag("rank15_export_save")) {
            Text("속삭토큰 DB 내보내기")
        }
        if (OwnerGitWorkspace.signInBuild) TextButton(enabled = !state.busy, onClick = state.askSend,
            modifier = Modifier.testTag("rank15_export_send")) { Text("문서 저장소로 보내기") }
    }
    (if (state.busy) "처리 중" else state.message)?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("rank15_export_result"))
    }
    state.offer?.let { SendDialog(it, state.send) }
}

/** First the repository, then a second page that names it with the row count. Nothing is picked beforehand. */
@Composable
private fun SendDialog(offer: Rank15ExportState.Offer, answer: (String?) -> Unit) {
    var picked by remember(offer) { mutableStateOf<String?>(null) }
    val repo = picked
    AlertDialog(
        onDismissRequest = { answer(null) },
        title = { Text(if (repo == null) "보낼 비공개 저장소" else "속삭토큰 DB 보내기") },
        text = {
            if (repo == null) Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                offer.repositories.forEach { name -> TextButton(onClick = { picked = name }) { Text(name) } }
            } else Text("$repo 저장소의 ${OwnerDbUpload.BRANCH} 브랜치로 ${offer.rows}행을 보냅니다. 비공개 저장소일 때만 보내요.")
        },
        dismissButton = { TextButton(onClick = { answer(null) }) { Text("취소") } },
        confirmButton = { if (repo != null) TextButton(onClick = { answer(repo) }) { Text("보내기") } },
    )
}

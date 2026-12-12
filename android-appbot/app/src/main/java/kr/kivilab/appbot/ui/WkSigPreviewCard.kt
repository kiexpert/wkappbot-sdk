package kr.kivilab.appbot.ui

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.bell.BellTransportException
import kr.kivilab.appbot.bell.WkSigBellClient
import kr.kivilab.appbot.bell.WkSigGrant
import kr.kivilab.appbot.bell.WkSigSavedGrant
import kr.kivilab.appbot.bell.WkSigBellEnvelope
import kr.kivilab.appbot.bell.WkSigBellHttpsTransport
import kr.kivilab.appbot.bell.WkSigBellPages
import kr.kivilab.appbot.bell.WkSigBellReceiveLoop
import kr.kivilab.appbot.bell.bellReconnectSeconds
import org.json.JSONObject

/** Explicit foreground preview. Never acknowledges or routes the body to an AI tool. */
@Composable
internal fun WkSigPreviewCard() {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.testTag("wksig_preview_toggle")) {
        Text(if (open) "WkSig 수신 미리보기 닫기" else "WkSig 수신 미리보기")
    }
    if (open) WkSigPreviewSession()
}

private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}

private class PreviewLine(val title: String, val body: String)

@Composable
private fun WkSigPreviewSession() {
    var origin by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf("") }
    var bearer by remember { mutableStateOf("") }
    var encodedKey by remember { mutableStateOf("") }
    var grant by remember { mutableStateOf<WkSigGrant?>(null) }
    var rememberConnection by remember { mutableStateOf(false) }
    var saveNewGrant by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val saved = remember(context) { WkSigSavedGrant(context.applicationContext) }
    var hasSaved by remember(saved) { mutableStateOf(saved.exists()) }
    val actionScope = rememberCoroutineScope()
    var screenEpoch by remember { mutableStateOf(0L) }
    val statusFlow = remember { MutableStateFlow("") }
    val recentFlow = remember { MutableStateFlow<List<PreviewLine>>(emptyList()) }
    val status by statusFlow.collectAsState()
    val recent by recentFlow.collectAsState()
    val lifecycle = remember(context) { context.findLifecycleOwner()?.lifecycle }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                screenEpoch++
                grant = null
                recentFlow.value = emptyList()
                statusFlow.value = ""
                bearer = ""
                encodedKey = ""
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }

    LaunchedEffect(grant) {
        val session = grant ?: return@LaunchedEffect
        val transport = WkSigBellHttpsTransport(session.origin) { session.bearer }
        val client = WkSigBellClient(transport)
        val retained = ArrayDeque<PreviewLine>()
        var cursor = 0L
        var failures = 0
        var pendingSave = saveNewGrant
        statusFlow.value = "연결 중"
        try {
            while (isActive) {
                val startedAt = SystemClock.elapsedRealtime()
                val failure = withContext(Dispatchers.IO) {
                    val loop = WkSigBellReceiveLoop(transport::stream, {
                        // Small bounded batches yield to stream cancellation and reconnect.
                        for (pageIndex in 0 until 4) {
                            if (!isActive) break
                            val reply = client.receive(cursor)
                            if (reply.httpStatus in listOf(401, 403)) throw BellTransportException("pairing_required")
                            val page = WkSigBellPages.inbox(reply, cursor)
                                ?: throw BellTransportException("inbox_unavailable", reply.retryAfterSeconds)
                            if (!isActive) break
                            if (pendingSave) {
                                pendingSave = false
                                val stored = runCatching { saved.save(session) }.isSuccess
                                if (isActive) {
                                    hasSaved = saved.exists()
                                    statusFlow.value = if (stored) "이 기기에 연결 정보를 저장했어요."
                                    else "연결됐지만 이 기기에 연결 정보를 저장하지 못했어요."
                                }
                            } else if (isActive) {
                                statusFlow.value = "수신함에 연결됐어요."
                            }
                            if (page.items.isEmpty()) break
                            for (entry in page.items) {
                                val frame = entry.frame
                                val message = runCatching {
                                    JSONObject(WkSigBellEnvelope.open(session.key, session.pairing,
                                        frame.fromId, frame.kind, frame.envelope))
                                }.getOrNull() ?: continue
                                val title = message.opt("title") as? String ?: continue
                                val body = message.opt("text") as? String ?: continue
                                if (message.length() != 2) continue
                                retained.addFirst(PreviewLine(title, body))
                                if (retained.size > 8) retained.removeLast()
                            }
                            cursor = page.nextCursor
                            if (isActive) recentFlow.value = retained.toList()
                        }
                    }, SystemClock::elapsedRealtime)
                    try {
                        loop.runSession { isActive }
                        null
                    } catch (e: BellTransportException) { e }
                }
                recentFlow.value = retained.toList()
                if (SystemClock.elapsedRealtime() - startedAt >= 25_000L) failures = 0
                val wait = bellReconnectSeconds(failures++, failure)
                if (wait == null) {
                    statusFlow.value = "연결이 거부됐어요. 주소와 페어링 정보를 확인해 주세요."
                    break
                }
                statusFlow.value = "연결이 끊겨 다시 연결하고 있어요."
                delay(wait * 1000)
            }
        } finally {
            session.key.fill(0)
        }
    }

    Card(Modifier.fillMaxWidth().testTag("wksig_preview_card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("이 화면에서만 수신 내용을 확인해요. AI 수신 확인은 보내지 않아요.")
            if (grant == null) {
                if (hasSaved) {
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        val epoch = screenEpoch
                        actionScope.launch {
                            try {
                                val stored = withContext(Dispatchers.IO) { runCatching { saved.load() }.getOrNull() }
                                if (epoch == screenEpoch) {
                                    if (stored == null) statusFlow.value = "저장한 연결을 열 수 없어요. 다시 연결해 주세요."
                                    else { saveNewGrant = false; grant = stored }
                                } else stored?.key?.fill(0)
                            } finally { busy = false }
                        }
                    }, modifier = Modifier.testTag("wksig_preview_reconnect_saved")) { Text("저장한 연결 사용") }
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        actionScope.launch {
                            try {
                                val removed = withContext(Dispatchers.IO) { runCatching { saved.forget() }.isSuccess }
                                hasSaved = saved.exists()
                                statusFlow.value = if (removed) "이 기기에서 연결 정보를 삭제했어요."
                                else "연결 정보를 완전히 삭제하지 못했어요."
                            } finally { busy = false }
                        }
                    }, modifier = Modifier.testTag("wksig_preview_forget")) { Text("저장한 연결 삭제") }
                }
                OutlinedTextField(origin, { if (it.length <= 256) origin = it }, singleLine = true, label = { Text("WkSig HTTPS 주소") })
                OutlinedTextField(pairing, { if (it.length <= 128) pairing = it }, singleLine = true, label = { Text("수신 페어링 ID") })
                OutlinedTextField(bearer, { if (it.length <= 2048) bearer = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text("페어링 토큰") })
                OutlinedTextField(encodedKey, { if (it.length <= 43) encodedKey = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text("암호화 키 (Base64URL)") })
                Row {
                    Checkbox(checked = rememberConnection, onCheckedChange = { rememberConnection = it },
                        modifier = Modifier.testTag("wksig_preview_remember"))
                    Text("이 기기에 연결 정보 저장 (선택)")
                }
                Button(enabled = !busy, onClick = {
                    val base = origin.trim()
                    val id = pairing.trim()
                    val token = bearer.trim()
                    val key = runCatching { Base64.getUrlDecoder().decode(encodedKey) }.getOrNull()
                    val candidate = key?.let { WkSigGrant.validated(base, id, token, it) }
                    if (candidate == null) {
                        key?.fill(0)
                        statusFlow.value = "주소와 페어링 정보를 확인해 주세요."
                    } else {
                        recentFlow.value = emptyList()
                        saveNewGrant = rememberConnection
                        grant = candidate
                        bearer = ""
                        encodedKey = ""
                    }
                }, modifier = Modifier.testTag("wksig_preview_connect")) { Text("미리보기 연결") }
            } else {
                TextButton(onClick = { grant = null; recentFlow.value = emptyList(); statusFlow.value = "" }) { Text("연결 끊기") }
            }
            if (status.isNotEmpty()) Text(status, modifier = Modifier.testTag("wksig_preview_status"))
            recent.forEach { Text(it.title); Text(it.body) }
        }
    }
}

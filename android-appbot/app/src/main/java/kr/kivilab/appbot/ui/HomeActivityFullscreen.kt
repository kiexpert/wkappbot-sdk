package kr.kivilab.appbot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.ActivityCardCore
import kr.kivilab.appbot.ActivityNotice
import kr.kivilab.appbot.ActivityRecorder
import kr.kivilab.appbot.AiMailbox
import kr.kivilab.appbot.AiNotificationTools
import kr.kivilab.appbot.BrowserController
import kr.kivilab.appbot.McpServer

/**
 * Full-screen intervention view of one home activity card, reached by double-tapping it.
 *  - a browser slot card opens that slot's WebView across the whole screen (same WebView as the
 *    tab strip, re-parented here; the owner's touch takes over the page as before);
 *  - an AI session card opens its detail (state, tool count, recent call summaries) and, at the
 *    bottom, the owner notice input box: sending goes through the existing [AiMailbox] path as
 *    the device owner to that exact session seat (see [ActivityNotice]).
 */
@Composable
internal fun FullscreenSlotScreen(activity: androidx.activity.ComponentActivity, slot: Int, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val extra = BrowserController.extraTabs
    val extraId = if (slot == 1) null else extra.firstOrNull { it.id == slot }?.id
    if (slot > 1 && extraId == null) {
        // The numbered tab was closed while the screen was opening: go back to Home, never another slot.
        LaunchedEffect(slot) { onBack() }
        return
    }
    Box(modifier = Modifier.fillMaxSize().testTag("home_activity_fullscreen_slot")) {
        androidx.compose.runtime.key(slot, BrowserController.sdkGeneration) { SdkPage(activity, extraId) }
        // A small floating bar over the page: the page itself fills the whole screen.
        Surface(
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
            color = Color.Black.copy(alpha = 0.55f),
            contentColor = Color.White,
            shape = MaterialTheme.shapes.medium,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                TextButton(onClick = onBack, modifier = Modifier.testTag("home_activity_fullscreen_back")) { Text("나가기", color = Color.White) }
                Text(if (slot == 1) "SDK 탭" else "브라우저 $slot", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(72.dp))
            }
        }
    }
}

private fun sessionFor(key: String): ActivityCardCore.Session? =
    ActivityRecorder.sessions().firstOrNull { ActivityCardCore.sessionKey(it) == key }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActivityInterventionScreen(sessionKey: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val session by produceState(initialValue = sessionFor(sessionKey), key1 = sessionKey) {
        while (true) {
            value = sessionFor(sessionKey)
            delay(500)
        }
    }
    var text by remember { mutableStateOf("") }
    var outcome by remember { mutableStateOf<ActivityNotice.Outcome?>(null) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("세션 개입") },
            navigationIcon = {
                TextButton(onClick = onBack, modifier = Modifier.testTag("activity_session_back")) { Text("닫기") }
            },
        )
    }) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val s = session
            if (s == null) {
                Text("이 세션은 지금 비어 있어요", style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("activity_session_empty"))
                return@Column
            }
            Card(modifier = Modifier.fillMaxWidth().testTag("activity_session_card")) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(ActivityCardCore.sessionTitle(s.label, s.sessionId),
                        style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOf(ActivityCardCore.sessionStateText(s.state), "도구 ${s.toolCount}회", ActivityCardCore.clockText(s.lastUsedAt))
                            .filter { it.isNotEmpty() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("activity_session_summary"),
                    )
                    if (s.recent.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        Text("최근 호출", style = MaterialTheme.typography.labelLarge)
                        s.recent.reversed().forEachIndexed { i, note ->
                            Row(modifier = Modifier.fillMaxWidth().testTag("activity_session_call_$i"),
                                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(note.tool.ifEmpty { "도구" }, style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text((if (note.ok) "완료" else "오류") + " · " + ActivityCardCore.clockText(note.atMs),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))
            // Bottom: owner notice input box + send, through the existing AiMailbox owner path.
            Text("알림 전송", style = MaterialTheme.typography.labelLarge)
            OutlinedTextField(
                value = text,
                onValueChange = { if (AiMailbox.fits(it)) text = it },
                modifier = Modifier.fillMaxWidth().testTag("activity_session_notice_input"),
                label = { Text("이 세션에 보낼 알림") },
                maxLines = 4,
            )
            Button(
                onClick = {
                    // Read the current binding at click time, never a snapshot taken when the screen opened:
                    // a reconnect updates the address here, and a newer connection without an address fails closed.
                    val target = ActivityRecorder.noticeTarget(sessionKey)
                    val result = if (McpServer.instance?.running == true) {
                        ActivityNotice.send(AiNotificationTools.mailbox, target, text)
                    } else ActivityNotice.Outcome.Failed("service_not_running")
                    outcome = result
                    if (result is ActivityNotice.Outcome.Sent) text = ""
                },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("activity_session_notice_send"),
            ) { Text("전송") }
            outcome?.let {
                Text(ActivityNotice.statusText(it), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("activity_session_notice_status"))
            }
        }
    }
}

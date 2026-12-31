package kr.kivilab.appbot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.AiMailbox
import kr.kivilab.appbot.AiNotificationTools
import kr.kivilab.appbot.GitHubWatchAndroid
import kr.kivilab.appbot.McpServer
import kr.kivilab.appbot.R

internal class AiNotificationDraft {
    var peerId by mutableStateOf<String?>(null)
    var text by mutableStateOf("")
    var result by mutableStateOf<AiMailbox.Result?>(null)
    var submittedAt by mutableStateOf(0L)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AiNotificationsScreen(draft: AiNotificationDraft, visible: Boolean, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.ai_notify_title)) },
            navigationIcon = {
                TextButton(onClick = onBack, modifier = Modifier.testTag("ai_notification_back")) {
                    Text(stringResource(R.string.settings_back))
                }
            },
        )
    }) { padding ->
        if (visible) PrivateDictationTimeline(draft, Modifier.fillMaxSize().padding(padding).imePadding().padding(16.dp)) {
            AiNotificationCard(draft, showStatus = false)
            GitHubWatchDraftCard()
        }
    }
}

@Composable
internal fun AiNotificationCard(draft: AiNotificationDraft, showStatus: Boolean = true) {
    val mailbox = AiNotificationTools.mailbox
    var peers by remember { mutableStateOf(mailbox.peers()) }
    var opened by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(McpServer.instance?.running == true) }
    val statusId = draft.result?.id
    val context = LocalContext.current
    LaunchedEffect(statusId) {
        var tick = 0
        while (true) {
            // Reads both pairing stores: off the main thread, and only every few seconds.
            if (tick++ % 4 == 0) withContext(Dispatchers.IO) { runCatching { AiNotificationTools.syncRegistered(context) } }
            running = McpServer.instance?.running == true
            peers = mailbox.peers()
            if (statusId != null) draft.result = mailbox.status(null, statusId)
            delay(750)
        }
    }
    fun label(peer: AiMailbox.Peer): String =
        if (peers.count { it.name == peer.name } > 1) "${peer.name} · ${peer.id.takeLast(6)}" else peer.name

    val peer = peers.firstOrNull { it.id == draft.peerId }
    Card(Modifier.fillMaxWidth().testTag("ai_notification_card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.ai_notify_title), style = MaterialTheme.typography.titleMedium)
            NoticeAppsRow()
            if (peers.isEmpty()) {
                Text(stringResource(R.string.ai_notify_no_peers))
            } else {
                Box {
                    TextButton(onClick = { opened = true }, modifier = Modifier.testTag("ai_notification_recipient")) {
                        Text(peer?.let(::label) ?: stringResource(R.string.ai_notify_select))
                    }
                    DropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
                        peers.forEach { entry ->
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(if (entry.listening && running) R.string.ai_notify_ready
                                        else R.string.ai_notify_unavailable, label(entry)))
                                },
                                onClick = { draft.peerId = entry.id; opened = false },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { if (AiMailbox.fits(it)) draft.text = it },
                    modifier = Modifier.fillMaxWidth().testTag("ai_notification_text"),
                    label = { Text(stringResource(R.string.ai_notify_message)) },
                    maxLines = 4,
                )
                Button(
                    onClick = {
                        // Recheck the exact recipient's current lease in the shared mailbox; never fall back.
                        if (peer != null && McpServer.instance?.running == true) {
                            val sent = mailbox.send(null, peer.id, draft.text, UUID.randomUUID().toString())
                            draft.submittedAt = System.currentTimeMillis()
                            draft.result = sent
                            if (sent.ok) draft.text = ""
                        }
                    },
                    enabled = running && peer != null && draft.text.isNotBlank(),
                    modifier = Modifier.testTag("ai_notification_send"),
                ) { Text(stringResource(R.string.ai_notify_send)) }
            }
            if (showStatus) draft.result?.let { AiNotificationStatus(it) }
        }
    }
}


@Composable
internal fun AiNotificationStatus(record: AiMailbox.Result, timelineSummary: Boolean = false) {
    val message = when (record.state) {
        "queued" -> R.string.ai_notify_queued
        "delivered" -> R.string.ai_notify_delivered
        "expired", "not_found" -> R.string.ai_notify_expired
        "mailbox_full" -> R.string.ai_notify_full
        else -> R.string.ai_notify_failed
    }
    val summary = if (timelineSummary)
        stringResource(R.string.ai_notify_feed_summary, stringResource(message)) else stringResource(message)
    val compact = timelineSummary && useCompactNotificationLine(record.state, LocalDensity.current.fontScale)
    Text(summary, modifier = Modifier.testTag("ai_notification_status"),
        style = if (timelineSummary) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        maxLines = if (compact) 1 else Int.MAX_VALUE,
        overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip)

}


@Composable
private fun GitHubWatchDraftCard() {
    val context=LocalContext.current
    var drafts by remember { mutableStateOf(GitHubWatchAndroid.drafts()) }
    var watches by remember { mutableStateOf(emptyList<kr.kivilab.appbot.GitHubWatchRegistry.Watch>()) }
    LaunchedEffect(Unit){while(true){
        drafts=GitHubWatchAndroid.drafts()
        watches=withContext(Dispatchers.IO){GitHubWatchAndroid.ownerRows(context)}
        delay(1000)
    }}
    Card(Modifier.fillMaxWidth().testTag("github_watch_drafts")) {
        Column(Modifier.padding(12.dp), verticalArrangement=Arrangement.spacedBy(4.dp)){
            Text("GitHub watches",style=MaterialTheme.typography.titleMedium)
            watches.forEach { watch ->
                Text(watch.scope.repo+" · "+(watch.spec.pull?.let{"PR #$it"}?:"all PRs")+" · "+if(watch.active)"webhook observed" else "pending")
                TextButton(onClick={
                    GitHubWatchAndroid.requestOwnerRemoval(context,watch.id)?.let{context.startActivity(GitHubWatchAndroid.approvalIntent(context,it))}
                }){Text("Revoke")}
            }
            if(drafts.isEmpty())Text("No pending owner confirmations")
            drafts.forEach { draft ->
                Text(draft.scope.repo+" · "+(draft.spec.pull?.let{"PR #$it"}?:"all PRs")+" · "+draft.pairing.name)
                TextButton(onClick={context.startActivity(GitHubWatchAndroid.approvalIntent(context,draft.id))}){Text(if(draft.revokeId==null)"Review" else "Review revocation")}
            }
        }
    }
}

package kr.kivilab.appbot.ui

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kr.kivilab.appbot.AppChat
import kr.kivilab.appbot.LocalAiTools
import kr.kivilab.appbot.R

/** Snapshot of the chat the Home screen shows. Polled once a second while Home is composed: the mailbox lives in the MCP service. */
internal class AppChatState(
    val peers: List<LocalAiTools.Peer>,
    val target: LocalAiTools.Peer?,
    val lines: List<LocalAiTools.ChatLine>,
    val select: (LocalAiTools.Peer) -> Unit,
    val send: (String) -> String?,
)

@Composable
internal fun rememberAppChat(): AppChatState {
    val ctx: Context = LocalContext.current
    var selected by remember { mutableStateOf(AppChat.remembered(ctx)) }
    val snapshot by produceState(Pair(emptyList<LocalAiTools.Peer>(), emptyList<LocalAiTools.ChatLine>())) {
        while (true) {
            val t = AppChat.tools
            value = Pair(t?.appPeers().orEmpty(), t?.appFeed().orEmpty())
            delay(1000)
        }
    }
    val target = AppChat.target(selected, snapshot.first)
    return AppChatState(
        peers = snapshot.first, target = target, lines = snapshot.second,
        select = { selected = it; AppChat.remember(ctx, it) },
        // appSend returns null on success, so no elvis here: it turned every delivered message into "no_target".
        send = { text ->
            val tools = AppChat.tools
            if (target == null || tools == null) "no_target" else tools.appSend(target.id, text)
        },
    )
}

/** The feed, oldest first so the newest bubble is the last list item (the screen scrolls up for history). */
internal fun LazyListScope.appChatFeed(chat: AppChatState) {
    items(chat.lines.size) { i ->
        val line = chat.lines[i]
        Column(
            Modifier.fillMaxWidth().testTag("chat_line_$i"),
            horizontalAlignment = if (line.outgoing) Alignment.End else Alignment.Start,
        ) {
            Text(
                (if (line.outgoing) "→ " else "← ") + line.peerName,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (line.outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ) { Text(line.text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        }
    }
}

/** One prompt node pinned to the bottom: the target (tap a chip to select one), a text field, and send. */
@Composable
internal fun AppChatBar(chat: AppChatState) {
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    // Typed or received text could carry a secret: a capture of the Guide page needs both to be empty.
    val typed = text.isNotEmpty() || error != null
    val lines = chat.lines.size
    SideEffect {
        kr.kivilab.appbot.OwnPage.current.report(kr.kivilab.appbot.OwnPage.CHAT_DRAFT, typed)
        kr.kivilab.appbot.OwnPage.current.report(kr.kivilab.appbot.OwnPage.CHAT_LINES, lines)
    }
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().imePadding()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (chat.peers.isEmpty()) {
                Text(stringResource(R.string.chat_no_ai), Modifier.testTag("chat_no_ai"), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    stringResource(R.string.chat_target, chat.target?.name ?: stringResource(R.string.chat_pick_ai)),
                    Modifier.testTag("chat_target"), style = MaterialTheme.typography.labelMedium,
                )
                // One scrolling row, never a wrapping grid: ten connected AIs must not grow the pinned bar over the screen.
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    chat.peers.forEachIndexed { i, peer ->
                        FilterChip(
                            selected = peer.id == chat.target?.id, onClick = { chat.select(peer) },
                            label = { Text(peer.name) }, modifier = Modifier.testTag("chat_peer_$i"),
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(1000); error = null },
                    modifier = Modifier.weight(1f).testTag("chat_input"),
                    placeholder = { Text(stringResource(R.string.chat_hint)) },
                    enabled = chat.target != null, maxLines = 4,
                )
                Button(
                    onClick = { error = chat.send(text); if (error == null) { text = ""; focus.clearFocus() } }, // dropping focus also hides the keyboard
                    enabled = chat.target != null && text.isNotBlank(), modifier = Modifier.testTag("chat_send"),
                ) { Text(stringResource(R.string.chat_send)) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

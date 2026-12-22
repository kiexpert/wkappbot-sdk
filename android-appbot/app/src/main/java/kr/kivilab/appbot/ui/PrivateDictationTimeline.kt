package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect
import kr.kivilab.appbot.McpServer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R

private data class TimelineItem(
    val id: String,
    val at: Long,
    val entry: PrivateDictationArchive.Entry? = null,
)

@Composable
internal fun PrivateDictationTimeline(
    draft: AiNotificationDraft,
    modifier: Modifier,
    preview: LocalCaptionPreview.View? = null,
    compact: Boolean = false,
    followTranscript: Boolean = false,
    header: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var workerPreview by remember { mutableStateOf<LocalCaptionPreview.View?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            workerPreview = McpServer.instance?.dictationPreview()
            delay(100)
        }
    }
    val liveRows = DictationLiveRows.project(listOfNotNull(
        (preview ?: workerPreview)?.let { DictationLiveRows.Row(null, it) },
    ))
    var entries by remember { mutableStateOf(emptyList<PrivateDictationArchive.Entry>()) }
    var archiveUnavailable by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<PrivateDictationArchive.Entry?>(null) }
    var refreshEpoch by remember { mutableStateOf(0L) }
    // Screen-scoped refresh; it never creates a transcript database.
    LaunchedEffect(context) {
        while (true) {
            val epoch = refreshEpoch
            val update = withContext(Dispatchers.IO) {
                try {
                    PrivateDictationArchive.openExisting(context)?.use { it.recent(if (compact) 9 else 150) } ?: emptyList()
                } catch (_: SQLiteException) { null }
            }
            if (epoch == refreshEpoch) {
                archiveUnavailable = update == null
                entries = update.orEmpty()
            }
            delay(1000)
        }
    }
    val notice = draft.result
    val rows = DictationFeedOrder.rows(buildList {
        if (notice != null) add(TimelineItem("notice", draft.submittedAt))
        entries.forEach { e -> add(TimelineItem("s:${e.session().length}:${e.session()}:${e.sequence()}", e.spokenAt(), e)) }
    }, compact) { item ->
        DictationFeedRowKey(item.id, item.at, item.entry?.session(), item.entry?.sequence())
    }
    val largeText = LocalDensity.current.fontScale > 1.15f
    val renderRow: @Composable (TimelineItem) -> Unit = { item ->
        val entry = item.entry
        if (entry != null) {
            // Transcript text is a dense feed, not a stack of action buttons. Keep
            // the whole row tappable for editing and let long/large text grow.
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = if (largeText) 48.dp else 36.dp)
                    .clickable(role = Role.Button) { edit = entry }
                    .padding(horizontal = 4.dp, vertical = 3.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(entry.displayedText(), style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (compact) 1 else Int.MAX_VALUE,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        } else if (notice != null) AiNotificationStatus(notice, timelineSummary = true)
    }
    val renderLive: @Composable (DictationLiveRows.Row) -> Unit = { row ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 3.dp)
            .testTag("local_dictation_live_preview")) {
            Text(stringResource(R.string.dictation_live_unconfirmed), style = MaterialTheme.typography.labelMedium)
            val tentativeColor = MaterialTheme.colorScheme.onSurfaceVariant
            Text(buildAnnotatedString {
                append(row.view.stable)
                withStyle(SpanStyle(color = tentativeColor)) { append(row.view.tentative) }
            }, style = MaterialTheme.typography.bodyMedium,
                maxLines = if (compact) 2 else Int.MAX_VALUE,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
    if (compact) {
        Column(modifier.testTag("home_dictation_feed")) {
            header()
            liveRows.forEach { row -> androidx.compose.runtime.key(row.key) { renderLive(row) } }
            if (archiveUnavailable) Text(stringResource(R.string.dictation_archive_unavailable))
            else if (rows.isEmpty()) Text(stringResource(R.string.dictation_home_empty))
            rows.forEach { row -> androidx.compose.runtime.key(row.id) { renderRow(row) } }
        }
    } else if (!followTranscript) {
        // The shared notification form must retain its existing newest-first order.
        LazyColumn(modifier.testTag("local_dictation_timeline"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item(key = "header") { header() }
            items(liveRows, key = { it.key }) { renderLive(it) }
            if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
            items(rows, key = { it.id }) { renderRow(it) }
        }
    } else {
        val state = rememberLazyListState()
        var mode by remember { mutableStateOf(DictationFollowPolicy.Mode()) }
        var programmatic by remember { mutableStateOf(false) }
        val nearDistance = with(LocalDensity.current) { 96.dp.roundToPx() }
        // Only a user scroll changes follow mode: layout growth by itself must not disable it.
        LaunchedEffect(state, nearDistance) {
            snapshotFlow {
                val info = state.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                val near = DictationFollowPolicy.nearTail(state.canScrollForward, last?.index,
                    last?.let { it.offset + it.size }, info.totalItemsCount, info.viewportEndOffset, nearDistance)
                Triple(state.isScrollInProgress, near, programmatic)
            }.collect { (scrolling, near, automatic) ->
                mode = DictationFollowPolicy.observe(mode, scrolling, near, automatic)
            }
        }
        // Archive rows retain their own edit IDs. Only the full timeline is chronological.
        val chronological = rows.asReversed()
        val lastIndex = 1 + (if (archiveUnavailable) 1 else 0) + chronological.size + liveRows.size
        LaunchedEffect(lastIndex, chronological.lastOrNull()?.entry, chronological.lastOrNull()?.id, liveRows, mode) {
            if (mode.following && !mode.manualScroll && !state.isScrollInProgress && (chronological.isNotEmpty() || liveRows.isNotEmpty())) {
                programmatic = true
                try { state.scrollToItem(lastIndex) }
                finally { programmatic = false }
            }
        }
        Box(modifier) {
            LazyColumn(Modifier.fillMaxSize().testTag("local_dictation_timeline"),
                state = state, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                item(key = "header") { header() }
                if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
                items(chronological, key = { it.id }) { renderRow(it) }
                items(liveRows, key = { it.key }) { renderLive(it) }
                // Anchor to the true tail, even when the newest multiline row exceeds the viewport.
                item(key = "timelineTail") { Spacer(Modifier.height(1.dp)) }
            }
            if (!mode.following) TextButton(
                onClick = { mode = DictationFollowPolicy.Mode() },
                modifier = Modifier.align(Alignment.BottomEnd).testTag("dictation_jump_latest"),
            ) { Text("최신 기록으로") }
        }
    }
    edit?.let { selected ->
        var input by remember(selected) { mutableStateOf(selected.displayedText()) }
        var busy by remember(selected) { mutableStateOf(false) }
        var failed by remember(selected) { mutableStateOf(false) }
        val approving = !selected.eligible() && selected.correction() == null &&
            input == selected.displayedText()
        AlertDialog(
            onDismissRequest = { if (!busy) edit = null },
            title = { Text(stringResource(R.string.dictation_edit_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = input, onValueChange = { if (!busy && it.length <= 4000) input = it },
                        modifier = Modifier.fillMaxWidth().testTag("local_dictation_edit"), isError = failed,
                    )
                    if (failed) Text(stringResource(R.string.dictation_edit_retry))
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && !failed && input.isNotBlank(), onClick = {
                    val proposed = input
                    if (!approving && proposed == selected.displayedText()) edit = null
                    else {
                        busy = true
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) {
                                try {
                                    PrivateDictationArchive.openExisting(context)?.use { db ->
                                        val changed = if (approving) {
                                            db.approveReviewed(selected.session(), selected.sequence(), selected.revision(), proposed)
                                        } else db.saveEdit(selected.session(), selected.sequence(), selected.revision(), proposed)
                                        if (changed) db.recent(if (compact) 9 else 150) else null
                                    }
                                } catch (_: SQLiteException) { null }
                            }
                            busy = false
                            if (saved != null) { refreshEpoch++; entries = saved; edit = null } else failed = true
                        }
                    }
                }) {
                    Text(stringResource(if (approving) R.string.dictation_confirm_for_keyboard else R.string.dictation_edit_save))
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { edit = null }) { Text(stringResource(R.string.dictation_edit_cancel)) }
            },
        )
    }
}

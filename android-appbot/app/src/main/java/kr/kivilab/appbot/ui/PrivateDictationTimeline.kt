package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
    header: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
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
    if (compact) {
        Column(modifier.testTag("home_dictation_feed")) {
            header()
            if (archiveUnavailable) Text(stringResource(R.string.dictation_archive_unavailable))
            else if (rows.isEmpty()) Text(stringResource(R.string.dictation_home_empty))
            rows.forEach { row -> androidx.compose.runtime.key(row.id) { renderRow(row) } }
        }
    } else LazyColumn(modifier.testTag("local_dictation_timeline"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item(key = "header") { header() }
        if (preview != null) item(key = "livePreview") {
            Column(Modifier.fillMaxWidth().testTag("local_dictation_live_preview")) {
                Text(stringResource(R.string.dictation_live_unconfirmed), style = MaterialTheme.typography.labelMedium)
                val tentativeColor = MaterialTheme.colorScheme.onSurfaceVariant
                Text(buildAnnotatedString {
                    append(preview.stable)
                    withStyle(SpanStyle(color = tentativeColor)) { append(preview.tentative) }
                })
            }
        }
        if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
        items(rows, key = { it.id }) { renderRow(it) }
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

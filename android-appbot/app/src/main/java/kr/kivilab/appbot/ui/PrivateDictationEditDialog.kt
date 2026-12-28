package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import android.os.CancellationSignal
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect
import kr.kivilab.appbot.McpServer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R

@Composable
internal fun PrivateDictationEditDialog(
    context: android.content.Context,
    scope: kotlinx.coroutines.CoroutineScope,
    selected: PrivateDictationArchive.Entry,
    entries: List<PrivateDictationArchive.Entry>,
    reviewRows: List<WhisperReviewStore.View>,
    currentSelection: () -> PrivateDictationArchive.Entry?,
    currentRefreshEpoch: () -> Long,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var input by remember(selected) { mutableStateOf(selected.displayedText()) }
    var busy by remember(selected) { mutableStateOf(false) }
    var failed by remember(selected) { mutableStateOf(false) }
    // This effect exists only in the owner-opened edit dialog. Do not scan on capture
    // progress or poll the archive. If capture starts, cancel this one read; reopen to retry.
    var alternatives by remember(selected) { mutableStateOf<PrivateDictationArchive.ReviewAlternatives?>(null) }
    val openedEpoch = remember(selected) { currentRefreshEpoch() }
    DisposableEffect(selected) {
        val cancellation = CancellationSignal()
        fun captureIdle() = McpServer.instance?.dictationCanaryPhase.let {
            it == null || it == DictationForegroundGate.Phase.OFF
        }
        val reader = if (captureIdle()) scope.launch {
            val watcher = launch {
                while (!cancellation.isCanceled) {
                    if (!captureIdle()) { cancellation.cancel(); break }
                    delay(50)
                }
            }
            try {
                val loaded = withContext(Dispatchers.IO) {
                    if (captureIdle() && !cancellation.isCanceled)
                        PrivateDictationArchive.readReviewAlternatives(context, selected, cancellation)
                    else null
                }
                if (currentSelection() == selected && openedEpoch == currentRefreshEpoch() && captureIdle() && !cancellation.isCanceled)
                    alternatives = loaded
            } finally { watcher.cancel() }
        } else null
        onDispose { cancellation.cancel(); reader?.cancel() }
    }
    val approving = !selected.eligible() && selected.correction() == null &&
        input == selected.displayedText()
    val currentEntry = entries.singleOrNull { it.session() == selected.session() && it.sequence() == selected.sequence() }
    val review = if (currentEntry == selected) WhisperReviewStore.forUneditedRow(reviewRows,
        selected.session(), selected.sequence(), selected.spokenAt(), selected.revision()) else null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.dictation_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                review?.let { WhisperReviewDetails(it) }
                // Never prefill or insert these whole-text historical choices.
                if (currentEntry == selected && openedEpoch == currentRefreshEpoch()) {
                    alternatives?.takeIf { it.totalSessions() > 0 }?.let { data ->
                        Text(stringResource(R.string.dictation_review_alternatives_summary,
                            data.totalSessions(), data.conflictingSessions()))
                        data.alternatives().forEach { candidate ->
                            Text(stringResource(R.string.dictation_review_alternative_row,
                                candidate.text(), candidate.supportSessions()),
                                modifier = Modifier.testTag("local_dictation_review_alternative"))
                        }
                    }
                }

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
                if (!approving && proposed == selected.displayedText()) onDismiss()
                else {
                    busy = true
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            try {
                                PrivateDictationArchive.openExisting(context)?.use { db ->
                                    val changed = if (approving) {
                                        db.approveReviewed(selected.session(), selected.sequence(), selected.revision(), proposed)
                                    } else db.saveEdit(selected.session(), selected.sequence(), selected.revision(), proposed)
                                    changed
                                }
                            } catch (_: SQLiteException) { null }
                        }
                        busy = false
                        if (saved == true) onSaved() else failed = true
                    }
                }
            }) {
                Text(stringResource(if (approving) R.string.dictation_confirm_for_keyboard else R.string.dictation_edit_save))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.dictation_edit_cancel)) }
        },
    )
}

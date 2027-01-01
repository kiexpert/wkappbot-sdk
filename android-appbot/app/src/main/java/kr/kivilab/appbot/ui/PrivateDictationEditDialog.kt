package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.R

/**
 * Owner edit dialog of one saved record row. The old review overlay (Whisper review
 * evidence, historical alternative sentences, retry hints) is not drawn here: it was
 * external-ASR review output, not the owner's text or the shorthand stream.
 */
@Composable
internal fun PrivateDictationEditDialog(
    context: android.content.Context,
    scope: kotlinx.coroutines.CoroutineScope,
    selected: PrivateDictationArchive.Entry,
    entries: List<PrivateDictationArchive.Entry>,
    currentSelection: () -> PrivateDictationArchive.Entry?,
    currentRefreshEpoch: () -> Long,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var input by remember(selected) { mutableStateOf(selected.displayedText()) }
    var busy by remember(selected) { mutableStateOf(false) }
    var failed by remember(selected) { mutableStateOf(false) }
    val approving = !selected.eligible() && selected.correction() == null &&
        input == selected.displayedText()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.dictation_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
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

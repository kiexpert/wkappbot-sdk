package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/** Current source rows are presentation snapshots, not archive content or historic
 * cached identity. Their scroll container is independent of the archive viewport;
 * the caller gives this strip an available-height constraint, not a row-count cap. */
@Composable
internal fun DictationLiveStrip(
    rows: List<DictationLiveRows.Row>,
    modifier: Modifier = Modifier,
    render: @Composable (DictationLiveRows.Row) -> Unit,
) {
    if (rows.isEmpty()) return
    // The row being spoken is the last one: follow it unless the reader scrolled away.
    Column(modifier.fillMaxWidth().testTag("dictation_live_source_strip")
        .verticalScroll(rememberDictationTailScroll())) {
        LiveSectionLabel()
        for (row in rows) key(row.key) { render(row) }
    }
}

/** Both the guide card and debug compact fixture use this exact presentation
 * layout. Current rows precede archival summary and are not archive records. */
@Composable
internal fun DictationCompactFeed(
    rows: List<DictationLiveRows.Row>,
    modifier: Modifier = Modifier,
    before: @Composable () -> Unit = {},
    renderLive: @Composable (DictationLiveRows.Row) -> Unit,
    archive: @Composable () -> Unit,
) {
    Column(modifier.fillMaxWidth().testTag("home_dictation_feed")) {
        before()
        if (rows.isNotEmpty()) {
            // Keep the section navigable for accessibility without spending a
            // visible line on a heading above already-labelled live rows.
            Column(Modifier.fillMaxWidth().testTag("dictation_live_section_label")
                .semantics { stateDescription = "실시간 속기" }) {
                for (row in rows) key(row.key) { renderLive(row) }
            }
        }
        archive()
    }
}


@Composable
private fun LiveSectionLabel() {
    Text("실시간 속기", modifier = Modifier.testTag("dictation_live_section_label"),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

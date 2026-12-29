package kr.kivilab.appbot.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
    badge: String? = null,
    slotDoc: UiSlotHost.Doc? = null,
    badgeDetails: String? = null,
    metricHistory: List<DictationMetricHistory.Point> = emptyList(),
) {
    // Default-OFF opt-in (appbot_ui_slot/enabled): null -> the existing live strip below, unchanged.
    val optInDoc = rememberUiSlotHomeDoc()
    val activeSlotDoc = slotDoc ?: optInDoc
    if (rows.isEmpty() && badge == null && activeSlotDoc == null) return
    // The row being spoken is the last one: follow it unless the reader scrolled away.
    Column(modifier.fillMaxWidth().testTag("dictation_live_source_strip")
        .verticalScroll(rememberDictationTailScroll())) {
        if (activeSlotDoc != null) {
            UiSlotSurface(activeSlotDoc, Modifier.fillMaxWidth())
        } else {
            LiveSectionLabel()
        }
        badge?.let { DictationStatusBadgeLine(it, details = badgeDetails, history = metricHistory) }
        for (row in rows) key(row.key) { render(row) }
    }
}

/** One compact line of numbers the live snapshot already holds: live tracks, capture queue, drops and
 * worker RTF. Presentation only; no recognized text, audio or identity is involved.
 * Wraps instead of clipping its tail (the correcting wait) at unusually large font scale or narrow
 * window widths, like the guide status line; at normal scale it stays a single compact line. */
@Composable
internal fun DictationStatusBadgeLine(text: String, modifier: Modifier = Modifier, details: String? = null, history: List<DictationMetricHistory.Point> = emptyList()) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        val toggle = if (details == null) Modifier else Modifier.clickable(
            onClickLabel = if (expanded) "측정값 접기" else "측정값 펼치기",
        ) { expanded = !expanded }
        Text(if (details == null) text else text + if (expanded) " ▴" else " ▾",
            modifier = Modifier.fillMaxWidth().then(toggle).testTag("dictation_status_badge"),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            softWrap = true)
        if (expanded && details != null) {
            Text(details, modifier = Modifier.fillMaxWidth().testTag("dictation_status_badge_details"),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                softWrap = true)
            DictationMetricGraph(history)
        }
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
    badge: String? = null,
    badgeDetails: String? = null,
    metricHistory: List<DictationMetricHistory.Point> = emptyList(),
    archive: @Composable () -> Unit,
) {
    Column(modifier.fillMaxWidth().testTag("home_dictation_feed")) {
        before()
        badge?.let { DictationStatusBadgeLine(it, details = badgeDetails, history = metricHistory) }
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

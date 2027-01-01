package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/** Current source rows are presentation snapshots, not archive content or historic
 * cached identity. Their scroll container is independent of the archive viewport;
 * the caller gives this strip an available-height constraint, not a row-count cap.
 *
 * Owner direction 2027-01-02: the live strip draws the pure shorthand rows only — no
 * status badge, metric details toggle, graph, counter, timer or dB line. */
@Composable
internal fun DictationLiveStrip(
    rows: List<DictationLiveRows.Row>,
    modifier: Modifier = Modifier,
    render: @Composable (DictationLiveRows.Row) -> Unit,
    slotDoc: UiSlotHost.Doc? = null,
) {
    // Default-OFF opt-in (appbot_ui_slot/enabled): null -> the existing live strip below, unchanged.
    val optInDoc = rememberUiSlotHomeDoc()
    val activeSlotDoc = slotDoc ?: optInDoc
    if (rows.isEmpty() && activeSlotDoc == null) return
    // The row being spoken is the last one: follow it unless the reader scrolled away.
    Column(modifier.fillMaxWidth().testTag("dictation_live_source_strip")
        .verticalScroll(rememberDictationTailScroll())) {
        if (activeSlotDoc != null) {
            UiSlotSurface(activeSlotDoc, Modifier.fillMaxWidth())
        } else {
            // Keep the section navigable for accessibility without spending a visible
            // line on a heading above already-labelled shorthand rows.
            Column(Modifier.fillMaxWidth().testTag("dictation_live_section_label")
                .semantics { stateDescription = "실시간 속기" }) {
                for (row in rows) key(row.key) { render(row) }
            }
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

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

private data class TimelineItem(
    val id: String,
    val at: Long,
    val entry: PrivateDictationArchive.Entry? = null,
    val status: DictationStatusEvents.Event? = null,
    val repeatCount: Int = 1,
)

private data class HistoryRequest(
    val anchor: PrivateDictationArchive.HistoryCursor? = null,
    val older: Boolean = true,
) { val latest get() = anchor == null }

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
    var workerLive by remember { mutableStateOf<DictationLiveRows.Snapshot?>(null) }
    var acousticEvidence by remember { mutableStateOf<DictationAcousticEvidence.View?>(null) }
    var reviewRows by remember { mutableStateOf(emptyList<WhisperReviewStore.View>()) }
    var statusRows by remember { mutableStateOf(emptyList<DictationStatusEvents.Event>()) }
    LaunchedEffect(Unit) {
        val acoustic = DictationAcousticEvidence.Observer()
        while (true) {
            val current = McpServer.instance?.dictationLiveSnapshot()
            workerLive = current
            acousticEvidence = acoustic.observe(current?.displayProgress(), SystemClock.elapsedRealtime())
            reviewRows = WhisperReviewStore.current.snapshot()
            if (kr.kivilab.appbot.BuildConfig.OFFLINE_DICTATION) {
                DictationStatusTimeline.events.weakCandidates(WhisperReviewStore.current.candidateCount())
                statusRows = DictationStatusTimeline.events.snapshot()
            }
            delay(100)
        }
    }
    val snapshot = preview?.let { DictationLiveRows.Snapshot(listOf(DictationLiveRows.Row(null, it)), null) }
        ?: workerLive
    val allLiveRows = snapshot?.displayRows().orEmpty()
    val allLiveProgress = snapshot?.displayProgress()
    var entries by remember { mutableStateOf(emptyList<PrivateDictationArchive.Entry>()) }
    var request by remember { mutableStateOf(HistoryRequest()) }
    var loadedRequest by remember { mutableStateOf<HistoryRequest?>(null) }
    var page by remember { mutableStateOf<PrivateDictationArchive.HistoryPage?>(null) }
    val latest = compact || request.latest
    val liveRows = if (latest) allLiveRows else emptyList()
    val liveProgress = allLiveProgress.takeIf { latest }
    val liveSlot = latest && snapshot?.showProgressSlot() == true
    val stageLabels = if (latest && preview == null) snapshot?.stages.orEmpty().map { it.label } else emptyList()
    // Do not place current/old acoustic evidence behind browsed history, external text
    // previews or an actual text row (which retains display priority).
    val visual = acousticEvidence.takeIf { (compact || followTranscript) && latest && preview == null && liveProgress != null }
    val orientationEnabled = (compact || followTranscript) && latest && preview == null && workerLive != null
    val orientation = rememberDictationOrientation(enabled = orientationEnabled)
    // Only availability changes recompose the status label; rotation geometry
    // continues to read the live sample in the draw phase.
    val hasLevelReference by remember(orientation) { derivedStateOf { orientation.value?.level != null } }
    val orientationLabel = if (hasLevelReference) R.string.dictation_orientation_level
        else R.string.dictation_orientation_reference
    val visualColor = MaterialTheme.colorScheme.onSurfaceVariant
    var archiveUnavailable by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<PrivateDictationArchive.Entry?>(null) }
    var refreshEpoch by remember { mutableStateOf(0L) }
    // Screen-scoped refresh; it never creates a transcript database.
    LaunchedEffect(context, compact, request, refreshEpoch) {
        val target = request
        val epoch = refreshEpoch
        while (true) {
            // Capture the revision before querying: a commit racing the query
            // must trigger a follow-up, even if the waiter is not registered yet.
            val observedRevision = DictationArchiveRefresh.current.currentRevision()
            val update = withContext(Dispatchers.IO) {
                try {
                    PrivateDictationArchive.openExisting(context)?.use { db ->
                        if (compact) PrivateDictationArchive.HistoryPage(db.recent(9), false, false)
                        else db.historyPage(target.anchor, target.older)
                    } ?: PrivateDictationArchive.HistoryPage(emptyList(),false,false)
                } catch (_: SQLiteException) { null }
            }
            if (target == request && epoch == refreshEpoch) {
                archiveUnavailable = update == null
                // On query failure, don't retain potentially stale private text.
                page = update
                entries = update?.entries().orEmpty()
                loadedRequest = target
            }
            // Keep the old poll for history and for a failed/unavailable query.
            // The latest authorized view can refresh promptly after a real append.
            if ((compact || target.latest) && update != null)
                DictationArchiveRefresh.current.awaitChange(observedRevision)
            else delay(1000)
        }
    }
    val notice = draft.result
    val orderedRows = DictationFeedOrder.rows(buildList {
        if (latest && notice != null) add(TimelineItem("notice", draft.submittedAt))
        if (latest) {
            // The compact feed only shows events in the visible recent-sentence
            // range, unless no sentence has arrived yet.
            val oldest = if (compact && loadedRequest == request && entries.isNotEmpty())
                entries.minOf { it.spokenAt() } else Long.MIN_VALUE
            val visibleStatus = if (compact && entries.isEmpty()) {
                // A status-only home preview shows the last activity and last known loss;
                // full status history remains in the scrollable records screen.
                listOfNotNull(statusRows.lastOrNull { it.error }, statusRows.lastOrNull()).distinctBy { it.id }
            } else statusRows.filter { it.at >= oldest }
            visibleStatus.forEach {
                add(TimelineItem("status:${it.id}", it.at, status = it))
            }
        }
        // An in-flight cursor change never renders the outgoing page as the incoming one.
        if (loadedRequest == request) entries.forEach { e ->
            add(TimelineItem("s:${e.session().length}:${e.session()}:${e.sequence()}", e.spokenAt(), e))
        }
    }, compact) { item ->
        DictationFeedRowKey(item.id, item.at, item.entry?.session(), item.entry?.sequence())
    }
    val rows = DictationFeedOrder.coalesceAdjacentStatus(orderedRows,
        { item -> item.status?.let { it.text to it.error } },
        { item, count -> item.copy(repeatCount = count) })
    val pageControls: @Composable () -> Unit = {
        if (!compact) {
            val ready = loadedRequest == request && !archiveUnavailable
            val current = page
            if (!latest || current?.hasOlder() == true || current?.hasNewer() == true) {
                Column(Modifier.fillMaxWidth().testTag("dictation_history_navigation")) {
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(enabled = ready && current?.hasOlder() == true, onClick = {
                            current?.entries()?.lastOrNull()?.let {
                                request = HistoryRequest(PrivateDictationArchive.HistoryCursor.from(it), true)
                            }
                        }, modifier = Modifier.testTag("dictation_history_older")) { Text("이전 기록") }
                        if (!latest) {
                            TextButton(enabled = ready && current?.hasNewer() == true, onClick = {
                                current?.entries()?.firstOrNull()?.let {
                                    request = HistoryRequest(PrivateDictationArchive.HistoryCursor.from(it), false)
                                }
                            }, modifier = Modifier.testTag("dictation_history_newer")) { Text("다음 기록") }
                            TextButton(onClick = { request = HistoryRequest() },
                                modifier = Modifier.testTag("dictation_history_latest")) { Text("최신 기록") }
                        }
                    }
                    if (!latest && ready && current?.entries()?.isEmpty() == true)
                        Text("이 페이지의 기록이 없어졌어요. 최신 기록을 선택해 주세요.",
                            style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    // Memo-like density: text's intrinsic measured height, not an action-sized
    // box. Font scale and line wrapping still apply; every sentence is a separate
    // accessible edit action keyed by its original archive row.
    val memoStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 14.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both),
    )
    val neutralShadow = dictationNeutralShadow(memoStyle)
    val editLabel = stringResource(R.string.dictation_edit_title)
    // Match exact visible rows after the recent-nine/page selection. Hints are
    // not speech classification. Exact digital silence is folded by default;
    // all other hints stay visible unless the owner explicitly folds this page.
    val matchedNoiseReviews = if (latest && loadedRequest == request && !archiveUnavailable)
        rows.mapNotNull { item ->
            item.entry?.takeUnless { it.eligible() }?.let {
                WhisperReviewStore.forUneditedRow(reviewRows, it.session(), it.sequence(),
                    it.spokenAt(), it.revision())
            }
        } else emptyList()
    val noiseSummary = WhisperReviewPresentation.noiseSummary(matchedNoiseReviews)
    // Retain an explicit fold while new candidates arrive in the same capture,
    // not across a replaced/ended review session or a browsed history page.
    var noiseMode by remember(request, reviewRows.firstOrNull()?.key?.session) {
        mutableStateOf(WhisperReviewPresentation.FoldMode.AUTO)
    }
    val hiddenNoiseKeys = WhisperReviewPresentation.hiddenNoiseKeys(matchedNoiseReviews, noiseMode)
    val shownRows = WhisperReviewPresentation.afterOwnerFold(rows, hiddenNoiseKeys, true) { item ->
        item.entry?.takeIf { !it.eligible() && it.revision() == 0L }?.let {
            DeferredRecognitionQueue.Key(it.session(), it.sequence(), it.spokenAt())
        }
    }
    val renderNoiseSummary: @Composable (String) -> Unit = { summary ->
        val folded = hiddenNoiseKeys.isNotEmpty()
        DictationNoiseSummaryRow(summary, folded, memoStyle) {
            noiseMode = if (folded) WhisperReviewPresentation.FoldMode.EXPANDED
                else WhisperReviewPresentation.FoldMode.OWNER_FOLDED
        }
    }
    val renderRow: @Composable (TimelineItem) -> Unit = { item ->
        val entry = item.entry
        if (entry != null) {
            val review = WhisperReviewStore.forUneditedRow(reviewRows, entry.session(), entry.sequence(),
                entry.spokenAt(), entry.revision())
            val uncertain = review?.uncertain == true
            val markColor = MaterialTheme.colorScheme.tertiary
            val line = DictationChatPresentation.confirmed(entry.displayedText())
            val scroll = rememberScrollState()
            Row(Modifier.fillMaxWidth().testTag("dictation_sentence_row")
                .clickable(role = Role.Button, onClickLabel = if (uncertain) "속삭속기 검토 및 $editLabel" else editLabel) { edit = entry },
                verticalAlignment = Alignment.CenterVertically) {
                Text(line.prefix, style = memoStyle.copy(shadow = neutralShadow), maxLines = 1, softWrap = false)
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(shadow = neutralShadow)) { append(line.text) }
                    if (uncertain) withStyle(SpanStyle(color = markColor)) { append(" ⓘ") }
                }, modifier = Modifier.weight(1f).horizontalScroll(scroll),
                    style = memoStyle, maxLines = 1, softWrap = false)
            }
        } else if (item.status != null) {
            DictationStatusEventRow(item.status, item.repeatCount, memoStyle)
        } else if (notice != null) AiNotificationStatus(notice, timelineSummary = true)
    }
    val renderLive: @Composable (DictationLiveRows.Row) -> Unit = { row ->
        DictationLiveSourceRow(row, memoStyle, stageLabels)
    }
    val renderProgress: @Composable (DictationLiveProgress?) -> Unit = { progress ->
        DictationLiveProgressRow(progress, memoStyle, visual, stageLabels)
    }
    if (compact) {
        Column(modifier.dictationOrientationBackdrop(orientation, orientationEnabled, visualColor)
            .dictationAcousticBackdrop(visual, visualColor).testTag("home_dictation_feed")) {
            header()
            if (orientationEnabled) Text(stringResource(orientationLabel),
                style = memoStyle, color = visualColor)
            liveRows.forEach { row -> androidx.compose.runtime.key(row.key) { renderLive(row) } }
            if (liveSlot) androidx.compose.runtime.key("live:unclassified") { renderProgress(liveProgress) }
            noiseSummary?.let { renderNoiseSummary(it) }
            if (archiveUnavailable) Text(stringResource(R.string.dictation_archive_unavailable))
            else if (rows.isEmpty()) Text(stringResource(R.string.dictation_home_empty))
            shownRows.forEach { row -> androidx.compose.runtime.key(row.id) { renderRow(row) } }
        }
    } else if (!followTranscript) {
        // The shared notification form must retain its existing newest-first order.
        Column(modifier) {
            pageControls()
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("local_dictation_timeline")) {
                item(key = "header") { header() }
                items(liveRows, key = { it.key }) { renderLive(it) }
                if (liveSlot) item(key = "live:unclassified") { renderProgress(liveProgress) }
                noiseSummary?.let { summary -> item(key = "noiseSummary") { renderNoiseSummary(summary) } }
                if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
                items(shownRows, key = { it.id }) { renderRow(it) }
            }
        }
    } else {
        val state = rememberLazyListState()
        var mode by remember { mutableStateOf(DictationFollowPolicy.Mode()) }
        var programmatic by remember { mutableStateOf(false) }
        val nearDistance = with(LocalDensity.current) { 96.dp.roundToPx() }
        // Only a user scroll changes follow mode: layout growth by itself must not disable it.
        LaunchedEffect(state, nearDistance, latest) {
            snapshotFlow {
                val info = state.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                val near = DictationFollowPolicy.nearTail(state.canScrollForward, last?.index,
                    last?.let { it.offset + it.size }, info.totalItemsCount, info.viewportEndOffset, nearDistance)
                Triple(state.isScrollInProgress, near, programmatic)
            }.collect { (scrolling, near, automatic) ->
                if (latest) mode = DictationFollowPolicy.observe(mode, scrolling, near, automatic)
            }
        }
        // Archive rows retain their own edit IDs. Only the full timeline is chronological.
        val chronological = shownRows.asReversed()
        val lastIndex = 1 + (if (archiveUnavailable) 1 else 0) + chronological.size + liveRows.size + (if (liveSlot) 1 else 0) + (if (noiseSummary != null) 1 else 0)
        LaunchedEffect(loadedRequest) {
            if (loadedRequest == request) {
                mode = DictationFollowPolicy.Mode()
                if (!latest) state.scrollToItem(lastIndex.coerceAtLeast(0))
            }
        }
        LaunchedEffect(lastIndex, chronological.lastOrNull()?.entry, chronological.lastOrNull()?.id, liveRows.map { it.key }, liveSlot, noiseSummary, mode, latest, loadedRequest) {
            if (latest && loadedRequest == request && mode.following && !mode.manualScroll && !state.isScrollInProgress && (chronological.isNotEmpty() || liveRows.isNotEmpty() || liveSlot)) {
                programmatic = true
                try { state.scrollToItem(lastIndex) }
                finally { programmatic = false }
            }
        }
        // Paging must stay reachable while reading either end of a long page.
        Column(modifier) {
            pageControls()
            if (orientationEnabled) Text(stringResource(orientationLabel),
                style = memoStyle, color = visualColor)
            Box(Modifier.weight(1f).fillMaxWidth().dictationOrientationBackdrop(orientation, orientationEnabled, visualColor)
                .dictationAcousticBackdrop(visual, visualColor)) {
                LazyColumn(Modifier.fillMaxSize().testTag("local_dictation_timeline"),
                    state = state) {
                    item(key = "header") { header() }
                    if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
                    items(chronological, key = { it.id }) { renderRow(it) }
                    items(liveRows, key = { it.key }) { renderLive(it) }
                    if (liveSlot) item(key = "live:unclassified") { renderProgress(liveProgress) }
                    noiseSummary?.let { summary -> item(key = "noiseSummary") { renderNoiseSummary(summary) } }
                    // Anchor to the true tail, even when the newest multiline row exceeds the viewport.
                    item(key = "timelineTail") { Spacer(Modifier.height(1.dp)) }
                }
                if (latest && !mode.following) TextButton(
                    onClick = { request = HistoryRequest(); mode = DictationFollowPolicy.Mode() },
                    modifier = Modifier.align(Alignment.BottomEnd).testTag("dictation_jump_latest"),
                ) { Text("최신 기록으로") }
            }
        }
    }
    edit?.let { selected ->
        var input by remember(selected) { mutableStateOf(selected.displayedText()) }
        var busy by remember(selected) { mutableStateOf(false) }
        var failed by remember(selected) { mutableStateOf(false) }
        // This effect exists only in the owner-opened edit dialog. Do not scan on capture
        // progress or poll the archive. If capture starts, cancel this one read; reopen to retry.
        var alternatives by remember(selected) { mutableStateOf<PrivateDictationArchive.ReviewAlternatives?>(null) }
        val openedEpoch = remember(selected) { refreshEpoch }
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
                    if (edit == selected && openedEpoch == refreshEpoch && captureIdle() && !cancellation.isCanceled)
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
            onDismissRequest = { if (!busy) edit = null },
            title = { Text(stringResource(R.string.dictation_edit_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    review?.let { WhisperReviewDetails(it) }
                    // Never prefill or insert these whole-text historical choices.
                    if (currentEntry == selected && openedEpoch == refreshEpoch) {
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
                                        changed
                                    }
                                } catch (_: SQLiteException) { null }
                            }
                            busy = false
                            if (saved == true) { refreshEpoch++; edit = null } else failed = true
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

@Composable
internal fun DictationNoiseSummaryRow(summary: String, folded: Boolean, memoStyle: TextStyle,
    onToggle: () -> Unit) {
    val action = if (folded) "원문 펼치기" else "후보 원문 접기"
    Text("$summary · $action", modifier = Modifier.fillMaxWidth().testTag("dictation_noise_summary")
        .clickable(role = Role.Button, onClickLabel = action, onClick = onToggle),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = memoStyle, softWrap = true)
}

@Composable
internal fun DictationStatusEventRow(event: DictationStatusEvents.Event, count: Int, memoStyle: TextStyle) {
    val statusText = event.text + if (count > 1) " ×$count" else ""
    Text(statusText, modifier = Modifier.fillMaxWidth().testTag("dictation_status_event"),
        color = if (event.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = memoStyle, softWrap = true)
}

@Composable
internal fun DictationLiveSourceRow(
    row: DictationLiveRows.Row,
    memoStyle: TextStyle,
    stageLabels: List<String> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val tentativeColor = MaterialTheme.colorScheme.onSurfaceVariant
    val neutralShadow = if (row.streamId == null) dictationNeutralShadow(memoStyle) else null
    val tentativeShadow = if (row.streamId == null) dictationNeutralShadow(memoStyle, tentativeColor) else null
    Box(modifier.fillMaxWidth()) {
        val progress = row.displayProgress()
        if (row.showProgress()) {
            DictationLiveProgressRow(progress, memoStyle,
                stageLabels = stageLabels.takeIf { row.streamId == null }.orEmpty())
        } else {
            // One independent, compact line per actual producer stream. Only genuine
            // recognizer text is displayed as text; source IDs are never guessed names.
            val line = DictationChatPresentation.live(row)
            val label = stringResource(R.string.dictation_live_unconfirmed)
            val running = stageLabels.takeIf { row.streamId == null }.orEmpty()
            val scroll = rememberScrollState()
            LaunchedEffect(line, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Row(Modifier.fillMaxWidth().testTag("local_dictation_live_preview")
                .semantics { stateDescription = (listOf(label) + running).joinToString(" · ") }, verticalAlignment = Alignment.CenterVertically) {
                Text(line.prefix, color = tentativeColor,
                    style = if (row.streamId == null) memoStyle.copy(shadow = tentativeShadow) else memoStyle,
                    maxLines = 1, softWrap = false)
                Text(buildAnnotatedString {
                    if (running.isNotEmpty()) withStyle(SpanStyle(color = tentativeColor)) {
                        append(running.joinToString(" · ") + " · ")
                    }
                    withStyle(SpanStyle(shadow = neutralShadow.takeIf { row.streamId == null })) { append(line.stable) }
                    withStyle(SpanStyle(color = tentativeColor, shadow = tentativeShadow.takeIf { row.streamId == null })) {
                        append(line.tentative)
                    }
                }, modifier = Modifier.weight(1f).horizontalScroll(scroll),
                    style = memoStyle, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
internal fun dictationNeutralShadow(style: TextStyle, foreground: Color =
    if (style.color == Color.Unspecified) LocalContentColor.current else style.color): Shadow? {
    val surface = MaterialTheme.colorScheme.surface
    if (surface == Color.Unspecified || foreground == Color.Unspecified ||
        surface.alpha != 1f || foreground.alpha != 1f) return null
    val density = LocalDensity.current
    val appearance = DictationNeutralShadow.appearance(surface.luminance(), foreground.luminance(), density.fontScale)
        ?: return null
    return with(density) {
        Shadow(Color.Gray.copy(alpha = appearance.alpha), Offset(0f, appearance.offsetDp.dp.toPx()),
            appearance.blurDp.dp.toPx())
    }
}

@Composable
internal fun DictationLiveProgressRow(
    progress: DictationLiveProgress?,
    memoStyle: androidx.compose.ui.text.TextStyle,
    acousticEvidence: DictationAcousticEvidence.View? = null,
    stageLabels: List<String> = emptyList(),
) {
    val line = DictationChatPresentation.pending(progress)
    val label = when (line.state) {
        DictationChatPresentation.State.UNCLASSIFIED -> stringResource(R.string.dictation_unclassified_live)
        DictationChatPresentation.State.WAITING -> stringResource(R.string.dictation_waiting_live)
        DictationChatPresentation.State.COLLECTING -> stringResource(R.string.dictation_collecting_live,
            checkNotNull(progress).tenths / 10, progress.tenths % 10)
        else -> stringResource(R.string.dictation_decoding_live)
    }
    // Base64 is an explicitly labeled acoustic signal only, never phonemes or
    // speculative words. A missing/unknown signal becomes an ellipsis.
    val spatialLabel = acousticEvidence?.let { stringResource(R.string.dictation_acoustic_space_unresolved) }
    val scroll = rememberScrollState()
    LaunchedEffect(line, spatialLabel, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().testTag("local_dictation_live_progress")
        .semantics {
            stateDescription = (listOfNotNull(label, "음향 속기 코드".takeIf { line.acoustic }, spatialLabel) + stageLabels).distinct().joinToString(" · ")
        }, verticalAlignment = Alignment.CenterVertically) {
        // Keep '=' directly adjacent to the acoustic code, with optional stage
        // labels preceding the complete signal inside the scrolling text.
        val inlinePrefix = stageLabels.isNotEmpty()
        if (!inlinePrefix) Text(line.prefix, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = memoStyle, maxLines = 1, softWrap = false)
        val signalText = buildAnnotatedString {
            if (inlinePrefix) {
                append(stageLabels.joinToString(" · ") + " · ")
                append(line.prefix)
            }
            append(line.text)
            spatialLabel?.let { withStyle(SpanStyle(fontSize = 11.sp)) { append(" · $it") } }
        }
        // Keep the optional label in the existing scrolling signal text, so it never
        // steals a fixed-width column from the transcript at large font scales.
        val tag = if (spatialLabel == null) Modifier else Modifier.testTag("dictation_acoustic_space_unresolved")
        Text(signalText, modifier = Modifier.weight(1f).horizontalScroll(scroll).then(tag),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = memoStyle,
            maxLines = 1, softWrap = false)
    }
}

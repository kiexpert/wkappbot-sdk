package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.kivilab.appbot.McpServer
import kr.kivilab.appbot.OwnPage
import kr.kivilab.appbot.R

private data class TimelineItem(
    val id: String,
    val at: Long,
    val entry: PrivateDictationArchive.Entry? = null,
)

private data class HistoryRequest(
    val anchor: PrivateDictationArchive.HistoryCursor? = null,
    val older: Boolean = true,
) { val latest get() = anchor == null }

/**
 * Dictation timeline (owner direction 2027-01-02).
 *
 * Compact mode is the Home dictation card: it draws the pure shorthand rows only — no
 * status badge/details toggle, metric graph, review overlay/noise summary, status event
 * rows, orientation text, external-ASR archive sentences or empty placeholder.
 *
 * The records screen (`followTranscript`) and the AI-notification screen keep their saved
 * archive rows and editor; the live strip below them is the same shorthand-only rows.
 */
@Composable
internal fun PrivateDictationTimeline(
    draft: AiNotificationDraft,
    modifier: Modifier,
    compact: Boolean = false,
    followTranscript: Boolean = false,
    header: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var workerLive by remember { mutableStateOf<DictationLiveRows.Snapshot?>(null) }
    var acousticEvidence by remember { mutableStateOf<DictationAcousticEvidence.View?>(null) }
    LaunchedEffect(Unit) {
        val acoustic = DictationAcousticEvidence.Observer()
        while (true) {
            val current = McpServer.instance?.dictationLiveSnapshot()
            workerLive = current
            acousticEvidence = acoustic.observe(current?.displayProgress(), SystemClock.elapsedRealtime())
            delay(100)
        }
    }
    val snapshot = workerLive
    val aliases = remember { DictationLiveRows.UnknownAliases() }
    val allLiveRows = aliases.project(snapshot)
    val unassignedTail = snapshot?.unassignedTail()
    val allLiveProgress = snapshot?.displayProgress()
    val visualColor = MaterialTheme.colorScheme.onSurfaceVariant
    val memoStyle = dictationMemoStyle(compact)
    val neutralShadow = dictationNeutralShadow(memoStyle)
    val renderLive: @Composable (DictationLiveRows.Row) -> Unit = { row ->
        val body: @Composable () -> Unit = {
            DictationLiveSourceRow(row, memoStyle,
                acousticEvidence = acousticEvidence.takeIf { row.streamId == null && !row.hasText },
                unassignedTail = unassignedTail?.takeIf { it.hostKey == row.key }?.progress)
        }
        row.utteranceOrdinal?.takeIf { it > 0 }?.let { ordinal ->
            Box(Modifier.fillMaxWidth().testTag("dictation_live_utterance_$ordinal")) { body() }
        } ?: body()
    }
    if (compact) {
        // Home dictation card: shorthand rows only, newest first like a chat.
        val visual = acousticEvidence.takeIf { allLiveProgress != null }
        SideEffect {
            OwnPage.current.report(OwnPage.TRANSCRIPT_ROWS,
                allLiveRows.count { DictationShorthandPresentation.recognized(it).isNotEmpty() })
        }
        DisposableEffect(Unit) { onDispose { OwnPage.current.report(OwnPage.TRANSCRIPT_ROWS, 0) } }
        DictationCompactFeed(allLiveRows.asReversed(),
            modifier.dictationAcousticBackdrop(visual, visualColor),
            before = header, renderLive = renderLive) {}
        return
    }
    var entries by remember { mutableStateOf(emptyList<PrivateDictationArchive.Entry>()) }
    var request by remember { mutableStateOf(HistoryRequest()) }
    var loadedRequest by remember { mutableStateOf<HistoryRequest?>(null) }
    var page by remember { mutableStateOf<PrivateDictationArchive.HistoryPage?>(null) }
    val latest = request.latest
    val liveRows = if (latest) allLiveRows else emptyList()
    var archiveUnavailable by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<PrivateDictationArchive.Entry?>(null) }
    var refreshEpoch by remember { mutableStateOf(0L) }
    // Screen-scoped refresh; it never creates a transcript database.
    LaunchedEffect(context, request, refreshEpoch) {
        val target = request
        val epoch = refreshEpoch
        while (true) {
            // Capture the revision before querying: a commit racing the query
            // must trigger a follow-up, even if the waiter is not registered yet.
            val observedRevision = DictationArchiveRefresh.current.currentRevision()
            val update = withContext(Dispatchers.IO) {
                try {
                    PrivateDictationArchive.openExisting(context)?.use { db ->
                        db.historyPage(target.anchor, target.older)
                    } ?: PrivateDictationArchive.HistoryPage(emptyList(), false, false)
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
            if (target.latest && update != null)
                DictationArchiveRefresh.current.awaitChange(observedRevision)
            else delay(1000)
        }
    }
    val notice = draft.result
    val orderedRows = DictationFeedOrder.rows(buildList {
        if (latest && notice != null) add(TimelineItem("notice", draft.submittedAt))
        // An in-flight cursor change never renders the outgoing page as the incoming one.
        if (loadedRequest == request) entries.forEach { e ->
            add(TimelineItem("s:${e.session().length}:${e.session()}:${e.sequence()}", e.spokenAt(), e))
        }
    }, false) { item ->
        DictationFeedRowKey(item.id, item.at, item.entry?.session(), item.entry?.sequence())
    }
    val shownRows = orderedRows
    val pageControls: @Composable () -> Unit = {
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
    val editLabel = stringResource(R.string.dictation_edit_title)
    val renderRow: @Composable (TimelineItem) -> Unit = { item ->
        val entry = item.entry
        if (entry != null) {
            val line = DictationChatPresentation.confirmed(entry.displayedText(), finalizedSentence = true,
                speakerLabel = SavedSentenceSpeakers.current.label(DeferredRecognitionQueue.Key(entry.session(), entry.sequence(), entry.spokenAt())))
            // Start at the newest suffix; retain a manual reading anchor.
            val scroll = rememberDictationTailScroll()
            Row(Modifier.fillMaxWidth().testTag("dictation_sentence_row")
                .clickable(role = Role.Button, onClickLabel = editLabel) { edit = entry },
                verticalAlignment = Alignment.CenterVertically) {
                Text(line.prefix, style = memoStyle.copy(shadow = neutralShadow), maxLines = 1, softWrap = false)
                DictationLeftEllipsis(scroll, memoStyle, MaterialTheme.colorScheme.onSurfaceVariant)
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(shadow = neutralShadow)) { append(line.text) }
                }, modifier = Modifier.weight(1f).horizontalScroll(scroll),
                    style = memoStyle, maxLines = 1, softWrap = false)
            }
        } else if (notice != null) AiNotificationStatus(notice, timelineSummary = true)
    }
    if (!followTranscript) {
        // The shared notification form must retain its existing newest-first order.
        Column(modifier) {
            pageControls()
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("local_dictation_timeline")) {
                item(key = "header") { header() }
                items(liveRows.asReversed(), key = { it.key }) { renderLive(it) }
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
        val lastIndex = 1 + (if (archiveUnavailable) 1 else 0) + chronological.size
        LaunchedEffect(loadedRequest) {
            if (loadedRequest == request) {
                mode = DictationFollowPolicy.Mode()
                if (!latest) state.scrollToItem(lastIndex.coerceAtLeast(0))
            }
        }
        LaunchedEffect(lastIndex, chronological.lastOrNull()?.entry, chronological.lastOrNull()?.id, mode, latest, loadedRequest) {
            if (latest && loadedRequest == request && mode.following && !mode.manualScroll && !state.isScrollInProgress && chronological.isNotEmpty()) {
                programmatic = true
                try { state.scrollToItem(lastIndex) }
                finally { programmatic = false }
            }
        }
        // Paging must stay reachable while reading either end of a long page.
        Column(modifier) {
            pageControls()
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()
                .dictationAcousticBackdrop(acousticEvidence.takeIf { latest && allLiveProgress != null }, visualColor)) {
                val liveHeight = maxHeight * .45f
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(Modifier.fillMaxSize().testTag("local_dictation_timeline"), state = state) {
                            item(key = "header") { header() }
                            if (archiveUnavailable) item(key = "archiveError") { Text(stringResource(R.string.dictation_archive_unavailable)) }
                            items(chronological, key = { it.id }) { renderRow(it) }
                            item(key = "timelineTail") { Spacer(Modifier.height(1.dp)) }
                        }
                        if (latest && !mode.following) TextButton(
                            onClick = { request = HistoryRequest(); mode = DictationFollowPolicy.Mode() },
                            modifier = Modifier.align(Alignment.BottomEnd).testTag("dictation_jump_latest"),
                        ) { Text("최신 기록으로") }
                    }
                    // Current live rows remain mounted through archive scrolling, and
                    // cannot consume the full archive viewport when many tracks arrive.
                    DictationLiveStrip(liveRows, Modifier.heightIn(max = liveHeight), renderLive)
                }
            }
        }
    }
    edit?.let { selected ->
        PrivateDictationEditDialog(context, scope, selected, entries,
            currentSelection = { edit }, currentRefreshEpoch = { refreshEpoch },
            onDismiss = { edit = null }, onSaved = { refreshEpoch++; edit = null })
    }
}

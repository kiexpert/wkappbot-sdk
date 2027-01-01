package kr.kivilab.appbot.ui

import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kr.kivilab.appbot.ActivityCardCore
import kr.kivilab.appbot.ActivityRecorder
import kr.kivilab.appbot.BrowserController

/**
 * Home's "최근 사용" strip: live browser tabs, recently called features and per-AI sessions as
 * cards in last-used order. Cards carry a stable key and animate their move with animateItem; a
 * 300 ms [ActivityCardCore.OrderGate] lets a new order in only after it has been stable, and a
 * badge/text refresh never reorders. The strip is its own LazyRow, so it never scrolls or jumps
 * the owner's list while they scroll. A browser slot card opens its tab; a feature or AI session
 * card is not clickable. Every label comes from [ActivityCardCore], already sanitized: no
 * password, URL query, token or mail body reaches a card.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeActivityCards(onOpenSlot: (Int) -> Unit) {
    // Snapshot only while the screen is at least STARTED: once the app is behind or the display is
    // off the loop suspends instead of waking every 0.5 s, and it takes one fresh snapshot on return.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember { activityCardsNow() }
    val latest by produceState(initialValue = initial, key1 = lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = activityCardsNow()
                delay(POLL_MS)
            }
        }
    }
    val gate = remember { ActivityCardCore.OrderGate() }
    val listState = rememberLazyListState()
    var cards by remember { mutableStateOf(gate.shown()) }
    LaunchedEffect(latest) {
        val now = SystemClock.elapsedRealtime()
        cards = gate.submit(now, latest)
        val wait = gate.pendingMs(now)
        if (wait > 0) {
            delay(wait)
            // Respect the owner's scroll: a reorder waits until the strip is no longer being scrolled.
            while (listState.isScrollInProgress) delay(100)
            cards = gate.submit(SystemClock.elapsedRealtime(), latest)
        }
    }
    // At the very start of the strip keep the new first card in view; a scrolled owner is never moved.
    LaunchedEffect(cards) {
        if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 && !listState.isScrollInProgress)
            listState.scrollToItem(0)
    }
    Column(modifier = Modifier.fillMaxWidth().testTag("home_activity_cards"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("최근 사용", style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("home_activity_title"))
        if (cards.isEmpty()) {
            Text("최근에 쓴 탭·기능·지능 세션이 여기에 정렬돼요",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("home_activity_empty"))
            return@Column
        }
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().testTag("home_activity_row"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(cards, key = { it.key }) { card ->
                // Only a browser slot card is a button: tapSlot is null for a feature or AI session
                // card, so it gets no click handler (no ripple, no button role for a screen reader).
                val tap = ActivityCardCore.tapSlot(card)
                ActivityCardItem(card, Modifier.width(176.dp).animateItem(), onClick = tap?.let { slot -> { onOpenSlot(slot) } })
            }
        }
    }
}

private const val POLL_MS = 500L

private fun activityCardsNow(): List<ActivityCardCore.Card> = ActivityCardCore.build(
    slots = BrowserController.activitySlots(),
    features = ActivityRecorder.features(),
    sessions = ActivityRecorder.sessions(),
)

@Composable
private fun ActivityCardItem(card: ActivityCardCore.Card, modifier: Modifier = Modifier, onClick: (() -> Unit)?) {
    val open = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Card(modifier = modifier.then(open).testTag("home_activity_card_${card.key}")) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(kindLabel(card.kind), style = MaterialTheme.typography.labelSmall, maxLines = 1)
            Text(card.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (card.detail.isEmpty()) card.state else "${card.state} · ${card.detail}",
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun kindLabel(kind: ActivityCardCore.Kind): String = when (kind) {
    ActivityCardCore.Kind.SLOT -> "브라우저 탭"
    ActivityCardCore.Kind.FEATURE -> "기능"
    ActivityCardCore.Kind.AI_SESSION -> "지능 세션"
}

package kr.kivilab.appbot.ui

import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
 * Home's "최근 사용" vertical feed: live browser tabs (slot 1..9), recently called features and AI
 * sessions as full-width rows, newest activity on top -- the same vertical, live re-sorting list
 * shape as the dictation box. Cards are direct items of the home LazyColumn with their stable key
 * and [Modifier.animateItem], so a new activity moves the card with Compose's own item animation
 * instead of a nested horizontal strip. A 300 ms [ActivityCardCore.OrderGate] lets a new order
 * in only after it stayed stable (a badge/text refresh never reorders).
 *
 * Gestures (pure state machine [ActivityCardCore.CardInteraction]):
 *  - single tap pins the card to the top for 5 s (a re-tap, a tap on another card, or the
 *    timeout releases it) so newer activity does not push it down;
 *  - double tap opens the card's full-screen view: the browser tab for a slot card, the session
 *    intervention view (with the owner notice box) for an AI session card.
 *
 * Every label comes from [ActivityCardCore], already sanitized: no password, URL query, token or
 * mail body reaches a card. The snapshot loop runs only while the screen is STARTED.
 */
internal class HomeActivityState internal constructor(
    val cards: List<ActivityCardCore.Card>,
    val pinnedKey: String?,
    val pinnedUntilMs: Long,
    private val interaction: ActivityCardCore.CardInteraction,
    private val onOpenSlotFullscreen: (Int) -> Unit,
    private val onOpenSessionFullscreen: (String) -> Unit,
    private val bump: () -> Unit,
) {
    /** A single tap pins this card on top for a few seconds, or releases it when it is already pinned. */
    internal fun singleTap(card: ActivityCardCore.Card) {
        interaction.onSingleTap(card.key, SystemClock.elapsedRealtime())
        bump()
    }

    /** A double tap opens the card's full-screen view (slot browser or session intervention); it never pins. */
    internal fun doubleTap(card: ActivityCardCore.Card) {
        val tap = interaction.onDoubleTap(card, SystemClock.elapsedRealtime())
        bump()
        if (tap !is ActivityCardCore.CardInteraction.Tap.OpenFullscreen) return
        when (val target = ActivityCardCore.fullscreenTarget(card)) {
            is ActivityCardCore.FullscreenTarget.Slot -> onOpenSlotFullscreen(target.slot)
            is ActivityCardCore.FullscreenTarget.Session -> onOpenSessionFullscreen(target.key)
            null -> {}
        }
    }
}

@Composable
internal fun rememberHomeActivityState(
    onOpenSlotFullscreen: (Int) -> Unit,
    onOpenSessionFullscreen: (String) -> Unit,
): HomeActivityState {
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
    val interaction = remember { ActivityCardCore.CardInteraction() }
    var gated by remember { mutableStateOf(gate.shown()) }
    var epoch by remember { mutableIntStateOf(0) }
    LaunchedEffect(latest) {
        val now = SystemClock.elapsedRealtime()
        gated = gate.submit(now, latest)
        val wait = gate.pendingMs(now)
        if (wait > 0) {
            delay(wait)
            gated = gate.submit(SystemClock.elapsedRealtime(), latest)
        }
    }
    // Reading epoch in the composition (below) makes a tap or a pin timeout recompose the feed at once.
    val now = SystemClock.elapsedRealtime()
    val cards = interaction.arrange(gated, now)
    val pinned = interaction.pinned(now)
    val pinnedUntil = interaction.pinnedUntil(now)
    LaunchedEffect(pinned, epoch) {
        val left = interaction.remainingMs(SystemClock.elapsedRealtime())
        if (pinned != null && left > 0) {
            delay(left)
            interaction.pinned(SystemClock.elapsedRealtime())
            epoch++
        }
    }
    // `epoch` is a LaunchedEffect key right above, so reading it during composition makes bump() recompose this scope.
    return HomeActivityState(cards, pinned, pinnedUntil, interaction, onOpenSlotFullscreen, onOpenSessionFullscreen) { epoch++ }
}

private const val POLL_MS = 500L

private fun activityCardsNow(): List<ActivityCardCore.Card> = ActivityCardCore.build(
    slots = BrowserController.activitySlots(),
    features = ActivityRecorder.features(),
    sessions = ActivityRecorder.sessions(),
)

/** Emits the feed title, the empty line, or one full-width card item per card, in display order (pinned first). */
internal fun LazyListScope.homeActivityCards(state: HomeActivityState) {
    item(key = "home_activity_title") {
        Text("최근 사용", style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.fillMaxWidth().testTag("home_activity_title"))
    }
    if (state.cards.isEmpty()) {
        item(key = "home_activity_empty") {
            Text("최근에 쓴 세션과 웹탭이 여기에 세로로 정렬돼요",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().testTag("home_activity_empty"))
        }
        return
    }
    items(state.cards, key = { it.key }) { card ->
        HomeActivityCardRow(card, pinned = card.key == state.pinnedKey, state = state,
            modifier = Modifier.fillMaxWidth().animateItem())
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeActivityCardRow(card: ActivityCardCore.Card, pinned: Boolean, state: HomeActivityState, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.testTag("home_activity_card_${card.key}"),
        colors = if (pinned) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .combinedClickable(onClick = { state.singleTap(card) }, onDoubleClick = { state.doubleTap(card) })
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(kindLabel(card.kind), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                Text(if (pinned) "고정" else ActivityCardCore.clockText(card.lastUsedAt),
                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    modifier = Modifier.testTag("home_activity_time_${card.key}"))
            }
            Text(card.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (card.detail.isEmpty()) card.state else "${card.state} · ${card.detail}",
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun kindLabel(kind: ActivityCardCore.Kind): String = when (kind) {
    ActivityCardCore.Kind.SLOT -> "웹탭"
    ActivityCardCore.Kind.FEATURE -> "기능"
    ActivityCardCore.Kind.AI_SESSION -> "세션"
}

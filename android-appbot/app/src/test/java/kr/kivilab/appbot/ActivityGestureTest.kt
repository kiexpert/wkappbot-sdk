package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for the home feed gesture state machine: single-tap pin on top for 5 s, double-tap full screen. */
class ActivityGestureTest {
    private val a = ActivityCardCore.Card("session:claude:a", ActivityCardCore.Kind.AI_SESSION, "claude", "유휴", 100, detail = "도구 1회")
    private val b = ActivityCardCore.Card("session:claude:b", ActivityCardCore.Kind.AI_SESSION, "claude", "유휴", 200, detail = "도구 1회")
    private val tab = ActivityCardCore.Card("tab:2", ActivityCardCore.Kind.SLOT, "브라우저 2 · naver.com", "완료", 150, slot = 2)
    private val feature = ActivityCardCore.Card("feature:dictation", ActivityCardCore.Kind.FEATURE, "속삭속기", "완료", 300, detail = "기능")

    @Test fun singleTapPinsCardOnTopAndNewerActivityDoesNotPushItDown() {
        val g = ActivityCardCore.CardInteraction(5_000)
        val base = listOf(b, tab, a) // newest first
        assertEquals(base, g.arrange(base, 0))
        g.onSingleTap(a.key, 1_000)
        assertEquals(a.key, g.pinned(1_000))
        assertEquals(6_000L, g.pinnedUntil(1_000))
        assertEquals(5_000L, g.remainingMs(1_000))
        // Even if another card becomes newest (or the whole base order changes), the pinned card stays on top.
        val newer = listOf(feature, b, tab, a)
        assertEquals(listOf(a.key, feature.key, b.key, tab.key), g.arrange(newer, 1_100).map { it.key })
        // The other cards keep their relative order.
        assertEquals(listOf(a.key, b.key, tab.key), g.arrange(listOf(b, a, tab), 1_200).map { it.key })
        // At the very last millisecond of the TTL it is still pinned.
        assertEquals(a.key, g.pinned(5_999))
        assertEquals(listOf(a.key, b.key, tab.key), g.arrange(listOf(b, a, tab), 5_999).map { it.key })
    }

    @Test fun reTapReleasesThePinImmediately() {
        val g = ActivityCardCore.CardInteraction(5_000)
        g.onSingleTap(a.key, 1_000)
        assertEquals(a.key, g.pinned(1_500))
        val released = g.onSingleTap(a.key, 2_000)
        assertEquals(ActivityCardCore.CardInteraction.Tap.Pinned(null, 0L), released)
        assertNull(g.pinned(2_000))
        assertEquals(0L, g.remainingMs(2_000))
        assertEquals(listOf(b, tab, a), g.arrange(listOf(b, tab, a), 2_000))
    }

    @Test fun pinExpiresOnItsOwnAfterTheTtl() {
        val g = ActivityCardCore.CardInteraction(5_000)
        g.onSingleTap(tab.key, 1_000)
        assertEquals(6_000L, g.pinnedUntil(1_000))
        assertNull(g.pinned(6_000))
        assertEquals(0L, g.pinnedUntil(6_000))
        assertEquals(0L, g.remainingMs(6_000))
        // After the timeout the newest activity sorts first again.
        assertEquals(listOf(feature, b, tab, a), g.arrange(listOf(feature, b, tab, a), 6_000))
    }

    @Test fun tappingAnotherCardMovesThePinWithAFreshTtl() {
        val g = ActivityCardCore.CardInteraction(5_000)
        g.onSingleTap(a.key, 1_000)
        g.onSingleTap(b.key, 3_000)
        assertEquals(b.key, g.pinned(3_000))
        assertEquals(8_000L, g.pinnedUntil(3_000))
        assertEquals(listOf(b.key, a.key, tab.key), g.arrange(listOf(a, b, tab), 3_100).map { it.key })
        // The old card's timeout would have been 6_000; the new pin lives until 8_000.
        assertEquals(b.key, g.pinned(7_000))
        assertNull(g.pinned(8_000))
    }

    @Test fun aPinWhoseCardDisappearedIsDropped() {
        val g = ActivityCardCore.CardInteraction(5_000)
        g.onSingleTap(tab.key, 1_000)
        assertEquals(tab.key, g.pinned(1_100))
        // The tab was closed: the card is gone from the snapshot, so the pin is released and the rest keep sorting.
        assertEquals(listOf(b, a), g.arrange(listOf(b, a), 1_200))
        assertNull(g.pinned(1_200))
        // An empty feed is fine while pinned too.
        g.onSingleTap(a.key, 2_000)
        assertEquals(emptyList<ActivityCardCore.Card>(), g.arrange(emptyList(), 2_100))
        assertNull(g.pinned(2_100))
    }

    @Test fun doubleTapOpensFullscreenAndNeverPins() {
        val g = ActivityCardCore.CardInteraction(5_000)
        assertEquals(ActivityCardCore.CardInteraction.Tap.OpenFullscreen(tab.key), g.onDoubleTap(tab, 1_000))
        assertNull(g.pinned(1_000))
        assertEquals(ActivityCardCore.CardInteraction.Tap.OpenFullscreen(a.key), g.onDoubleTap(a, 1_100))
        assertNull(g.pinned(1_100))
        // A feature card has no full-screen view: the double tap does nothing and still never pins.
        assertEquals(ActivityCardCore.CardInteraction.Tap.None, g.onDoubleTap(feature, 1_200))
        assertNull(g.pinned(1_200))
        // A double tap does not undo an existing pin (only its timeout, a re-tap or another card's tap does).
        g.onSingleTap(b.key, 2_000)
        g.onDoubleTap(tab, 2_100)
        assertEquals(b.key, g.pinned(2_100))
        // The target of an open-fullscreen double tap is the slot or the session card's key.
        assertEquals(ActivityCardCore.FullscreenTarget.Slot(2), ActivityCardCore.fullscreenTarget(tab))
        assertEquals(ActivityCardCore.FullscreenTarget.Session(a.key), ActivityCardCore.fullscreenTarget(a))
        assertTrue(ActivityCardCore.fullscreenTarget(feature) == null)
    }

    @Test fun pinnedCardIsStillTheFirstCardInTheBuiltListAndKeepsItsCardData() {
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(2, "naver.com", TabStatus.DONE, 500)),
            features = emptyList(),
            sessions = listOf(ActivityCardCore.Session("", "claude", "a", "claude-code", "idle", 1, 100)),
        )
        val g = ActivityCardCore.CardInteraction(5_000)
        val older = cards.first { it.kind == ActivityCardCore.Kind.AI_SESSION }
        g.onSingleTap(older.key, 10)
        val arranged = g.arrange(cards, 20)
        assertEquals(listOf(older.key, "tab:2"), arranged.map { it.key })
        assertEquals(older, arranged.first())
    }
}

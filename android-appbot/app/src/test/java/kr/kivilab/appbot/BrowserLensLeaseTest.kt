package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserLensLeaseTest {
    /** Fake clock; every API call also takes an explicit nowMs, so tests stay deterministic. */
    private var now = 0L
    private fun lease(ms: Long = BrowserLensLease.DEFAULT_LEASE_MS) = BrowserLensLease(ms, LeaseClock { now })

    private fun granted(r: LeaseAnswer?): LeaseAnswer.Granted {
        assertTrue("expected Granted but was $r", r is LeaseAnswer.Granted)
        return r as LeaseAnswer.Granted
    }

    private fun busy(r: LeaseAnswer?): LeaseAnswer.Busy {
        assertTrue("expected Busy but was $r", r is LeaseAnswer.Busy)
        return r as LeaseAnswer.Busy
    }

    @Test fun freeLensIsGrantedAtOnceAndSameOwnerRenewsIdempotently() {
        val l = lease()
        now = 1_000
        val first = granted(l.request(1, "ai-a", 1_000))
        assertEquals(LeaseAnswer.Granted(1, "ai-a", 5_000, 4_000), first)
        val s = l.summary()
        assertEquals(1, s.activeTabId)
        assertEquals(0, s.waitingCount)
        assertFalse(s.pinned)
        assertFalse(s.pausedByHuman)
        assertEquals(4_000, s.remainingMs)
        assertEquals("", s.waiterChip)

        // Duplicate request from the holder: renewed in place, never queued.
        now = 2_000
        val dup = granted(l.request(1, "ai-a", 2_000))
        assertEquals(6_000, dup.expiresAtMs)
        assertEquals(0, l.summary().waitingCount)
        assertEquals(4_000, l.summary().remainingMs)

        // Same owner on another tab: wins at once and moves the active tab.
        now = 2_500
        val moved = granted(l.request(2, "ai-a", 2_500))
        assertEquals(2, moved.tabId)
        assertEquals(6_500, moved.expiresAtMs)
        assertEquals(2, l.summary().activeTabId)
        assertEquals(0, l.summary().waitingCount)
    }

    @Test fun leaseLengthClampsBetweenThreeAndFiveSeconds() {
        assertEquals(4_000L, BrowserLensLease.DEFAULT_LEASE_MS)
        assertEquals(3_000L, BrowserLensLease.MIN_LEASE_MS)
        assertEquals(5_000L, BrowserLensLease.MAX_LEASE_MS)
        assertTrue(BrowserLensLease.DEFAULT_LEASE_MS in BrowserLensLease.MIN_LEASE_MS..BrowserLensLease.MAX_LEASE_MS)

        assertEquals(3_000L, lease(100).leaseMs)
        assertEquals(3_000L, lease(0).leaseMs)
        assertEquals(5_000L, lease(60_000).leaseMs)
        assertEquals(3_500L, lease(3_500).leaseMs)
        assertEquals(4_000L, lease().leaseMs)

        // The clamped length is what expiresAtMs uses.
        val low = lease(100)
        assertEquals(10L + 3_000L, granted(low.request(1, "ai-a", 10)).expiresAtMs)
        val high = lease(60_000)
        assertEquals(10L + 5_000L, granted(high.request(1, "ai-a", 10)).expiresAtMs)
    }

    @Test fun busyReportsExactRemainingTimeAndFifoQueuePosition() {
        val l = lease()
        granted(l.request(1, "ai-a", 1_000)) // expires 5_000

        assertEquals(LeaseAnswer.Busy(1, 3_000, 1), busy(l.request(2, "ai-b", 2_000)))
        assertEquals(LeaseAnswer.Busy(1, 2_800, 2), busy(l.request(3, "ai-c", 2_200)))
        // A different owner asking for the holder's own tab still waits its turn.
        assertEquals(LeaseAnswer.Busy(1, 2_700, 3), busy(l.request(1, "ai-d", 2_300)))
        // A retry from a waiter keeps its place instead of stacking a second entry.
        assertEquals(LeaseAnswer.Busy(1, 2_700, 1), busy(l.request(2, "ai-b", 2_300)))
        assertEquals(3, l.summary().waitingCount)

        assertEquals(LeaseAnswer.Busy(1, 2_500, 4), busy(l.request(4, "ai-e", 2_500)))
        now = 2_500
        val s = l.summary()
        assertEquals(1, s.activeTabId)
        assertEquals(4, s.waitingCount)
        assertEquals(2_500, s.remainingMs)
        assertEquals("+4 대기", s.waiterChip)
    }

    @Test fun earlyReleasePromotesTheNextWaiterImmediately() {
        val l = lease()
        granted(l.request(1, "ai-a", 0)) // expires 4_000
        busy(l.request(2, "ai-b", 100))
        busy(l.request(3, "ai-c", 200))

        // A wrong owner cannot release someone else's lease and does not touch the queue.
        assertNull(l.release(1, "ai-b", 300))
        assertEquals(1, l.summary().activeTabId)
        assertEquals(2, l.summary().waitingCount)

        now = 1_000
        val next = granted(l.release(1, "ai-a", 1_000))
        assertEquals(LeaseAnswer.Granted(2, "ai-b", 5_000, 4_000), next)
        assertEquals(2, l.summary().activeTabId)
        assertEquals(1, l.summary().waitingCount)
        assertEquals(4_000, l.summary().remainingMs)

        // Releasing again is a harmless no-op and never disturbs later waiters.
        assertNull(l.release(1, "ai-a", 1_100))

        now = 2_000
        val third = granted(l.release(2, "ai-b", 2_000))
        assertEquals(LeaseAnswer.Granted(3, "ai-c", 6_000, 4_000), third)
        assertEquals(0, l.summary().waitingCount)

        now = 2_500
        assertNull(l.release(3, "ai-c", 2_500))
        assertEquals(0, l.summary().activeTabId)
        assertEquals(0, l.summary().remainingMs)
        assertNull(l.release(3, "ai-c", 2_600)) // idempotent with nobody holding
    }

    @Test fun releaseCancelsOnlyThatPendingWaitRequest() {
        val l = lease()
        granted(l.request(1, "ai-a", 0))
        busy(l.request(2, "ai-b", 100)) // position 1
        busy(l.request(3, "ai-c", 200)) // position 2

        // A waiter withdraws: the queue closes the gap, the holder keeps the lens.
        assertNull(l.release(2, "ai-b", 300))
        assertEquals(1, l.summary().activeTabId)
        assertEquals(1, l.summary().waitingCount)
        assertEquals(LeaseAnswer.Busy(1, 3_700, 2), busy(l.request(4, "ai-d", 300)))
        assertEquals(LeaseAnswer.Busy(1, 3_700, 1), busy(l.request(3, "ai-c", 300)))

        // The withdrawn waiter is not promoted when the holder leaves.
        val next = granted(l.release(1, "ai-a", 500))
        assertEquals(3, next.tabId)
        assertEquals("ai-c", next.ownerId)
    }

    @Test fun expiredHolderRequeuesToTheBackAndTabsRotateRoundRobin() {
        val l = lease()
        granted(l.request(1, "ai-a", 0)) // expires 4_000
        busy(l.request(2, "ai-b", 100)) // queue [B]
        busy(l.request(3, "ai-c", 200)) // queue [B, C]

        // 1ms before expiry nothing happens.
        assertNull(l.tick(3_999))
        assertEquals(1, l.summary().activeTabId)
        assertEquals(2, l.summary().waitingCount)

        // Expiry: A goes to the back (queue [C, A]) and B takes the lens at once.
        val g1 = granted(l.tick(4_000))
        assertEquals(LeaseAnswer.Granted(2, "ai-b", 8_000, 4_000), g1)
        // Idempotent re-requests read the queue order without changing it.
        assertEquals(LeaseAnswer.Busy(2, 4_000, 1), busy(l.request(3, "ai-c", 4_000)))
        assertEquals(LeaseAnswer.Busy(2, 4_000, 2), busy(l.request(1, "ai-a", 4_000)))
        assertEquals(2, l.summary().waitingCount)

        // Three tabs rotate strictly in FIFO order: B -> C -> A -> B -> C -> A.
        val grantedTabs = mutableListOf(2)
        for (t in listOf(8_000L, 12_000L, 16_000L, 20_000L, 24_000L)) {
            val g = granted(l.tick(t))
            grantedTabs += g.tabId
            assertEquals(t + 4_000, g.expiresAtMs)
            assertEquals(g.tabId, l.summary().activeTabId)
            assertEquals(2, l.summary().waitingCount)
            assertNull(l.tick(t + 1)) // still valid one ms later
        }
        assertEquals(listOf(2, 3, 1, 2, 3, 1), grantedTabs)
        // Every tab got the same number of slices: no starvation, no monopoly.
        assertEquals(listOf(1 to 2, 2 to 2, 3 to 2), grantedTabs.groupingBy { it }.eachCount().toSortedMap().map { it.key to it.value })
        // And the queue came back around to its starting order [B, C] behind A.
        assertEquals(LeaseAnswer.Busy(1, 4_000, 1), busy(l.request(2, "ai-b", 24_000)))
        assertEquals(LeaseAnswer.Busy(1, 4_000, 2), busy(l.request(3, "ai-c", 24_000)))
    }

    @Test fun oneShotOwnerIsDroppedInsteadOfRequeued() {
        val l = lease()
        granted(l.request(1, "ai-a", 0, requeue = false)) // one slice only
        busy(l.request(2, "ai-b", 100, requeue = false))
        busy(l.request(3, "ai-c", 200)) // unfinished work: requeue = true

        val g1 = granted(l.tick(4_000))
        assertEquals(LeaseAnswer.Granted(2, "ai-b", 8_000, 4_000), g1)
        assertEquals(1, l.summary().waitingCount) // A was dropped; only C waits behind B
        assertEquals(LeaseAnswer.Busy(2, 3_000, 1), busy(l.request(3, "ai-c", 5_000)))
        assertEquals(1, l.summary().waitingCount) // a retry keeps its place

        val g2 = granted(l.tick(8_000))
        assertEquals(LeaseAnswer.Granted(3, "ai-c", 12_000, 4_000), g2)
        assertEquals(0, l.summary().waitingCount) // B was dropped; C is now alone

        // C still has work when its slice ends: requeued, and alone in line, granted again.
        val g3 = granted(l.tick(12_000))
        assertEquals(LeaseAnswer.Granted(3, "ai-c", 16_000, 4_000), g3)
    }

    @Test fun humanPreemptYieldsTheAiInstantlyEvenOnAPinnedTab() {
        val l = lease()
        granted(l.request(1, "ai-a", 500)) // expires 4_500
        l.setPin(1, true)
        assertTrue(l.isPinned(1))

        // Pinned: the expiry tick holds the lease and keeps it alive.
        assertNull(l.tick(4_500))
        now = 4_500
        val held = l.summary()
        assertEquals(1, held.activeTabId)
        assertTrue(held.pinned)
        assertFalse(held.pausedByHuman)
        assertEquals(4_000, held.remainingMs)

        // A human tap wins at once, pinned or not; the AI holder is paused into the queue tail.
        now = 4_600
        val pre = l.humanPreempt(2, 4_600)
        assertEquals(2, pre.activeTabId)
        assertTrue(pre.pausedByHuman)
        assertFalse(pre.pinned) // the human's own tab is not pinned
        assertEquals(0, pre.remainingMs) // a human claim never expires
        assertEquals(1, pre.waitingCount) // A paused at the back

        // While the human drives, AI requests wait behind the paused holder and report 0 remaining.
        assertEquals(LeaseAnswer.Busy(2, 0, 2), busy(l.request(3, "ai-c", 4_700)))
        assertNull(l.tick(999_999)) // the human lease never expires
        assertEquals(2, l.summary().activeTabId)
        assertTrue(l.summary().pausedByHuman)
        assertEquals(2, l.summary().waitingCount)

        // When the human lets go, Round-Robin resumes with the paused, pinned holder first.
        now = 4_800
        val resumed = granted(l.humanRelease(4_800))
        assertEquals(LeaseAnswer.Granted(1, "ai-a", 8_800, 4_000), resumed)
        val after = l.summary()
        assertEquals(1, after.activeTabId)
        assertFalse(after.pausedByHuman)
        assertTrue(after.pinned)
        assertEquals(1, after.waitingCount) // C still waits behind the pinned tab

        // Pinned again: AI auto-switch is blocked until the pin is cleared.
        assertNull(l.tick(8_800))
        assertEquals(1, l.summary().activeTabId)
        assertNull(l.tick(12_800))
        assertEquals(1, l.summary().activeTabId)

        l.setPin(1, false)
        assertFalse(l.isPinned(1))
        val next = granted(l.tick(16_800))
        assertEquals(3, next.tabId)
        assertEquals(1, l.summary().waitingCount) // expired pinned A went to the back behind C
        assertEquals(LeaseAnswer.Busy(3, 4_000, 1), busy(l.request(1, "ai-a", 16_800)))
    }

    @Test fun pinnedTabBlocksAiAutoSwitchUntilUnpinned() {
        val l = lease()
        granted(l.request(1, "ai-a", 0)) // expires 4_000
        l.setPin(1, true)

        // Another AI queues but the pinned holder is not switched out.
        assertEquals(LeaseAnswer.Busy(1, 3_500, 1), busy(l.request(2, "ai-b", 500)))
        assertNull(l.tick(4_000))
        now = 4_000
        val s = l.summary()
        assertEquals(1, s.activeTabId)
        assertTrue(s.pinned)
        assertEquals(1, s.waitingCount)
        assertEquals(4_000, s.remainingMs) // renewed by the pinned tick

        // Unpin: normal lease again — expires at its renewed deadline, not before.
        l.setPin(1, false)
        assertFalse(l.isPinned(1))
        assertNull(l.tick(4_000))
        assertEquals(1, l.summary().activeTabId)
        val next = granted(l.tick(8_000))
        assertEquals(LeaseAnswer.Granted(2, "ai-b", 12_000, 4_000), next)
        assertEquals(2, l.summary().activeTabId)
        assertEquals(1, l.summary().waitingCount) // A re-queued at the back after its expiry
        assertFalse(l.summary().pinned)

        // Pin does not block the human either: tapping that same pinned tab preempts instantly.
        l.setPin(2, true)
        now = 8_100
        val human = l.humanPreempt(2, 8_100)
        assertEquals(2, human.activeTabId)
        assertTrue(human.pausedByHuman)
    }

    @Test fun headerSummaryChipAndRemainingTrackTheClock() {
        val l = lease()
        val empty = l.summary()
        assertEquals(LeaseSummary(0, 0, false, false, 0), empty)
        assertEquals("", empty.waiterChip)

        granted(l.request(1, "ai-a", 0)) // expires 4_000
        now = 600
        assertEquals(3_400, l.summary().remainingMs)
        now = 1_200
        assertEquals(2_800, l.summary().remainingMs)

        busy(l.request(2, "ai-b", 1_200))
        assertEquals("+1 대기", l.summary().waiterChip)
        busy(l.request(3, "ai-c", 1_300))
        assertEquals(2, l.summary().waitingCount)
        assertEquals("+2 대기", l.summary().waiterChip)

        // Expired but not ticked yet: the chip shows 0 time left, the holder is still active.
        now = 4_000
        assertEquals(0, l.summary().remainingMs)
        assertEquals(1, l.summary().activeTabId)

        // Human takeover: paused flag on, timer off, the AI holder counts as waiting.
        val pre = l.humanPreempt(9, 4_000)
        assertTrue(pre.pausedByHuman)
        assertEquals(9, pre.activeTabId)
        assertEquals(0, pre.remainingMs)
        assertEquals(3, pre.waitingCount) // B, C, then the paused A at the back
        assertEquals("+3 대기", pre.waiterChip)
    }

    @Test fun defaultClockProducesALiveFourSecondSummary() {
        val l = BrowserLensLease()
        assertEquals(4_000L, l.leaseMs)
        val t = System.currentTimeMillis()
        val g = granted(l.request(1, "ai-a", t))
        assertEquals(t + 4_000, g.expiresAtMs)
        val s = l.summary()
        assertEquals(1, s.activeTabId)
        assertNotNull(s)
        assertTrue("remaining ${s.remainingMs}", s.remainingMs in 1..4_000)
        assertFalse(s.pausedByHuman)
        assertEquals(0, s.waitingCount)
    }

    // ---- Lens deck layout: the active card stays fixed in front, waiters peek diagonally behind ----

    @Test fun deckWithNoWaitersShowsOnlyTheFixedFrontCard() {
        val active = LensDeckTab(1, "Docs")
        val d = BrowserLensLease.computeLensDeckLayout(active, emptyList())
        assertEquals(0, d.overflowCount)
        assertEquals("", d.overflowChip)
        assertEquals(1, d.cards.size)
        assertEquals(LensDeckCard(1, "Docs", 0, 0, 0, 0.82f, true, false), d.cards[0])
    }

    @Test fun deckPlacesOneAndTwoWaitersDiagonallyBehindTheFront() {
        val active = LensDeckTab(1, "Active")
        val w1 = LensDeckTab(2, "Login")
        val w2 = LensDeckTab(3, "Cart")

        val one = BrowserLensLease.computeLensDeckLayout(active, listOf(w1))
        assertEquals(listOf(0, 1), one.cards.map { it.z })
        assertEquals(listOf(1, 2), one.cards.map { it.tabId })
        assertEquals(0, one.overflowCount)
        assertEquals(LensDeckCard(2, "Login", 1, -12, 14, 0.58f, false, false), one.cards[1])

        val two = BrowserLensLease.computeLensDeckLayout(active, listOf(w1, w2))
        assertEquals(listOf(0, 1, 2), two.cards.map { it.z })
        assertEquals(listOf(1, 2, 3), two.cards.map { it.tabId })
        assertEquals(LensDeckCard(3, "Cart", 2, -24, 28, 0.42f, false, false), two.cards[2])
        assertEquals(0, two.overflowCount)

        // Front stays anchored and opaque-ish; alpha falls strictly and offsets step inward (left, down).
        val front = two.cards[0]
        assertEquals(0, front.dxDp)
        assertEquals(0, front.dyDp)
        assertTrue(front.alpha > two.cards[1].alpha && two.cards[1].alpha > two.cards[2].alpha)
        assertEquals(listOf(0, -12, -24), two.cards.map { it.dxDp })
        assertEquals(listOf(0, 14, 28), two.cards.map { it.dyDp })
        assertTrue(front.showCrop)
        assertTrue(two.cards.drop(1).all { !it.showCrop })
    }

    @Test fun deckCapsVisibleCardsAtMaxAndCountsOverflow() {
        val active = LensDeckTab(1, "A")
        val waiting = (2..6).map { LensDeckTab(it, "tab-$it") } // 5 waiters

        val d = BrowserLensLease.computeLensDeckLayout(active, waiting)
        assertEquals(3, d.cards.size)
        assertEquals(listOf(0, 1, 2), d.cards.map { it.z })
        assertEquals(listOf(1, 2, 3), d.cards.map { it.tabId }) // first two waiters, FIFO order
        assertEquals(3, d.overflowCount) // 1 active + 5 waiting - 3 visible = 3
        assertEquals("+3", d.overflowChip)

        val three = BrowserLensLease.computeLensDeckLayout(active, (2..4).map { LensDeckTab(it, "t$it") })
        assertEquals(3, three.cards.size)
        assertEquals(2, three.cards[2].z)
        assertEquals(1, three.overflowCount)
        assertEquals("+1", three.overflowChip)
    }

    @Test fun maxVisibleChangesVisibleCountAndOverflowExactly() {
        val active = LensDeckTab(1, "A")
        val waiting = (2..6).map { LensDeckTab(it, "t$it") } // 5 waiters

        val one = BrowserLensLease.computeLensDeckLayout(active, waiting, maxVisible = 1)
        assertEquals(listOf(1), one.cards.map { it.tabId })
        assertEquals(0, one.cards[0].z)
        assertEquals(5, one.overflowCount)
        assertEquals("+5", one.overflowChip)

        val five = BrowserLensLease.computeLensDeckLayout(active, waiting, maxVisible = 5)
        assertEquals(listOf(1, 2, 3, 4, 5), five.cards.map { it.tabId })
        assertEquals(listOf(0, 1, 2, 3, 4), five.cards.map { it.z })
        assertEquals(1, five.overflowCount)
        assertEquals("+1", five.overflowChip)
        // Deeper cards keep dimming and stepping inward, never past the floor.
        assertTrue(five.cards[3].alpha < five.cards[2].alpha)
        assertTrue(five.cards[3].alpha >= BrowserLensLease.DECK_MIN_ALPHA)
        assertTrue(five.cards[4].alpha >= BrowserLensLease.DECK_MIN_ALPHA)
        assertEquals(-12 * 4, five.cards[4].dxDp)
        assertEquals(14 * 4, five.cards[4].dyDp)
        assertTrue(five.cards.drop(1).all { !it.showCrop })

        // A maxVisible below 1 still leaves the front card and counts every waiter as overflow.
        val zero = BrowserLensLease.computeLensDeckLayout(active, waiting, maxVisible = 0)
        assertEquals(1, zero.cards.size)
        assertEquals(0, zero.cards[0].z)
        assertEquals(5, zero.overflowCount)

        // No active tab: there is no deck to draw.
        val none = BrowserLensLease.computeLensDeckLayout(null, waiting)
        assertTrue(none.cards.isEmpty())
        assertEquals(0, none.overflowCount)
        assertEquals("", none.overflowChip)
    }

    @Test fun maskedCardsNeverAskForACrop() {
        val masked = LensDeckTab(1, "bank.example", masked = true)
        val d = BrowserLensLease.computeLensDeckLayout(masked, listOf(LensDeckTab(2, "Card", masked = true)))
        assertEquals(LensDeckCard(1, "bank.example", 0, 0, 0, 0.82f, false, true), d.cards[0])
        assertFalse(d.cards[1].showCrop)
        assertTrue(d.cards[1].masked)

        val clear = BrowserLensLease.computeLensDeckLayout(LensDeckTab(1, "Docs"), listOf(LensDeckTab(2, "Login")))
        assertTrue(clear.cards[0].showCrop)
        assertFalse(clear.cards[1].showCrop)
        assertEquals(0.82f, BrowserLensLease.DECK_ALPHA_FRONT, 0.0001f)
        assertEquals(3, BrowserLensLease.MAX_DECK_VISIBLE)
    }
}

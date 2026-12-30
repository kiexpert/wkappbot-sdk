package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class StallWaitTest {
    /**
     * A page on a fake clock. Its one load ends [ownEndMs] after the start, or [afterLendMs] after the view got a
     * window, or never. [droppedAtMs] is a newer open or a dead page process.
     */
    private class Fake(
        private val ownEndMs: Long? = null, private val afterLendMs: Long? = null, private val droppedAtMs: Long? = null,
        private val attached: Boolean = false, private val mayLend: Boolean = true,
        private val ownerTakesAtMs: Long? = null,
    ) : StallWait.Page {
        var clock = 0L
        var lends = 0
        var givenBack = 0
        var givenBackAtMs = -1L
        private var lentAt = -1L
        override fun awaitDone(ms: Long): Boolean {
            clock += ms
            return (ownEndMs != null && clock >= ownEndMs) || (droppedAtMs != null && clock >= droppedAtMs) ||
                (lentAt >= 0 && afterLendMs != null && clock - lentAt >= afterLendMs)
        }
        override fun look() = (if (lentAt >= 0 && afterLendMs != null) 60 else 20) to
            (attached || lentAt >= 0 || (ownerTakesAtMs != null && clock >= ownerTakesAtMs))
        override fun lend(): Boolean {
            if (!mayLend) return false
            lends++
            lentAt = clock
            return true
        }
        override fun giveBack() { givenBack++; givenBackAtMs = clock }
        override fun stillLent() = ownerTakesAtMs == null || clock < ownerTakesAtMs
        fun run(data: Boolean) = StallWait.wait(data, this) { clock }
    }

    @Test fun lendingTheViewAWindowFinishesTheSameLoad() {
        val page = Fake(afterLendMs = 500)
        val got = page.run(data = true)
        assertTrue(got.finished && got.lent && !got.stuck)
        assertEquals(500L, got.finishedMs)
        assertTrue(got.movedMs in 1..500)
        assertEquals(1, page.lends)
        assertEquals(1, page.givenBack)
    }

    @Test fun whenLendingDoesNotHelpTheAnswerIsStuckAndTheViewIsGivenBack() {
        val page = Fake()
        val got = page.run(data = true)
        assertTrue(!got.finished && got.lent && got.stuck)
        assertEquals(20, got.progress)
        assertEquals(1, page.lends)
        assertEquals(1, page.givenBack)
        assertTrue(page.clock < 6_000)
    }

    @Test fun aLoadGivenUpWhileLentGivesTheViewBackOnce() {
        val page = Fake(droppedAtMs = 2_750)
        page.run(data = true)
        assertEquals(1, page.lends)
        assertEquals(1, page.givenBack)
    }

    @Test fun aLookThatThrowsWhileLentStillGivesTheViewBack() {
        val inner = Fake()
        var looks = 0
        val page = object : StallWait.Page by inner {
            override fun look(): Pair<Int, Boolean> = if (++looks > 10) error("page gone") else inner.look()
        }
        assertThrows(IllegalStateException::class.java) { StallWait.wait(true, page) { inner.clock } }
        assertEquals(1, inner.givenBack)
    }

    @Test fun aWebPageIsLentAfter10sAndItsOneLoadGoesOn() {
        val page = Fake(afterLendMs = 1_000)
        val got = page.run(data = false)
        assertTrue(got.finished && got.lent)
        assertTrue(page.clock >= StallWait.WEB_STALL_MS)
        assertEquals(1, page.lends)
    }

    @Test fun anHonestSlowPageUnderTheLimitIsNeverLent() {
        val page = Fake(ownEndMs = 1_750)
        val got = page.run(data = true)
        assertTrue(got.finished && !got.lent)
        assertEquals(0, page.lends)
        assertEquals(0, page.givenBack)
    }

    @Test fun theOwnerOpeningTheBrowserEndsTheLoanAtOnceAndTheViewStaysHis() {
        val page = Fake(ownerTakesAtMs = 3_000, ownEndMs = 9_000)
        val got = page.run(data = true)
        assertEquals(1, page.lends)
        assertEquals(1, page.givenBack) // once, when he took it: never again later
        assertEquals(3_000L, page.givenBackAtMs)
        assertTrue(got.finished && !got.stuck) // on his screen a data: page is only waited for
    }

    @Test fun aViewOnAScreenOrOneThatCannotBeLentIsLeftAlone() {
        val shownData = Fake(attached = true)
        val data = shownData.run(data = true)
        assertTrue(!data.finished && !data.stuck && !data.lent)
        val shownWeb = Fake(attached = true)
        assertTrue(shownWeb.run(data = false).stuck)
        assertEquals(0, shownData.lends + shownWeb.lends)
        val held = Fake(mayLend = false)
        val refused = held.run(data = true)
        assertTrue(refused.stuck && !refused.lent)
        assertEquals(0, held.givenBack)
    }
}

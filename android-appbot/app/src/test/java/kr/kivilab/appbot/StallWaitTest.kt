package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class StallWaitTest {
    /** A page on a fake clock: load number n (from 0) ends after [ends] ms of its own, or never when null. */
    private class Fake(private vararg val ends: Long?, val attached: Boolean = false, val mayReload: Boolean = true) : StallWait.Page {
        var clock = 0L
        var loads = 1
        private var began = 0L
        override fun awaitDone(ms: Long): Boolean {
            clock += ms
            val end = ends.getOrNull(loads - 1) ?: return false
            return clock - began >= end
        }
        override fun look() = 20 to attached
        override fun reload(): Boolean {
            if (!mayReload) return false
            loads++
            began = clock
            return true
        }
        fun run(data: Boolean) = StallWait.wait(data, this) { clock }
    }

    @Test fun aStuckDataPageIsLoadedOnceMoreAndFinishes() {
        val page = Fake(null, 300L)
        val got = page.run(data = true)
        assertTrue(got.finished && got.retried && !got.stuck)
        assertEquals(2, page.loads)
    }

    @Test fun aDataPageStuckTwiceAnswersWithItsStateAndNoThirdLoad() {
        val page = Fake(null, null, null)
        val got = page.run(data = true)
        assertTrue(!got.finished && got.retried && got.stuck)
        assertEquals(20, got.progress)
        assertEquals(2, page.loads)
        assertTrue(page.clock < 6_000)
    }

    @Test fun aStuckWebPageIsLoadedOnlyOnce() {
        val page = Fake(null, 300L)
        val got = page.run(data = false)
        assertTrue(!got.finished && !got.retried && got.stuck)
        assertEquals(1, page.loads)
        assertTrue(page.clock >= StallWait.WEB_STALL_MS)
    }

    @Test fun anHonestSlowDataPageUnderTheLimitIsNotReloaded() {
        val page = Fake(1_750L)
        val got = page.run(data = true)
        assertTrue(got.finished && !got.retried)
        assertEquals(1, page.loads)
    }

    @Test fun aPageOnAScreenOrOneThatMayNotBeReloadedIsNotLoadedAgain() {
        val shown = Fake(null, attached = true)
        val onScreen = shown.run(data = true)
        assertTrue(!onScreen.finished && !onScreen.stuck)
        assertEquals(1, shown.loads)
        val held = Fake(null, mayReload = false)
        val refused = held.run(data = true)
        assertTrue(refused.stuck && !refused.retried)
        assertEquals(1, held.loads)
    }
}

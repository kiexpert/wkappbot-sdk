package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class StallWaitTest {
    /** A page on a fake clock: load number n (from 0) ends after [ends] ms of its own, or never when null. */
    private class Fake(private vararg val ends: Long?, val attached: Boolean = false, val mayReload: Boolean = true) : StallWait.Page {
        var clock = 0L
        var loads = 1
        var reloads = 0 // the only road that stops a load (stopLoading) is reload()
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
            reloads++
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

    @Test fun aWebPageThatEndsAt15sAnswersStuckAt10sAndItsLoadIsNotStopped() {
        val page = Fake(15_000L)
        val got = page.run(data = false)
        assertTrue(got.stuck && !got.finished)
        assertTrue(page.clock >= 10_000L && page.clock < 11_000L)
        assertEquals(0, page.reloads)
    }

    @Test fun lateCallbacksOfTheFirstLoadAreNotTakenForTheSecond() {
        val first = "data:text/html,<title>x</title>"
        val again = PageLoad.retryAddress(first)
        assertEquals("data:text/html;wkretry=1,<title>x</title>", again)
        assertEquals("data:text/html;wkretry=1;base64,eA==", PageLoad.retryAddress("data:text/html;base64,eA=="))
        val load = PageLoad(false, again, PageLoad.RETRY_MARK)
        assertFalse(load.pageStarted(first)) // a start of the first load delivered late
        load.pageFinished(first)
        assertEquals(1L, load.done.count)
        load.pageFinished(again) // before its own start: the existing gate
        assertEquals(1L, load.done.count)
        assertTrue(load.pageStarted(again))
        load.pageFinished(first) // stopLoading's finish of the first load, after the second began
        assertEquals(1L, load.done.count)
        load.pageFinished(again)
        assertEquals(0L, load.done.count)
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

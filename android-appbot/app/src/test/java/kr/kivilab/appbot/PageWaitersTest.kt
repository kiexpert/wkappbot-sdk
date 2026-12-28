package kr.kivilab.appbot

import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Test

class PageWaitersTest {
    @Test fun nothingIsKeptOnceNobodyWaits() {
        val w = PageWaiters<String>()
        val a = CountDownLatch(1); val b = CountDownLatch(1)
        w.add("tab", a); w.add("tab", b)
        w.done("tab", a)
        assertEquals(1, w.pages)
        w.done("tab", b)
        assertEquals(0, w.pages)
    }

    @Test fun aClosedPageWakesItsCallsAndIsForgotten() {
        val w = PageWaiters<String>()
        val a = CountDownLatch(1); val other = CountDownLatch(1)
        w.add("tab", a); w.add("sdk", other)
        w.release("tab")
        assertEquals(0L, a.count)
        assertEquals(1L, other.count)
        assertEquals(1, w.pages)
        w.done("tab", a) // the woken call still says it is done
        assertEquals(1, w.pages)
    }
}

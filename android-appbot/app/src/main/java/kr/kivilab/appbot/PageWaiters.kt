package kr.kivilab.appbot

import java.util.concurrent.CountDownLatch

/**
 * The calls still waiting on each page. A page is only remembered while somebody waits on it: a key left behind would
 * keep a closed tab's WebView for the life of the app. Not thread safe: the browser uses it on the main thread.
 */
internal class PageWaiters<K : Any> {
    private val waiting = mutableMapOf<K, MutableSet<CountDownLatch>>()
    val pages: Int get() = waiting.size

    fun waiting(page: K): Boolean = page in waiting

    fun add(page: K, latch: CountDownLatch) {
        waiting.getOrPut(page) { mutableSetOf() }.add(latch)
    }

    fun done(page: K, latch: CountDownLatch) {
        val latches = waiting[page] ?: return
        latches.remove(latch)
        if (latches.isEmpty()) waiting.remove(page)
    }

    /** The page is gone: wake everyone waiting on it. */
    fun release(page: K) {
        waiting.remove(page)?.forEach { it.countDown() }
    }
}

package kr.kivilab.appbot

import kr.kivilab.appbot.YoutubeSkipRescan.Result
import org.junit.Assert.assertEquals
import org.junit.Test

class YoutubeSkipRescanTest {
    private var now = 0L
    private val queue = ArrayList<Pair<Long, Runnable>>()
    private val lines = ArrayList<String>()
    private val attempts = ArrayList<Long>()
    private val rescan = YoutubeSkipRescan(
        postDelayed = { task, delay -> queue.add(now + delay to task) },
        remove = { task -> queue.removeAll { it.second === task } },
        log = { lines.add(it) }
    )
    private val miss = Result.NoPress("no_visible_target")

    private fun runUntil(end: Long) {
        while (true) {
            val next = queue.filter { it.first <= end }.minByOrNull { it.first } ?: break
            queue.remove(next)
            now = next.first
            next.second.run()
        }
        now = end
    }

    private fun event(listed: () -> Boolean = { true }, outcome: () -> Result = { miss }) =
        rescan.afterEvent(miss, listed) { attempts.add(now); outcome() }

    @Test
    fun rescansAtTheThreeOffsetsThenStopsAndSaysWhy() {
        event()
        assertEquals(1, queue.size)
        runUntil(10_000)
        assertEquals(listOf(150L, 400L, 900L), attempts)
        assertEquals(listOf("no press: no_visible_target"), lines)
    }

    @Test
    fun aPressEndsTheRescans() {
        event { if (now >= 400) Result.Pressed else miss }
        runUntil(10_000)
        assertEquals(listOf(150L, 400L), attempts)
        assertEquals(emptyList<String>(), lines)
    }

    @Test
    fun aNewerEventRestartsTheOnePendingRescan() {
        event()
        runUntil(200)
        event()
        assertEquals(1, queue.size)
        runUntil(10_000)
        assertEquals(listOf(150L, 350L, 600L, 1100L), attempts)
    }

    @Test
    fun aPressedEventDropsThePendingRescan() {
        event()
        rescan.afterEvent(Result.Pressed, { true }) { miss }
        assertEquals(0, queue.size)
    }

    @Test
    fun cancelDropsThePendingRescan() {
        event()
        rescan.cancel()
        runUntil(10_000)
        assertEquals(emptyList<Long>(), attempts)
    }

    @Test
    fun switchOffIsItsOwnLineAndLoggedOnce() {
        rescan.afterEvent(Result.SwitchOff, { true }) { miss }
        rescan.afterEvent(Result.SwitchOff, { true }) { miss }
        assertEquals(0, queue.size)
        event { Result.SwitchOff }
        runUntil(10_000)
        assertEquals(listOf(150L), attempts)
        assertEquals(listOf("switch off"), lines)
    }

    @Test
    fun aWindowNotListedYetIsStillRetried() {
        event(listed = { now >= 400 })
        runUntil(10_000)
        assertEquals(listOf(150L, 400L, 900L), attempts)
    }

    @Test
    fun aListedWindowThatIsGoneIsDropped() {
        event(listed = { now < 400 })
        runUntil(10_000)
        assertEquals(listOf(150L), attempts)
        assertEquals(0, queue.size)
    }
}

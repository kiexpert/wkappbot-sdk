package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoveredTreeStoreTest {
    private var now = 0L
    private val store = CoveredTreeStore { now }

    @Test
    fun answersWithItsAgeAndForgetsAfterTheLimit() {
        store.put("a.app", 0, listOf("Text \"x\""), false)
        now = 5_000
        assertEquals(5_000L, store.get("a.app")!!.ageMs)
        now = CoveredTreeStore.MAX_AGE_MS
        assertNull(store.get("a.app"))
        assertTrue(store.entries().isEmpty())
    }

    @Test
    fun keepsOnlyTheNewestPackages() {
        for (i in 0..CoveredTreeStore.MAX_PACKAGES) store.put("p$i", 0, listOf("x"), false)
        assertNull(store.get("p0"))
        assertEquals(CoveredTreeStore.MAX_PACKAGES, store.entries().size)
    }

    @Test
    fun cutsLinesAndCharactersAndSaysSo() {
        store.put("lines", 0, List(CoveredTreeStore.MAX_LINES + 1) { "x" }, false)
        assertEquals(CoveredTreeStore.MAX_LINES, store.get("lines")!!.lines.size)
        assertTrue(store.get("lines")!!.truncated)
        store.put("chars", 0, List(100) { "y".repeat(1_000) }, false)
        assertTrue(store.get("chars")!!.lines.sumOf { it.length } <= CoveredTreeStore.MAX_CHARS)
        assertTrue(store.get("chars")!!.truncated)
    }

    @Test
    fun anEmptyReadDropsTheOlderCopyAndClearDropsAll() {
        store.put("a", 0, listOf("x"), false)
        store.put("a", 0, emptyList(), false)
        assertNull(store.get("a"))
        store.put("b", 0, listOf("x"), false)
        store.clear()
        assertNull(store.get("b"))
    }

    @Test
    fun sideBySideIsSplitAndOverlapIsLive() {
        val top = Obtained.Box(0, 0, 100, 100)
        assertEquals("split", Obtained.live(0, top, listOf(Obtained.Box(0, 100, 100, 200))))
        assertEquals("live-display-0", Obtained.live(0, top, listOf(Obtained.Box(50, 50, 150, 150))))
        assertEquals("live-display-2", Obtained.live(2, top, emptyList()))
    }
}

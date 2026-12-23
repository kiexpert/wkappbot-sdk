package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapTargetTest {
    private val base = TapWindow(5, 1, 0, 0, 1000, 2000)
    private val cover = TapWindow(6, 2, 200, 400, 800, 700)

    @Test fun topmostIsTheHighestLayerAtThePoint() {
        assertEquals(6, TapTarget.topmostAt(listOf(base, cover), 500, 500))
        assertEquals(6, TapTarget.topmostAt(listOf(cover, base), 500, 500))
        assertEquals(5, TapTarget.topmostAt(listOf(base, cover), 500, 1500))
    }

    @Test fun rightAndBottomEdgesAreOutside() {
        assertEquals(6, TapTarget.topmostAt(listOf(base, cover), 200, 400))
        assertEquals(5, TapTarget.topmostAt(listOf(base, cover), 800, 500))
        assertEquals(5, TapTarget.topmostAt(listOf(base, cover), 500, 700))
        assertNull(TapTarget.topmostAt(listOf(base), 1000, 10))
    }

    @Test fun noWindowOrATieIsUndetermined() {
        assertNull(TapTarget.topmostAt(emptyList(), 1, 1))
        assertNull(TapTarget.topmostAt(listOf(cover), 10, 10))
        assertNull(TapTarget.topmostAt(listOf(base, TapWindow(7, 1, 0, 0, 100, 100)), 10, 10))
    }

    @Test fun aWindowListedTwiceIsStillOneWindow() {
        assertEquals(5, TapTarget.topmostAt(listOf(base, base), 10, 10))
    }

    @Test fun allowsOnlyTheTargetOnTop() {
        val all = listOf(base, cover)
        assertTrue(TapTarget.allows(all, 500, 1500, 5, null, "a.b"))
        assertTrue(TapTarget.allows(all, 500, 500, 6, "a.b", "a.b"))
        assertFalse(TapTarget.allows(all, 500, 500, 5, null, "a.b"))
        assertFalse(TapTarget.allows(listOf(cover), 500, 1500, 5, null, "a.b"))
    }

    @Test fun aPackageThatDiffersOrIsUnknownIsRefused() {
        assertFalse(TapTarget.allows(listOf(base), 1, 1, 5, "a.b", "c.d"))
        assertFalse(TapTarget.allows(listOf(base), 1, 1, 5, "a.b", null))
    }

    @Test fun disagreementNeedsBothNames() {
        assertTrue(TapTarget.packagesDisagree("a.b", "c.d"))
        assertFalse(TapTarget.packagesDisagree("a.b", "a.b"))
        assertFalse(TapTarget.packagesDisagree(null, "c.d"))
        assertFalse(TapTarget.packagesDisagree("a.b", null))
    }
}

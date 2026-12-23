package kr.kivilab.appbot

import org.junit.Assert.assertArrayEquals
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

    @Test fun aWindowReadAgainMustStillBeTheResolvedOne() {
        assertTrue(TapTarget.sameTarget(null, "a.b", "a.b", 0, 0))
        assertTrue(TapTarget.sameTarget("a.b", "a.b", "a.b", 2, 2))
        assertFalse(TapTarget.sameTarget(null, "a.b", "c.d", 0, 0))
        assertFalse(TapTarget.sameTarget("c.d", "a.b", "a.b", 0, 0))
        assertFalse(TapTarget.sameTarget(null, "a.b", null, 0, 0))
        assertFalse(TapTarget.sameTarget(null, null, null, 0, 0))
        assertFalse(TapTarget.sameTarget("a.b", "a.b", "a.b", 0, 2))
    }

    @Test fun anotherDisplayNeedsApi30() {
        assertTrue(TapTarget.canDispatch(0, 26))
        assertFalse(TapTarget.canDispatch(2, 29))
        assertTrue(TapTarget.canDispatch(2, 30))
    }

    @Test fun anExternalDisplayIsMeasuredByItsOwnSize() {
        // 1920x1080 monitor next to a 1080x2400 phone.
        assertTrue(TapTarget.onDisplay(1500, 900, 1920, 1080))
        assertFalse(TapTarget.onDisplay(1500, 900, 1080, 2400))
        assertFalse(TapTarget.onDisplay(500, 1500, 1920, 1080))
        assertFalse(TapTarget.onDisplay(1920, 0, 1920, 1080))
        assertFalse(TapTarget.onDisplay(-1, 0, 1920, 1080))
        assertFalse(TapTarget.onDisplay(0, 0, 0, 0))
    }

    @Test fun aDirectionSwipeStaysInItsBox() {
        assertArrayEquals(intArrayOf(960, 864, 960, 216), TapTarget.swipeLine("up", 0, 0, 1920, 1080))
        assertArrayEquals(intArrayOf(960, 216, 960, 864), TapTarget.swipeLine("down", 0, 0, 1920, 1080))
        assertArrayEquals(intArrayOf(1536, 540, 384, 540), TapTarget.swipeLine("left", 0, 0, 1920, 1080))
        assertArrayEquals(intArrayOf(384, 540, 1536, 540), TapTarget.swipeLine("right", 0, 0, 1920, 1080))
        assertNull(TapTarget.swipeLine("sideways", 0, 0, 1920, 1080))
    }
}

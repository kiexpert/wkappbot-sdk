package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class CompactKeepTest {
    private val win = intArrayOf(0, 0, 1080, 2400)
    @Test fun aDescOnlyNodeInsideItsWindowIsKeptEvenWhenNotVisibleToUser() =
        assertTrue(CompactKeep.keep(false, true, false, intArrayOf(100, 2200, 300, 2300), win))
    @Test fun aLabelledNodeOutsideTheWindowOrWithEmptyBoundsIsDropped() {
        assertFalse(CompactKeep.keep(false, true, false, intArrayOf(100, 2500, 300, 2600), win))
        assertFalse(CompactKeep.keep(false, true, false, intArrayOf(100, 100, 100, 100), win))
        assertFalse(CompactKeep.keep(false, true, false, intArrayOf(100, 100, 300, 200), intArrayOf(0, 0, 0, 0)))
    }
    @Test fun unlabelledNonActionableNodesAreDroppedAndVisibleLabelledAreKept() {
        assertFalse(CompactKeep.keep(true, false, false, intArrayOf(0, 0, 10, 10), win))
        assertTrue(CompactKeep.keep(true, true, false, intArrayOf(0, 0, 10, 10), win))
        assertFalse("an invisible actionable node without a label stays dropped", CompactKeep.keep(false, false, true, intArrayOf(0, 0, 10, 10), win))
    }
}

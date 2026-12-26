package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class SnapshotDiffTest {
    private val before = listOf("0.0 Text \"a\" [0,100,500,150]", "0.1 Text \"b\" [0,200,500,250]")

    @Test fun rowsThatOnlyMovedCountAsChanged() {
        val scrolled = listOf("0.0 Text \"a\" [0,40,500,90]", "0.1 Text \"b\" [0,140,500,190]")
        val diff = SnapshotDiff.of(before, scrolled)
        assertTrue(diff.changed)
        assertEquals(2, diff.moved)
        assertTrue(diff.added.isEmpty() && diff.removed.isEmpty())
    }

    @Test fun sameRowsAtSamePlacesAreUnchangedEvenWithNewRefs() {
        assertFalse(SnapshotDiff.of(before, before.map { "9$it" }).changed)
    }

    @Test fun addedAndRemovedRowsAreStillListed() {
        val diff = SnapshotDiff.of(before, listOf(before[0], "0.2 Text \"c\" [0,200,500,250]"))
        assertEquals(1, diff.added.size); assertEquals(1, diff.removed.size); assertEquals(0, diff.moved)
    }
}

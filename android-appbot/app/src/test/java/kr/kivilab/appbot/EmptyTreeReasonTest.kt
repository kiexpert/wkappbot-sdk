package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class EmptyTreeReasonTest {
    private fun of(total: Int, visible: Int, useful: Int) = EmptyTreeReason.of(EmptyTreeReason.Facts(total, visible, useful))

    @Test fun aRootWithNoChildrenIsAWindowThatDrawsItsOwnPixels() {
        assertEquals("no_child_nodes", of(1, 1, 0)); assertEquals("no_child_nodes", of(0, 0, 0))
        val r = EmptyTreeReason.reason("no_child_nodes")
        println("reason sample: $r")
        assertTrue(r.startsWith("no_child_nodes: ")); assertTrue("a11y_screenshot" in r); assertTrue("a11y_tap" in r)
    }

    @Test fun nodesThatAreAllHiddenAreSeparatedFromNodesWithoutLabels() {
        assertEquals("no_visible_nodes", of(12, 0, 3))
        assertEquals("no_labelled_nodes", of(12, 9, 0))
    }

    @Test fun aWindowWithUsableNodesGivesNoReason() {
        assertNull(of(12, 9, 4))
    }

    @Test fun everyReasonNamesTheOnDeviceOcrTool() {
        for (c in listOf(EmptyTreeReason.NO_CHILD_NODES, EmptyTreeReason.NO_VISIBLE_NODES, EmptyTreeReason.NO_LABELLED_NODES))
            assertTrue(c, "a11y_ocr" in EmptyTreeReason.reason(c) && "a11y_screenshot" in EmptyTreeReason.reason(c))
    }
}

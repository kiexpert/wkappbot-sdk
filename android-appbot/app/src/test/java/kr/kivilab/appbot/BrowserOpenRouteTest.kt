package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserOpenRouteTest {
    @Test fun defaultReusesSdkAndExplicitFlagCreatesTab() {
        val base = listOf("cdp", "open", "https://example.com/a")
        assertEquals(1, BrowserOpenRoute.parse(base)!!.slot)
        assertEquals(0, BrowserOpenRoute.parse(base + "--new-tab")!!.slot)
        assertEquals(7, BrowserOpenRoute.parse(base + listOf("--tab", "7"))!!.slot)
        assertEquals(9, BrowserOpenRoute.parse(base + listOf("--new-tab", "9"))!!.slot)
        assertNull(BrowserOpenRoute.parse(base + listOf("--tab", "10")))
    }

    @Test fun rejectsUnknownFlagsMalformedTargetsAndCredentials() {
        val invalid = listOf("file:///x", "javascript:alert(1)", "https://u@a.test/", "https://", "https://a.test/x y")
        invalid.forEach { assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", it))) }
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", "https://example.com", "--unknown")))
    }

    @Test fun autoUsesFirstFreeSlotBeforeReusingAnything() {
        val slots = listOf(BrowserTabSlots.Slot(2, 1, false, false), BrowserTabSlots.Slot(4, 2, false, false))
        assertEquals(3, BrowserTabSlots.select(0, slots))
    }
    @Test fun fullAutoSkipsVisibleAndOwnerTabsThenChoosesLeastRecent() {
        val slots = (2..9).map {
            BrowserTabSlots.Slot(it, it.toLong(), visible = it == 2, ownerControlled = it == 3)
        }
        assertEquals(4, BrowserTabSlots.select(0, slots))
        assertNull(BrowserTabSlots.select(3, slots))
        assertEquals(6, BrowserTabSlots.select(6, slots))
        assertNull(BrowserTabSlots.select(0, slots.map { it.copy(ownerControlled = true) }))
    }
}

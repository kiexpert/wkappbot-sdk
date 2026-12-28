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

    @Test fun aRefusalSaysWhyAndNeverRepeatsTheUrl() {
        fun why(vararg rest: String, typed: Boolean = true) = BrowserOpenRoute.refusal(listOf("cdp", "open") + rest, typed)
        assertTrue(why("https://a.test", typed = false).contains("문자열 배열"))
        assertTrue(why().contains("URL이 없어요"))
        assertTrue(why("https://a.test/x y").contains("공백"))
        assertTrue(why("file:///x").contains("http, https"))
        assertTrue(why("https://user:pw-7731@a.test/").contains("비밀번호"))
        assertFalse(why("https://user:pw-7731@a.test/").contains("pw-7731"))
        assertTrue(why("https://").contains("URL"))
        assertTrue(why("https://a.test", "--unknown").contains("모르는 옵션"))
        assertTrue(why("https://a.test", "--tab", "10").contains("0~9"))
        assertTrue(why("https://a.test", "--tab", "10").endsWith(BrowserOpenRoute.USAGE))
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

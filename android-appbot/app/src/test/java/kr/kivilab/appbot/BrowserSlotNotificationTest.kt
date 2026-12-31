package kr.kivilab.appbot

import kr.kivilab.appbot.BrowserSlotNotificationCore.Event
import kr.kivilab.appbot.BrowserSlotNotificationCore.Slot
import kr.kivilab.appbot.BrowserSlotNotificationCore.State
import kr.kivilab.appbot.BrowserSlotNotificationCore.apply
import kr.kivilab.appbot.BrowserSlotNotificationCore.hostOf
import kr.kivilab.appbot.BrowserSlotNotificationCore.idOf
import kr.kivilab.appbot.BrowserSlotNotificationCore.statusText
import kr.kivilab.appbot.BrowserSlotNotificationCore.summaryId
import kr.kivilab.appbot.BrowserSlotNotificationCore.summaryText
import kr.kivilab.appbot.BrowserSlotNotificationCore.textLine
import kr.kivilab.appbot.BrowserSlotNotificationCore.titleLine
import kr.kivilab.appbot.BrowserSlotNotificationCore.titleOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserSlotNotificationTest {
    @Test fun groupKeyAndSlotIdsAreDeterministicAndUnique() {
        assertEquals("appbot_browser_slots", BrowserSlotNotificationCore.GROUP_KEY)
        assertEquals(7800, summaryId())
        val ids = (1..9).map { idOf(it) }
        assertEquals((1..9).map { 7800 + it }, ids)
        assertEquals(ids, (1..9).map { idOf(it) }) // same slot, same id every time
        assertEquals(ids.size, ids.toSet().size) // one card per slot, never shared
        assertFalse(summaryId() in ids) // summary differs from every slot card
        assertFalse(BrowserSlotNotificationCore.validSlot(0))
        assertFalse(BrowserSlotNotificationCore.validSlot(10))
        // Close/dismiss PendingIntents live in their own request-code bands and carry distinct data URIs.
        val close = (1..9).map { BrowserSlotNotificationCore.closeRequestCode(it) }
        val dismiss = (1..9).map { BrowserSlotNotificationCore.dismissRequestCode(it) }
        assertEquals(27, (ids + close + dismiss).toSet().size)
        assertFalse(summaryId() in close || summaryId() in dismiss)
        assertTrue(BrowserSlotNotificationCore.intentData("open", 2) != BrowserSlotNotificationCore.intentData("close", 2))
        assertTrue(BrowserSlotNotificationCore.intentData("open", 2) != BrowserSlotNotificationCore.intentData("open", 3))
    }

    @Test fun hostShowsOnlyTheDomainAndNeverASecretQuery() {
        assertEquals("example.com", hostOf("https://user:hunter2@example.com:8443/private?a=1&token=abc#frag"))
        assertEquals("example.com", hostOf("https://www.example.com/path?password=hunter2"))
        assertEquals("data page", hostOf("data:text/html,<p>token=abc</p>"))
        assertEquals("example.com", hostOf("", "example.com"))
        assertEquals("", hostOf("not a url", null))
        assertFalse(hostOf("https://example.com/?password=hunter2").contains("hunter2"))
        assertFalse(hostOf("https://example.com/?token=abc").contains("token"))
    }

    @Test fun titleDropsQueriesUserInfoAndPasswordFields() {
        assertEquals("Dashboard https://example.com/a",
            titleOf("Dashboard https://example.com/a?token=SECRET", "https://example.com/a"))
        assertNull(titleOf("secret?user=bob&password=hunter2", "https://example.com/"))
        assertNull(titleOf("Sign in", "https://example.com/login")) // sign-in pages never show a title
        assertNull(titleOf("example.com", "https://www.example.com/")) // host alone adds nothing
        val long = titleOf("x".repeat(200), "https://example.com/")!!
        assertTrue(long.length <= BrowserSlotNotificationCore.MAX_TITLE_CHARS)
        val cleaned = titleOf("News\nToday\u0007", "https://example.com/")!!
        assertEquals("News Today", cleaned)
        for (raw in listOf("token=abc", "https://u:p@example.com/x?code=123", "password=hunter2")) {
            val out = titleOf(raw, "https://example.com/")
            assertTrue("$raw -> $out", out == null || (out.isNotEmpty() && !out.contains("hunter2") && !out.contains("code=123")))
        }
        // Fail-closed: a sign-in state, an unparseable address and a title that is just the URL show no title.
        assertNull(titleOf("Account owner", "https://example.com/", TabStatus.LOGIN))
        assertNull(titleOf("Previous page title", "https://example.com/", TabStatus.LOADING)) // loading never shows the last page's title
        assertNull(titleOf("Account owner", "not a url"))
        assertNull(titleOf("https://example.com/private?a=1#b=2", "https://example.com/private"))
        assertNull(titleOf("data page body", "data:text/html,secret"))
    }

    @Test fun statusWordsAndCardLines() {
        assertEquals("로딩 중", statusText(TabStatus.LOADING))
        assertEquals("로그인 필요", statusText(TabStatus.LOGIN))
        assertEquals("완료", statusText(TabStatus.DONE))
        assertEquals("실패", statusText(TabStatus.FAILED))
        assertEquals("사용자 조작 중", statusText(TabStatus.HELD))
        assertEquals("브라우저 3 · example.com", titleLine(3, "example.com"))
        assertEquals("브라우저 2 · 페이지", titleLine(2, ""))
        assertEquals("로딩 중", textLine(TabStatus.LOADING, null))
        assertEquals("로그인 필요 · Sign in", textLine(TabStatus.LOGIN, "Sign in"))
        assertEquals("완료", textLine(TabStatus.DONE, ""))
    }

    @Test fun aSlotCardIsReplacedInPlaceAsItsStatusMoves() {
        val loading = apply(State(), Event.Changed(Slot(2, "a.com", null, TabStatus.LOADING)))
        assertEquals(setOf(2), loading.state.slots.keys)
        assertEquals(listOf(7802), loading.post.map { idOf(it.slot) })
        assertTrue(loading.cancel.isEmpty())
        assertNull(loading.summary) // one card needs no group summary

        val login = apply(loading.state, Event.Changed(Slot(2, "a.com", "Sign in", TabStatus.LOGIN)))
        assertEquals(1, login.state.slots.size) // never two cards for one slot
        assertEquals(TabStatus.LOGIN, login.state.slots.getValue(2).status)
        assertEquals(listOf(7802), login.post.map { idOf(it.slot) })
        assertNull(login.summary)

        val done = apply(login.state, Event.Changed(Slot(2, "a.com", "Home", TabStatus.DONE)))
        assertEquals(TabStatus.DONE, done.state.slots.getValue(2).status)
        assertNull(done.summary)

        // The same card content again (a redirect fires PAGE_STARTED once more) is not posted twice.
        val again = apply(done.state, Event.Changed(Slot(2, "a.com", "Home", TabStatus.DONE)))
        assertTrue(again.post.isEmpty())
        assertTrue(again.cancel.isEmpty())
        assertEquals(done.state, again.state)
    }

    @Test fun closingATabCancelsItsCardAndRefreshesTheSummary() {
        var state = apply(State(), Event.Changed(Slot(2, "a.com", null, TabStatus.LOADING))).state
        state = apply(state, Event.Changed(Slot(3, "b.com", null, TabStatus.DONE))).state
        assertEquals("브라우저 탭 2개 · 로딩 중 1 · 완료 1", summaryText(state.slots.values))

        val closed = apply(state, Event.Closed(2))
        assertEquals(listOf(7800, 7802), closed.cancel) // one card left: its slot card and the group summary go at once
        assertTrue(closed.post.isEmpty())
        assertEquals(setOf(3), closed.state.slots.keys)
        assertNull(closed.summary)

        val last = apply(closed.state, Event.Closed(3))
        assertEquals(listOf(7800, 7803), last.cancel)
        assertNull(last.summary)
        assertTrue(last.state.slots.isEmpty())

        val unknown = apply(State(), Event.Closed(5))
        assertEquals(listOf(7800, 7805), unknown.cancel) // cancelling an unknown slot is harmless
        assertNull(unknown.summary)
    }

    @Test fun clearingCancelsEveryCardAndTheSummary() {
        var state = apply(State(), Event.Changed(Slot(2, "a.com", null, TabStatus.LOADING))).state
        state = apply(state, Event.Changed(Slot(4, "b.com", null, TabStatus.LOGIN))).state
        val cleared = apply(state, Event.Cleared)
        assertTrue(cleared.state.slots.isEmpty())
        assertNull(cleared.summary)
        assertTrue(cleared.post.isEmpty())
        assertEquals(listOf(7800, 7802, 7804), cleared.cancel)
    }

    @Test fun invalidSlotsAreIgnored() {
        val out = apply(State(), Event.Changed(Slot(0, "a.com", null, TabStatus.LOADING)))
        assertTrue(out.state.slots.isEmpty())
        assertTrue(out.post.isEmpty())
        assertNull(out.summary)
    }
    @Test fun staleActionsNeverMatchAReusedSlot() {
        var next = 0
        val epochs = BrowserSlotNotificationCore.ActionEpochs { "epoch-${++next}" }
        val one = epochs.issue(2)
        val other = epochs.issue(3)
        assertEquals(one, epochs.issue(2)) // ordinary status changes keep the same card identity
        epochs.clear(2)
        val replacement = epochs.issue(2)
        assertFalse(epochs.matches(2, one))
        assertTrue(epochs.matches(2, replacement))
        assertTrue(epochs.matches(3, other))
        assertFalse(epochs.matches(2, null))
        for (kind in listOf("open", "close", "dismiss")) {
            assertFalse(BrowserSlotNotificationCore.intentData(kind, 2, one) == BrowserSlotNotificationCore.intentData(kind, 2, replacement))
        }
        epochs.clearAll()
        assertFalse(epochs.matches(2, replacement))
        assertFalse(epochs.matches(3, other))
        assertFalse(BrowserSlotNotificationCore.ActionEpochs().matches(2, replacement))
    }
}

package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class WakeSessionTest {
    private val phrase = "check inbox"

    /** Windows by id; a test hooks [onSend], [onWrite] and [onPause] to play the app and the owner. */
    private class Fake(vararg start: WakeField) : WakeScreen {
        val fields = start.associateBy { it.windowId }.toMutableMap()
        var active: Int? = null
        var click = WakeClick.CLICKED
        val sent = ArrayList<Pair<Int, String>>()
        val kept = ArrayList<String>()
        var writes = 0
        var onSend: Fake.(Int) -> Unit = { type(it, "") }
        var onWrite: Fake.(Int, String) -> Boolean = { w, t -> type(w, t); true }
        var onPause: Fake.() -> Unit = {}
        fun type(w: Int, text: String) { fields[w]?.let { fields[w] = it.copy(text = text) } }
        override fun inputs() = fields.values.toList()
        override fun activeWindow() = active
        override fun write(windowId: Int, text: String): Boolean { writes++; return onWrite(windowId, text) }
        override fun send(windowId: Int): WakeClick {
            if (click == WakeClick.CLICKED) { sent.add(windowId to fields.getValue(windowId).text); onSend(windowId) }
            return click
        }
        override fun keepForOwner(draft: String) { kept.add(draft) }
        override fun pause(ms: Long) = onPause()
    }

    private fun field(text: String = "", window: Int = 1, conversation: String = "a") = WakeField(window, conversation, text)

    @Test fun aDraftIsKeptThroughTheSend() {
        val s = Fake(field("half written"))
        assertEquals("sent", WakeSession.run(s, phrase))
        assertEquals(listOf(1 to phrase), s.sent)
        assertEquals("half written", s.fields.getValue(1).text)
        assertTrue(s.kept.isEmpty())
    }

    @Test fun twoWindowsWithTheSameInputUseTheActiveOne() {
        val s = Fake(field("one", 1), field("two", 2)).apply { active = 2 }
        assertEquals("sent", WakeSession.run(s, phrase))
        assertEquals(listOf(2 to phrase), s.sent)
        assertEquals("one", s.fields.getValue(1).text)
        assertEquals("two", s.fields.getValue(2).text)
    }

    @Test fun twoWindowsAndNeitherActiveWritesNothing() {
        val s = Fake(field("one", 1), field("two", 2))
        assertEquals("input_ambiguous", WakeSession.run(s, phrase))
        assertEquals(0, s.writes)
    }

    @Test fun aFailedSendOnAnEmptyInputLeavesNoPhrase() {
        for (click in listOf(WakeClick.NOT_FOUND, WakeClick.REFUSED)) {
            val s = Fake(field()).apply { this.click = click }
            assertEquals(if (click == WakeClick.NOT_FOUND) "send_not_found" else "send_rejected", WakeSession.run(s, phrase))
            assertEquals("", s.fields.getValue(1).text)
        }
    }

    @Test fun aFailedSendPutsTheDraftBack() {
        val s = Fake(field("draft")).apply { click = WakeClick.REFUSED }
        assertEquals("send_rejected", WakeSession.run(s, phrase))
        assertEquals("draft", s.fields.getValue(1).text)
    }

    @Test fun whatTheOwnerTypesBeforeTheRestoreStays() {
        val s = Fake(field("draft")).apply { onSend = { type(it, "new words") } }
        assertEquals("draft_kept_for_owner", WakeSession.run(s, phrase))
        assertEquals("new words", s.fields.getValue(1).text)
        assertEquals(listOf("draft"), s.kept)
    }

    @Test fun aConversationSwitchAfterTheClickIsNeverWritten() {
        val s = Fake(field("draft")).apply { onSend = { fields[it] = WakeField(it, "b", "other draft") } }
        assertEquals("send_unknown", WakeSession.run(s, phrase))
        assertEquals("other draft", s.fields.getValue(1).text)
        assertEquals(listOf("draft"), s.kept)
    }

    @Test fun aConversationSwitchBeforeTheClickDoesNotSend() {
        val s = Fake(field("draft"))
        s.onWrite = { w, t -> type(w, t); if (t == phrase) fields[w] = WakeField(w, "b", ""); true }
        assertEquals("draft_kept_for_owner", WakeSession.run(s, phrase))
        assertTrue(s.sent.isEmpty())
        assertEquals("", s.fields.getValue(1).text)
    }

    @Test fun anInputThatNeverEmptiesIsUnknownNotResent() {
        val s = Fake(field("draft")).apply { onSend = {} }
        assertEquals("send_unknown", WakeSession.run(s, phrase))
        assertEquals(1, s.sent.size)
        assertEquals("draft", s.fields.getValue(1).text)
        assertFalse(WakeRetry.retryable("send_unknown"))
    }

    @Test fun aClearThatDoesNotReadBackKeepsTheDraft() {
        val s = Fake(field("draft")).apply { onWrite = { w, t -> if (t.isEmpty()) true else { type(w, t); true } } }
        assertEquals("draft_clear_failed", WakeSession.run(s, phrase))
        assertEquals("draft", s.fields.getValue(1).text)
        assertTrue(s.sent.isEmpty())
    }

    @Test fun onlyKnownNotSentOutcomesRetry() {
        for (o in listOf("input_not_found", "input_ambiguous", "draft_clear_failed", "type_rejected", "send_not_found", "send_rejected"))
            assertTrue(o, WakeRetry.retryable(o))
        for (o in listOf("sent", "send_unknown", "draft_kept_for_owner", "phrase_left_in_input", "error"))
            assertFalse(o, WakeRetry.retryable(o))
    }

    @Test fun aPasswordFieldNeverMatches() {
        assertEquals(-1, wakeRank("box", "x:id/box", "box", "box", "box", password = true))
        assertEquals(0, wakeRank("box", "x:id/box", null, null, null, password = false))
        assertEquals(1, wakeRank("보내기", null, "보내기", null, "보내기", password = false))
        assertEquals(3, wakeRank("보내기", "x:id/b", null, null, "보내기", password = false))
    }
}

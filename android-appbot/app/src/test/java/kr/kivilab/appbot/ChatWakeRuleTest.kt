package kr.kivilab.appbot

import kr.kivilab.appbot.ChatWakeRule.Outcome
import kr.kivilab.appbot.ChatWakeRule.PHRASE
import org.junit.Assert.*
import org.junit.Test

/** The first tree is the one measured on a phone: Claude app, Korean, keyboard open. */
class ChatWakeRuleTest {
    private val app = "com.anthropic.claude"

    /** A screen whose send place holds voice, stop or send, as the real one does. */
    private inner class Phone : ChatDevice {
        var front = app
        var title = "Trip plan"
        var box = ""
        var answering = false
        var emptyButton = "음성 모드"
        var clicks = 0
        val written = ArrayList<String>()
        var onPause: () -> Unit = {}
        var reads = 0
        var onRead: (Int) -> Unit = {}

        override fun read(): ChatSnap {
            onRead(++reads)
            val button = if (answering) "응답 중지" else if (box.isEmpty()) emptyButton else "보내기"
            return ChatSnap(front, 2316, listOf(
                ChatNode(0, "android.widget.TextView", text = title, left = 150, top = 90, right = 600, bottom = 150),
                ChatNode(1, "android.widget.EditText", text = box, left = 77, top = 1154, right = 828, bottom = 1280, editable = true, focused = true),
                ChatNode(2, "android.view.View", desc = "대기 메시지 입력", left = 77, top = 1154, right = 828, bottom = 1280),
                ChatNode(3, "android.widget.Button", desc = button, left = 726, top = 1275, right = 852, bottom = 1401, clickable = true),
                ChatNode(4, "android.widget.Button", desc = "음성 입력 시작", left = 600, top = 1275, right = 720, bottom = 1401, clickable = true),
                ChatNode(5, "android.widget.Button", desc = "파일 등 추가", left = 60, top = 1275, right = 180, bottom = 1401, clickable = true)))
        }

        override fun write(input: ChatNode, expected: String, text: String): Boolean {
            if (box != expected) return false
            box = text
            written.add(text)
            return true
        }

        override fun click(button: ChatNode): Boolean { assertEquals("보내기", button.desc); clicks++; box = ""; return true }
        override fun pause(ms: Long) = onPause()
    }

    private fun wake(p: Phone, memory: WakeMemory = WakeMemory.Held()) = ChatWakeRule.wake(p, app, "Trip plan", memory)

    @Test fun anEmptyBoxGetsThePhraseAndTheButtonThatThenReadsSend() {
        val p = Phone()
        assertEquals(Outcome.SENT, wake(p))
        assertEquals(1, p.clicks); assertEquals(listOf(PHRASE), p.written)
        val snap = Phone().apply { box = "x" }.read()
        assertEquals(1, ChatWakeRule.input(snap)!!.id)
        assertEquals(3, ChatWakeRule.send(snap, ChatWakeRule.input(snap)!!)!!.id)
        assertNull(ChatWakeRule.send(Phone().read(), ChatWakeRule.input(Phone().read())!!))
        assertEquals("Trip plan", ChatWakeRule.title(snap))
    }

    @Test fun aDraftIsNeverTouched() {
        val p = Phone().apply { box = "하던 말" }
        assertEquals(Outcome.DRAFT, wake(p))
        assertEquals("하던 말", p.box); assertEquals(0, p.clicks); assertTrue(p.written.isEmpty())
    }

    @Test fun aPhraseLeftBehindIsSentOnceNotTakenForADraft() {
        val p = Phone().apply { box = PHRASE }
        val memory = WakeMemory.Held(typed = true)
        assertEquals(Outcome.SENT, wake(p, memory))
        assertEquals(1, p.clicks); assertTrue(p.written.isEmpty()); assertFalse(memory.typed)
    }

    @Test fun theSameWordsWithoutThatMemoryAreTheOwnersDraft() {
        val p = Phone().apply { box = PHRASE }
        assertEquals(Outcome.DRAFT, wake(p))
        assertEquals(PHRASE, p.box); assertEquals(0, p.clicks); assertTrue(p.written.isEmpty())
    }

    @Test fun aPhraseThatCannotBeTakenBackIsRememberedAsOurs() {
        val p = Phone(); p.onPause = { p.front = "com.kakao.talk" }
        val memory = WakeMemory.Held()
        assertEquals(Outcome.NOT_SENT, wake(p, memory))
        assertTrue(memory.typed)
        p.front = app; p.onPause = {}
        assertEquals(Outcome.SENT, wake(p, memory)); assertEquals(1, p.clicks)
    }

    @Test fun anotherConversationAnotherAppOrARunningAnswerTypesNothing() {
        assertEquals(Outcome.OTHER_CONVERSATION, Phone().apply { title = "Other" }.let { p -> wake(p).also { assertTrue(p.written.isEmpty()) } })
        assertEquals(Outcome.NOT_IN_FRONT, Phone().apply { front = "com.kakao.talk" }.let { p -> wake(p).also { assertTrue(p.written.isEmpty()) } })
        val busy = Phone().apply { answering = true }
        assertEquals(Outcome.BUSY, wake(busy)); assertEquals(0, busy.clicks); assertTrue(busy.written.isEmpty())
    }

    @Test fun whatTheOwnerTypesInBetweenIsNeverSentOrCleared() {
        // While the send button is awaited.
        val typing = Phone(); typing.onPause = { typing.box = PHRASE + "그리고" }
        assertEquals(Outcome.NOT_SENT, wake(typing)); assertEquals(0, typing.clicks); assertEquals(PHRASE + "그리고", typing.box)
        // Between the last wait and the press.
        val late = Phone(); late.onRead = { if (it == 3) late.box = PHRASE + "!" }
        assertEquals(Outcome.NOT_SENT, wake(late)); assertEquals(0, late.clicks); assertEquals(PHRASE + "!", late.box)
    }

    @Test fun aStopButtonAfterTypingPressesNothingAndTakesThePhraseBack() {
        val p = Phone(); p.onPause = { p.answering = true }
        assertEquals(Outcome.NOT_SENT, wake(p)); assertEquals(0, p.clicks); assertEquals("", p.box)
    }
}

package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ExactVisibleWindowSearchTest {
    private data class Window(val id: Int, val pkg: String, val hits: List<String> = emptyList())
    private fun find(primary: Window?, other: Sequence<Window>, read: MutableList<Int>) =
        ExactVisibleWindowSearch.find(primary, other, "com.openai.chatgpt", { it.pkg }, { it.id }) {
            read.add(it.id)
            it.hits
        }

    @Test fun exactSentenceCanBeInAnotherExposedWindowOfTheRequestedPackage() {
        val read = mutableListOf<Int>()
        val front = Window(1, "com.openai.chatgpt")
        val chat = Window(2, "com.openai.chatgpt", listOf("테스트 문장"))
        val foreign = Window(3, "com.example.other", listOf("테스트 문장"))
        val result = find(front, sequenceOf(front, foreign, chat), read)!!
        assertEquals(2, result.root.id)
        assertEquals(listOf("테스트 문장"), result.matches)
        assertEquals(listOf(1, 2), read)
    }

    @Test fun noMatchAndNoWindowAreDifferentAndFrontMatchDoesNotProbeOthers() {
        val other = sequenceOf(Window(3, "com.example.other", listOf("테스트 문장")))
        val front = Window(1, "com.openai.chatgpt")
        assertNull(find(null, other, mutableListOf()))
        assertTrue(find(front, other, mutableListOf())!!.matches.isEmpty())
        val matching = front.copy(hits = listOf("테스트 문장"))
        assertEquals(1, find(matching, sequence { error("Unexpected extra search") }, mutableListOf())!!.root.id)
    }
}

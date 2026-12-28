package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class HistoryReaderTest {
    private fun m(vararg t: String) = t.mapIndexed { i, s -> HistoryReader.Msg(s, i * 100) }

    @Test fun pagesScrolledUpMergeOldestFirstWithoutDuplicates() {
        val g = HistoryReader.Merge()
        assertEquals(4, g.add(m("d", "e", "f", "g")))       // newest page
        assertEquals(2, g.add(m("b", "c", "d", "e")))       // scrolled up: overlaps d,e
        assertEquals(2, g.add(m("z", "a", "b", "c")))
        assertEquals(listOf("z", "a", "b", "c", "d", "e", "f", "g"), g.messages.map { it.text })
    }

    @Test fun aRereadPageAddsNothingSoTheReaderCanStop() {
        val g = HistoryReader.Merge(); g.add(m("a", "b", "c"))
        assertEquals(0, g.add(m("a", "b", "c")))
        assertEquals(0, g.add(emptyList()))
    }

    @Test fun twoGenuinelyIdenticalMessagesAreBothKept() {
        val g = HistoryReader.Merge(); g.add(m("ok", "ok", "x"))
        g.add(m("hi", "ok", "ok"))
        assertEquals(listOf("hi", "ok", "ok", "x"), g.messages.map { it.text })
    }

    @Test fun labelsComeFromTextThenDescAndUnlabelledLinesAreDropped() {
        assertEquals("안녕", HistoryReader.labelOf("0.1 TextView \"안녕\" [0,10,100,50]"))
        assertEquals("채팅", HistoryReader.labelOf("0.2 View desc=\"채팅\" c [0,2200,100,2300]"))
        assertNull(HistoryReader.labelOf("0.3 View c [0,0,10,10]"))
        val p = HistoryReader.page(listOf("0.2 TextView \"b\" [0,200,1,1]", "0.1 TextView \"a\" [0,100,1,1]", "0.3 View [0,0,1,1]"))
        assertEquals(listOf("a", "b"), p.map { it.text })
    }
}

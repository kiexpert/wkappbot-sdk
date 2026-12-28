package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationPinnedLiveLifecycleTest {
    private val active = DictationLiveRows.SourceState.ACTIVE
    private fun row(id: String, label: String, text: String) = DictationLiveRows.Row(
        id, LocalCaptionPreview.View("", text), sourceState = active, trackId = "track-$id",
        speakerLabel = label,
    )

    @Test fun scrollingArchiveDoesNotReviseThreeSourceSnapshot() {
        val a = row("a", "화자 1", "첫째")
        val b = row("b", "화자 2", "둘째")
        val c = row("c", "화자 3", "셋째")
        val snapshot = DictationLiveRows.Snapshot(listOf(a,b,c), null, captureActive = true)
        val mode = DictationFollowPolicy.observe(DictationFollowPolicy.Mode(), true, false, false)
        assertFalse(mode.following)
        assertEquals(listOf(a,b,c), snapshot.renderRows())
        val empty = a.copy(view = LocalCaptionPreview.View("",""))
        val revised = snapshot.copy(rows = listOf(empty,b,c.copy(view = LocalCaptionPreview.View("셋째", " 완료"))))
        val display = revised.renderRows()
        assertEquals(listOf("live:source:a","live:source:b","live:source:c"), display.map { it.key })
        assertEquals("화자 1 : ", DictationChatPresentation.pending(empty.progress,empty.displaySpeakerLabel()).prefix)
        assertEquals("화자 2 : ", DictationChatPresentation.live(display[1]).prefix)
        assertEquals("셋째 완료", DictationChatPresentation.live(display[2]).text)
    }

    @Test fun endAndWholeRouteRevocationDoNotRetainOldIdentity() {
        val a = row("a","화자 1","첫째")
        val b = row("b","화자 2","둘째")
        val c = row("c","화자 3","셋째")
        val ended = b.copy(sourceState = DictationLiveRows.SourceState.ENDED)
        val current = DictationLiveRows.Snapshot(listOf(a,b,ended,c),null,true)
        assertEquals(listOf(a,c), current.renderRows())
        assertTrue(current.copy(rows = emptyList(), captureActive = false).renderRows().isEmpty())
        val stillListening = current.copy(rows = emptyList()).renderRows().single()
        assertNull(stillListening.providerSpeakerLabel())
        assertEquals("언논 1",stillListening.displaySpeakerLabel())
        assertFalse(stillListening.hasText)
    }

    @Test fun noPresentationRowCountCap() {
        val rows = (1..30).map { row("s$it","화자 $it","테스트") }
        assertEquals(rows, DictationLiveRows.Snapshot(rows,null,true).renderRows())
    }
}

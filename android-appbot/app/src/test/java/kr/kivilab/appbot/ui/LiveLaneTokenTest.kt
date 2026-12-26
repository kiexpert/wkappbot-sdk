package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

/** The existing "=" acoustic display inside the per-lane row: at the in-progress position, after the latest word. */
class LiveLaneTokenTest {
    private fun word(text: String, lane: LiveWordLane) = LiveWord(text, true, lane)

    @Test fun theTokenSitsAfterTheLatestWordOnItsLaneOnly() {
        val words = listOf(word("왼", LiveWordLane.LEFT), word("오", LiveWordLane.RIGHT))
        val lanes = DictationChatPresentation.lanes(words, "ab")
        assertEquals(listOf(LiveWordLane.LEFT, LiveWordLane.RIGHT), lanes.map { it.lane })
        assertEquals(listOf(null, "=ab"), lanes.map { it.token })
    }

    @Test fun resolvingTheTokenChangesOnlyItsIndex() {
        val before = DictationChatPresentation.lanes(listOf(word("지하철", LiveWordLane.CENTER)), "ab").single()
        val index = before.words.size // the in-progress position
        val after = DictationChatPresentation.lanes(
            listOf(word("지하철", LiveWordLane.CENTER), word("다리", LiveWordLane.CENTER)), "cd").single()
        assertEquals(before.words, after.words.take(index))
        assertEquals("다리", after.words[index].text)
        assertEquals(index + 1, after.words.size)
        assertEquals("=cd", after.token)
    }

    @Test fun onlyTheRouteCurrentRowSuppliesAToken() {
        val progress = DictationLiveProgress.collecting(10, "▁▂")
        val view = LocalCaptionPreview.View("", "다리", listOf(word("다리", LiveWordLane.LEFT)))
        fun token(state: DictationLiveRows.SourceState) = DictationChatPresentation.lanes(view.words,
            DictationChatPresentation.attachedAcoustic(DictationLiveRows.Row(null, view, progress, state))).single().token
        assertEquals("=" + DictationChatPresentation.displayAcoustic(progress), token(DictationLiveRows.SourceState.ACTIVE))
        assertNull(token(DictationLiveRows.SourceState.UNSPECIFIED))
        assertNull(token(DictationLiveRows.SourceState.ENDED))
    }
}

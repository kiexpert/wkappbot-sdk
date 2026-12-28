package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DictationLiveTailTest {
    private fun progress(glyphs: String, breaks: List<Int> = emptyList()) =
        DictationLiveProgress(DictationLiveProgress.Stage.COLLECTING, 1, glyphs, breaks)
    private fun row(own: DictationLiveProgress?, state: DictationLiveRows.SourceState = DictationLiveRows.SourceState.ACTIVE) =
        DictationLiveRows.Row(null, LocalCaptionPreview.View("", "words"), own, state)
    private fun tail(glyphs: String) = DictationChatPresentation.liveTail(row(progress(glyphs)), null)

    @Test fun newestGlyphsBecomeTheCode() {
        assertEquals("AQ", tail("\u2581"))
        assertEquals("AxE", tail("\u2583\u2801"))
        assertEquals("BBQA", tail("\u2584\u2847\u00B7"))
    }

    @Test fun endedRowHasNoTail() {
        val ended = DictationLiveRows.SourceState.ENDED
        assertNull(DictationChatPresentation.liveTail(row(progress("\u2581"), ended), null))
        assertNull(DictationChatPresentation.liveTail(row(null, ended), progress("\u2581")))
    }

    @Test fun atMostSixGlyphsOfTheNewestChunk() {
        val glyphs = "\u2581\u2582\u2583\u2584\u2801".repeat(6)
        val code = checkNotNull(tail(glyphs))
        assertEquals(DictationChatPresentation.encodeAcoustic(glyphs.takeLast(6)), code)
        assertEquals(glyphs.takeLast(6), DictationChatPresentation.decodeAcoustic(code))
        val cut = DictationChatPresentation.liveTail(row(progress("\u2581\u2581\u2581\u2583\u2801", listOf(3))), null)
        assertEquals("AxE", cut)
    }

    @Test fun unassignedEvidenceOnlyWithoutOwnProgress() {
        assertEquals("AQ", DictationChatPresentation.liveTail(row(null), progress("\u2581")))
        assertEquals("(=AQ)", DictationChatPresentation.shownCode("AQ"))
        assertEquals("(교정중...)", SingleRouteLivePresentation.CORRECTING)
        assertEquals("AxE", DictationChatPresentation.liveTail(row(progress("\u2583\u2801")), progress("\u2581")))
    }

    @Test fun aSentenceAwaitingItsFinalShowsNoCode() {
        val waiting = DictationLiveRows.Row(null, LocalCaptionPreview.View("", SingleRouteLivePresentation.CORRECTING),
            null, DictationLiveRows.SourceState.ACTIVE, finished = true)
        assertNull(DictationChatPresentation.liveTail(waiting, progress("\u2581")))
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

/** Invented words only; no microphone, model or recording. */
class DictationFinalReplaceTest {
    private val correcting = SingleRouteLivePresentation.CORRECTING

    private fun hold(p: SingleRouteLivePresentation<String>, key: Any, vararg words: String) =
        p.hold(key, "route", LocalCaptionPreview.View("", words.joinToString(" "),
            words.map { LiveWord(it, false, utterance = 0) }))

    private fun rows(p: SingleRouteLivePresentation<String>) = p.held().map { it.second }
    private fun texts(row: DictationLiveRows.Row) = row.view.words.map { it.text }

    @Test fun twoSpeakersInTurnFinalReplacesOnlyItsOwnRowsWords() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        hold(p, "b", "다")
        assertEquals(listOf("가", "나"), texts(rows(p)[0]))
        assertEquals(listOf("다"), texts(rows(p)[1]))
        p.finalized("a", "가 나 라")
        assertEquals(listOf("가", "나", "라"), texts(rows(p)[0]))
        assertEquals(listOf("다"), texts(rows(p)[1]))
    }

    @Test fun aFinalThatArrivesAfterTheNextSentenceBeganKeepsItsPlaceAndTheNextWords() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        hold(p, "b", "다", "라")
        p.finalized("a", "가 나 마")
        assertEquals(listOf(1L, 2L), rows(p).map { it.utteranceOrdinal })
        assertEquals(listOf("가", "나", "마"), texts(rows(p)[0]))
        assertEquals(listOf("다", "라"), texts(rows(p)[1]))
    }

    @Test fun aFinalThatDiffersFromThePreviewReplacesItsWholeText() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        p.finalized("a", "가 아")
        val row = rows(p)[0]
        assertEquals(listOf("가", "아"), texts(row))
        assertEquals("가 아", row.view.stable + row.view.tentative)
        assertFalse("the correcting label is gone once the final is in", row.view.words.any { it.text == correcting })
    }

    @Test fun aBlankOrUnknownFinalChangesNothingSoNoWordVanishes() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        val before = rows(p)
        p.finalized("a", "   ")
        p.finalized("unknown", "가 나 다")
        assertEquals(before, rows(p))
    }

    @Test fun theStateAndTheNewestCodeShareOnePairOfParentheses() {
        assertEquals("(미확정 =abc)", DictationChatPresentation.wordsState("abc"))
        assertEquals("(미확정)", DictationChatPresentation.wordsState(null))
        assertEquals(1, DictationChatPresentation.wordsState("abc").count { it == '(' })
    }

    @Test fun theNextUtteranceOfTheSameSpeakerGoesOnAfterTheFinal() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        hold(p, "b", "다")
        p.finalized("a", "가 나 라")
        val named = LiveSpeakerRows.named(rows(p)) { 1 }
        assertTrue("a waiting sentence is finished", named.all { it.finished })
        assertEquals("가 나 라 다", named.joinToString(" ") { it.view.stable + it.view.tentative })
    }

    @Test fun tenEndedSentencesWithoutWordsLeaveNoWaitingRow() {
        val p = SingleRouteLivePresentation<String>()
        repeat(10) { p.hold("silent$it", "route", null) }
        repeat(10) { p.hold("blank$it", "route", LocalCaptionPreview.View("", "")) }
        assertTrue(p.held().isEmpty())
    }

    @Test fun aSentenceWithWordsKeepsItsWordsAndDrawsNoLabel() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        assertEquals(1, rows(p).size)
        assertEquals(listOf("가", "나"), texts(rows(p)[0]))
        assertFalse(rows(p)[0].view.words.any { it.text == correcting })
        assertFalse((rows(p)[0].view.stable + rows(p)[0].view.tentative).contains(correcting))
    }

    @Test fun theReviewerConstantIsOffSoNoLabelIsDrawn() {
        assertFalse(SingleRouteLivePresentation.REVIEWER_ON)
    }

    @Test fun aFinalStillReleasesItsWaitingRow() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        p.finalized("a", "가 나 다")
        p.release("a")
        assertTrue(p.held().isEmpty())
    }

    @Test fun theStatusReportListsAWaitingSentenceAsCorrecting() {
        val p = SingleRouteLivePresentation<String>()
        hold(p, "a", "가", "나")
        val stats = DictationLiveStats().also { it.start() }
        stats.observe(null, 0, rows(p))
        val line = stats.snapshot().lines.single()
        assertTrue(line.correcting)
        assertFalse(line.text.contains(correcting))
    }
}

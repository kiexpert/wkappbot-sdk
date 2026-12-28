package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedSentenceSpeakersTest {
    private fun key(sequence: Long, session: String = "s") = DeferredRecognitionQueue.Key(session, sequence, 1000 + sequence)

    @Test fun aSavedLineShowsItsSpeakerInsteadOfAnonymous() {
        val saved = SavedSentenceSpeakers()
        saved.link(key(1)) { 2 }
        val line = DictationChatPresentation.confirmed("안녕", finalizedSentence = true, speakerLabel = saved.label(key(1)))
        assertEquals("화자 2 : ", line.prefix)
        assertEquals("안녕.", line.text)
    }

    @Test fun aSentenceOfAnUnknownVoiceStaysAnonymous() {
        val saved = SavedSentenceSpeakers()
        saved.link(key(1)) { null }
        assertNull(saved.label(key(1)))
        assertNull(saved.label(key(9)))
        assertEquals("익명 : ", DictationChatPresentation.confirmed("안녕", speakerLabel = saved.label(key(1))).prefix)
    }

    @Test fun aNumberThatArrivesOrChangesAfterTheSaveIsShown() {
        val saved = SavedSentenceSpeakers()
        var number: Int? = null
        saved.link(key(1)) { number }
        assertNull(saved.label(key(1)))
        number = 1
        assertEquals("화자 1", saved.label(key(1)))
        number = 3
        assertEquals("화자 3", saved.label(key(1)))
    }

    @Test fun stoppingKeepsTheNumbersAndTheNextCaptureDoesNotChangeThem() {
        val saved = SavedSentenceSpeakers()
        var number: Int? = 2
        saved.link(key(1)) { number }
        saved.settle()
        number = null
        assertEquals("화자 2", saved.label(key(1)))
        saved.link(key(1, "next")) { 1 }
        assertEquals("화자 2", saved.label(key(1)))
        assertEquals("화자 1", saved.label(key(1, "next")))
    }

    @Test fun onlyTheNewestSentencesAreKept() {
        val saved = SavedSentenceSpeakers(bound = 2)
        for (i in 1L..3L) saved.link(key(i)) { i.toInt() }
        assertEquals(listOf(null, "화자 2", "화자 3"), (1L..3L).map { saved.label(key(it)) })
    }
}

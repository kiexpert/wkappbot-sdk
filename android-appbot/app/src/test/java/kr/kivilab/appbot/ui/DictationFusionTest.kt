package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure policy tests for [DictationFusion]: no Android types, no PCM, no decoder. Synthetic strings only. */
class DictationFusionTest {
    private fun evidence(vararg p: Float) = checkNotNull(RetryDecoderEvidence.fromDecoderTokenProbabilities(p))

    private val low = evidence(.12f, .18f, .22f, .3f) // geometric mean ~.194, 4 of 4 weak
    private val doubt = evidence(.45f, .45f)          // .45: doubtful, not very low
    private val high = evidence(.9f, .85f, .8f)

    @Test fun aNonWordPhraseReplacesTheVeryLowConfidenceWhisperSentence() {
        val d = DictationFusion.decide("간호다랑어 봐서", low, "가나다라마바사", liveFromWindow = true, audioMs = 1_000)
        assertEquals(DictationFusion.Outcome.SENSE_VOICE_USED, d?.outcome)
        assertEquals("가나다라마바사", d?.text)
        assertNull(d?.altText)
    }

    @Test fun aConfidentCleanSentenceIsKeptWhateverTheLiveTextSays() {
        val d = DictationFusion.decide("오늘 날씨가 정말 좋아요", high, "오늘 날씨가 정말 좋아", true, 2_000)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, d?.outcome)
        assertEquals("오늘 날씨가 정말 좋아요", d?.text)
        assertNull(d?.altText)
    }

    @Test fun theDoubtBandKeepsWhisperAndPreservesTheLiveAlternative() {
        val d = DictationFusion.decide("간호다랑어 봐서", doubt, "가나다라마바사", true, 1_000)
        assertEquals(DictationFusion.Outcome.WHISPER_WITH_ALT, d?.outcome)
        assertEquals("간호다랑어 봐서", d?.text)
        assertEquals("가나다라마바사", d?.altText)
    }

    @Test fun theVeryLowBoundaryIsExclusive() {
        val below = evidence(.3499f, .3499f)
        val at = evidence(.3501f, .3501f)
        assertEquals(DictationFusion.Outcome.SENSE_VOICE_USED,
            DictationFusion.decide("간호다랑어 봐서", below, "가나다라마바사", true, 1_000)?.outcome)
        assertEquals(DictationFusion.Outcome.WHISPER_WITH_ALT,
            DictationFusion.decide("간호다랑어 봐서", at, "가나다라마바사", true, 1_000)?.outcome)
    }

    @Test fun oneOutlierTokenDoesNotMakeABroadVeryLowConfidence() {
        val outlier = evidence(.02f, .95f, .95f) // geometric mean ~.262, but only 1 of 3 weak tokens
        val d = DictationFusion.decide("간호다랑어 봐서", outlier, "가나다라마바사", true, 1_000)
        assertTrue(d?.outcome != DictationFusion.Outcome.SENSE_VOICE_USED)
    }

    @Test fun anAgreeingLiveTextKeepsWhisperSpacingAndCountsNothingExtra() {
        val d = DictationFusion.decide("가나다라 마바사.", low, "가나다라마바사", true, 1_000)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, d?.outcome)
        assertEquals("가나다라 마바사.", d?.text)
        assertNull(d?.altText)
    }

    @Test fun noLexicalEvidenceOrAnotherEngineMeansNoComparison() {
        assertNull(DictationFusion.decide("간호다랑어 봐서", null, "가나다라마바사", true, 1_000))
        assertNull(DictationFusion.decide("간호다랑어 봐서", low, "가나다라마바사", false, 1_000))
        assertNull(DictationFusion.decide("간호다랑어 봐서", low, "  ", true, 1_000))
        assertNull(DictationFusion.decide("간호다랑어 봐서", low, null, true, 1_000))
    }

    @Test fun anUnsoundLiveTextIsNeverUsedOrPreserved() {
        for (live in listOf("음", "(음악)", "ㅋㅋㅋ", "가", "안녕하세요 안녕하세요 안녕하세요", "hello world")) {
            val d = DictationFusion.decide("간호다랑어 봐서", low, live, true, 1_000)
            assertEquals(live, DictationFusion.Outcome.WHISPER_KEPT, d?.outcome)
            assertEquals("간호다랑어 봐서", d?.text)
            assertNull(live, d?.altText)
        }
    }

    @Test fun mixedLatinAndHangulLiveTextIsAllowedWhenWhisperTextIsKorean() {
        val d = DictationFusion.decide("키비 랩 테스트", low, "KIVI LAB 테스트", true, 1_500)
        assertEquals(DictationFusion.Outcome.SENSE_VOICE_USED, d?.outcome)
        assertEquals("KIVI LAB 테스트", d?.text)
    }

    @Test fun englishOrNumericWhisperKeepsWhisper() {
        val d = DictationFusion.decide("hello world", low, "헬로 월드", true, 1_000)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, d?.outcome)
        assertEquals("hello world", d?.text)
    }

    @Test fun aMostlySimilarReadingKeepsWhisperForItsGrammar() {
        val d = DictationFusion.decide("오늘 날씨가 좋아요", low, "오늘 날씨가 좋네요", true, 1_500)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, d?.outcome)
    }

    @Test fun aLiveTextFarLongerOrShorterThanWhisperIsRejected() {
        val longer = DictationFusion.decide("가나다라마바사", low, "가나다라마바사 그리고 더 많은 말들이 이어집니다", true, 3_000)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, longer?.outcome)
        val shorter = DictationFusion.decide("가나다라마바사 그리고 더 많은 말들", low, "가나다", true, 3_000)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT, shorter?.outcome)
    }

    @Test fun audioBeyondTheWholeClipWindowIsNeverReplaced() {
        assertEquals(DictationFusion.Outcome.SENSE_VOICE_USED,
            DictationFusion.decide("간호다랑어 봐서", low, "가나다라마바사", true, 8_000)?.outcome)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT,
            DictationFusion.decide("간호다랑어 봐서", low, "가나다라마바사", true, 8_001)?.outcome)
        assertEquals(DictationFusion.Outcome.WHISPER_KEPT,
            DictationFusion.decide("간호다랑어 봐서", low, "가나다라마바사", true, 0)?.outcome)
    }

    @Test fun aDecisionAlwaysCarriesTheTrimmedText() {
        val d = DictationFusion.decide(" 간호다랑어 봐서 ", low, " 가나다라마바사 ", true, 1_000)
        assertNotNull(d)
        assertEquals("가나다라마바사", d?.text)
    }
}

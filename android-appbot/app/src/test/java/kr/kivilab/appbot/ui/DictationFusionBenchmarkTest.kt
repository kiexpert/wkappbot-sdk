package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Before/after policy simulation on curated synthetic fixtures: Whisper-only (baseline) versus
 * [DictationFusion] (after). The strings and token probabilities are hand-written fixtures, NOT
 * recorded phone audio; the numbers below are a decision-policy comparison only.
 */
class DictationFusionBenchmarkTest {
    private enum class Kind { NONWORD, CLEAN_CONFIDENT, CLEAN_DOUBT, GUARD }
    private data class Case(val name: String, val kind: Kind, val reference: String, val whisper: String,
        val live: String, val probabilities: FloatArray, val liveFromWindow: Boolean = true, val audioMs: Long = 1_500)

    private val cases = listOf(
        // Very low confidence Whisper hallucination on non-word / rare-word phrases; SenseVoice live text is right.
        Case("nonword-gibberish", Kind.NONWORD, "가나다라마바사", "간호다랑어 봐서", "가나다라마바사", floatArrayOf(.12f, .18f, .22f, .3f)),
        Case("vowel-sequence", Kind.NONWORD, "아야어여오요우유", "아이야 어디 가요", "아야어여오요우유", floatArrayOf(.2f, .25f, .1f, .3f, .28f, .15f)),
        Case("jamo-drill", Kind.NONWORD, "자음모음자판", "자는 모임 시간", "자음모음 자판", floatArrayOf(.25f, .2f, .3f, .18f, .22f)),
        Case("rare-syllables", Kind.NONWORD, "뷁쀍쒫뜍", "벽 뀍 쓰 뚝", "뷁쀍쒫뜍", floatArrayOf(.3f, .22f, .18f, .25f)),
        Case("product-name", Kind.NONWORD, "위즈덤 커널 하네스", "위즈덤 크리스마스", "위즈덤 커널 하네스", floatArrayOf(.28f, .3f, .2f, .15f, .25f, .3f)),
        Case("baby-shark", Kind.NONWORD, "아기상어 뚜루루루", "아기 상어가 노래해요", "아기상어 뚜루루루", floatArrayOf(.3f, .25f, .2f, .28f, .18f)),
        Case("device-name", Kind.NONWORD, "갤럭시 워치 울트라", "갤럭시 워치가 알려줘요", "갤럭시 워치 울트라", floatArrayOf(.22f, .3f, .28f, .2f, .25f)),
        Case("coffee-order", Kind.NONWORD, "에스프레소 샷 추가", "에스프레소 맛이 좋아요", "에스프레소 샷 추가", floatArrayOf(.3f, .2f, .25f, .18f, .22f)),
        Case("mixed-latin", Kind.NONWORD, "KIVI LAB 테스트", "키비 랩 테스트", "KIVI LAB 테스트", floatArrayOf(.25f, .22f, .3f, .18f)),
        // Clean ordinary sentences with confident Whisper: unchanged.
        Case("clean-weather", Kind.CLEAN_CONFIDENT, "오늘 날씨가 정말 좋아요", "오늘 날씨가 정말 좋아요", "오늘 날씨가 정말 좋아", floatArrayOf(.9f, .85f, .8f)),
        Case("clean-meeting", Kind.CLEAN_CONFIDENT, "회의는 세 시에 시작합니다", "회의는 세 시에 시작합니다", "회의는 세시에 시작합니다", floatArrayOf(.88f, .8f, .9f)),
        Case("clean-trip", Kind.CLEAN_CONFIDENT, "내일 아침에 출발할게요", "내일 아침에 출발할게요", "내일 아침 출발할게요", floatArrayOf(.9f, .82f, .86f)),
        Case("clean-library", Kind.CLEAN_CONFIDENT, "도서관에서 책을 빌렸어요", "도서관에서 책을 빌렸어요", "도서관에서 책을 빌렸어", floatArrayOf(.85f, .9f, .8f)),
        Case("clean-walk", Kind.CLEAN_CONFIDENT, "주말에 가족과 산책했어요", "주말에 가족과 산책했어요", "주말에 가족이랑 산책했어요", floatArrayOf(.9f, .82f, .88f)),
        Case("clean-rain", Kind.CLEAN_CONFIDENT, "비가 와서 우산을 챙겼어요", "비가 와서 우산을 챙겼어요", "비가 와서 우산 챙겼어요", floatArrayOf(.86f, .9f, .84f)),
        // Doubt band: Whisper text unchanged, live alternative only preserved.
        Case("doubt-dinner", Kind.CLEAN_DOUBT, "오늘 저녁에 뭐 먹을까요", "오늘 저녁에 뭐 먹을까요", "오늘 밤에 뭐 드실래요", floatArrayOf(.5f, .45f, .4f)),
        Case("doubt-meeting", Kind.CLEAN_DOUBT, "내일 회의 자료 준비했어요", "내일 회의 자료 준비했어요", "내일 모임 자료 챙겼어요", floatArrayOf(.48f, .42f, .5f)),
        // Guards: very low Whisper, but the live reading is not a sound alternative or came from another engine.
        Case("guard-filler", Kind.GUARD, "간호다랑어 봐서", "간호다랑어 봐서", "음", floatArrayOf(.2f, .25f, .3f)),
        Case("guard-english", Kind.GUARD, "hello world", "hello world", "헬로 월드", floatArrayOf(.22f, .3f, .25f)),
        Case("guard-loop", Kind.GUARD, "가나다라마바사", "간호다랑어 봐서", "안녕하세요 안녕하세요 안녕하세요", floatArrayOf(.2f, .22f, .28f), audioMs = 1_000),
        Case("guard-other-engine", Kind.GUARD, "오늘 날씨가 정말 좋아요", "오늘 날씨가 정말 좋아요", "오늘 날씨가 정말 좋아", floatArrayOf(.2f, .25f, .3f), liveFromWindow = false),
    )

    private fun letters(text: String) = text.mapNotNull { if (it.isLetterOrDigit()) it.lowercaseChar() else null }

    private fun edits(a: List<Char>, b: List<Char>): Int {
        var previous = IntArray(b.size + 1) { it }
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            current[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous; previous = current; current = swap
        }
        return previous[b.size]
    }

    private fun decision(c: Case): DictationFusion.Decision? = DictationFusion.decide(
        c.whisper, RetryDecoderEvidence.fromDecoderTokenProbabilities(c.probabilities), c.live, c.liveFromWindow, c.audioMs)

    @Test fun fusionLowersCharacterErrorsOnNonWordsWithoutChangingAnyCleanSentence() {
        var baseEdits = 0; var afterEdits = 0; var refTotal = 0
        var nonwordBase = 0; var nonwordAfter = 0
        var cleanBase = 0; var cleanAfter = 0
        var guardBase = 0; var guardAfter = 0
        val outcomes = mutableMapOf<DictationFusion.Outcome, Int>()
        val rows = ArrayList<String>()
        for (c in cases) {
            val ref = letters(c.reference)
            val base = edits(letters(c.whisper), ref)
            val d = decision(c)
            val chosen = d?.text ?: c.whisper
            val after = edits(letters(chosen), ref)
            if (d != null) outcomes[d.outcome] = (outcomes[d.outcome] ?: 0) + 1
            baseEdits += base; afterEdits += after; refTotal += ref.size
            when (c.kind) {
                Kind.NONWORD -> { nonwordBase += base; nonwordAfter += after }
                Kind.CLEAN_CONFIDENT, Kind.CLEAN_DOUBT -> { cleanBase += base; cleanAfter += after }
                Kind.GUARD -> { guardBase += base; guardAfter += after }
            }
            rows += "${c.name}: baseline=$base after=$after outcome=${d?.outcome}"
        }
        val summary = "cases=${cases.size} refLetters=$refTotal baselineEdits=$baseEdits afterEdits=$afterEdits " +
            "baselineCER=${"%.4f".format(baseEdits.toDouble() / refTotal)} afterCER=${"%.4f".format(afterEdits.toDouble() / refTotal)} " +
            "nonword=$nonwordBase->$nonwordAfter clean=$cleanBase->$cleanAfter guard=$guardBase->$guardAfter " +
            "outcomes=$outcomes"
        println("DICTATION_FUSION_BENCH $summary")
        rows.forEach { println("DICTATION_FUSION_ROW $it") }

        assertTrue("baseline edits must drop", afterEdits < baseEdits)
        assertEquals("nonword errors must drop", 0, nonwordAfter)
        assertTrue(nonwordBase > 0)
        assertEquals("clean confident and doubt sentences must not regress", cleanBase, cleanAfter)
        assertEquals(0, cleanAfter)
        assertEquals("guards keep baseline text", guardBase, guardAfter)
        assertEquals(9, outcomes[DictationFusion.Outcome.SENSE_VOICE_USED])
        assertEquals(2, outcomes[DictationFusion.Outcome.WHISPER_WITH_ALT])
        assertEquals(cases.size - 1, outcomes.values.sum()) // guard-other-engine has no comparison (null)
        assertEquals(cases.size - 1 - 9 - 2, outcomes[DictationFusion.Outcome.WHISPER_KEPT])
    }
}

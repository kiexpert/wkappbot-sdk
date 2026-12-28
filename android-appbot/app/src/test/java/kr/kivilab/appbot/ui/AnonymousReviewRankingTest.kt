package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.ui.AnonymousReviewRanking.Candidate
import kr.kivilab.appbot.ui.AnonymousReviewRanking.Dimension
import kr.kivilab.appbot.ui.AnonymousReviewRanking.Overlap
import kr.kivilab.appbot.ui.AnonymousReviewRanking.Reason
import kr.kivilab.appbot.ui.AnonymousReviewRanking.Review

class AnonymousReviewRankingTest {
    private val good = Candidate(1, .95, .90, .90, 2, .05)
    private val poor = Candidate(2, .30, .40, .30, 0, .60)
    private fun clear(vararg candidates: Candidate) = AnonymousReviewRanking.review(candidates.toList(), Overlap.CLEAR)
    private fun assertReviewOnly(r: Review) {
        assertFalse(r.automaticAccept); assertFalse(r.hardExclude); assertNull(r.calibratedProbability)
    }

    @Test fun exactIllustrativeBounds() {
        val b = AnonymousReviewRanking.bounds(good)
        assertEquals(.945, b.lower, 1e-12); assertEquals(b.lower, b.upper, 1e-12); assertTrue(b.unknown.isEmpty())
        val u = AnonymousReviewRanking.bounds(good.copy(similarity = null, independentObservations = null))
        assertEquals(.365, u.lower, 1e-12); assertEquals(.965, u.upper, 1e-12)
        assertEquals(listOf(Dimension.SIMILARITY, Dimension.INDEPENDENT_OBSERVATIONS), u.unknown)
    }
    @Test fun priorityNeverMeansAcceptance() {
        val r = clear(poor, good)
        assertEquals(listOf(1, 2), r.ranked.map { it.index })
        assertEquals(Reason.REVIEW_PRIORITY_ONLY, r.reason); assertEquals(1, r.priority)
        assertReviewOnly(r)
    }
    @Test fun preserveUnknownCompetitor() {
        val r = clear(good, Candidate(3, null, null, null, null, null))
        assertEquals(2, r.ranked.size); assertNull(r.priority)
        assertEquals(Reason.AMBIGUOUS_MARGIN, r.reason); assertTrue(r.margin!! < 0)
        assertReviewOnly(r)
    }
    @Test fun noUnknownOrOverlapPriority() {
        for ((overlap, reason) in listOf(Overlap.PRESENT to Reason.OVERLAP_UNRESOLVED,
            Overlap.UNKNOWN to Reason.OVERLAP_UNKNOWN)) {
            val r = AnonymousReviewRanking.review(listOf(good, poor), overlap)
            assertEquals(reason, r.reason); assertNull(r.priority); assertReviewOnly(r)
        }
        val r = clear(good.copy(durationSupport = null), poor)
        assertEquals(Reason.MISSING_EVIDENCE, r.reason); assertNull(r.priority)
    }
    @Test fun disqualifyingEvidenceDoesNotDiscardCandidate() {
        for ((candidate, reason) in listOf(good.copy(noiseConflict = .21) to Reason.NOISE_CONFLICT,
            good.copy(independentObservations = 1) to Reason.INSUFFICIENT_INDEPENDENT_OBSERVATIONS,
            good.copy(similarity = .69) to Reason.WEAK_EVIDENCE)) {
            val r = clear(candidate, poor)
            assertEquals(reason, r.reason); assertNull(r.priority); assertEquals(2, r.ranked.size)
            assertReviewOnly(r)
        }
    }
    @Test fun tieAndSingleAreNotPriority() {
        val r = clear(good.copy(index = 8), good)
        assertEquals(listOf(1,8), r.ranked.map { it.index }); assertEquals(Reason.AMBIGUOUS_MARGIN, r.reason)
        assertEquals(0.0, r.margin!!, 0.0); assertNull(r.priority)
        assertEquals(Reason.NO_COMPETITOR, clear(good).reason)
        assertEquals(Reason.NO_CANDIDATE, clear().reason)
    }
    @Test fun rejectsInvalidAndPreservesAllCandidates() {
        assertThrows(IllegalArgumentException::class.java) { good.copy(similarity = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { good.copy(noiseConflict = 1.01) }
        assertThrows(IllegalArgumentException::class.java) { good.copy(independentObservations = -1) }
        assertThrows(IllegalArgumentException::class.java) { clear(good, good) }
        val r = clear(*Array(300) { good.copy(index = it) })
        assertEquals((0 until 300).toList(), r.ranked.map { it.index }); assertNull(r.priority)
    }
}

package kr.kivilab.appbot.ui

/**
 * Release-compiled, review-only port of experiments/anonymous-speaker-study/review_ranking.py.
 * Scores are illustrative evidence bounds, not probabilities. Only current-segment anonymous
 * indices are accepted. The caller must supply genuinely measured, normalized evidence; existing
 * shorthand glyphs and lexical token scores do not establish speaker similarity or independence.
 * No capture, storage, identity, routing, suppression, or automatic acceptance.
 */
internal object AnonymousReviewRanking {
    enum class Dimension { SIMILARITY, CONTINUITY, DURATION_SUPPORT, INDEPENDENT_OBSERVATIONS, NOISE_CONFLICT }
    enum class Overlap { CLEAR, PRESENT, UNKNOWN }
    enum class Reason { NO_CANDIDATE, NO_COMPETITOR, OVERLAP_UNRESOLVED, OVERLAP_UNKNOWN,
        MISSING_EVIDENCE, NOISE_CONFLICT, INSUFFICIENT_INDEPENDENT_OBSERVATIONS,
        WEAK_EVIDENCE, AMBIGUOUS_MARGIN, REVIEW_PRIORITY_ONLY }
    data class Candidate(val index: Int, val similarity: Double?, val continuity: Double?,
        val durationSupport: Double?, val independentObservations: Int?, val noiseConflict: Double?) {
        init {
            require(index >= 0)
            require(independentObservations == null || independentObservations >= 0)
            require(listOf(similarity, continuity, durationSupport, noiseConflict).all {
                it == null || (it.isFinite() && it in 0.0..1.0)
            })
        }
    }
    data class Ranked(val index: Int, val lower: Double, val upper: Double, val unknown: List<Dimension>)
    data class Review(val ranked: List<Ranked>, val priority: Int?, val margin: Double?, val reason: Reason) {
        val automaticAccept: Boolean get() = false
        val hardExclude: Boolean get() = false
        val calibratedProbability: Double? get() = null
    }
    private val weights = doubleArrayOf(.40, .20, .10, .20, .10)
    fun bounds(candidate: Candidate): Ranked {
        val values = listOf(candidate.similarity, candidate.continuity, candidate.durationSupport,
            candidate.independentObservations?.coerceAtMost(2)?.div(2.0),
            candidate.noiseConflict?.let { 1.0 - it })
        val unknown = values.indices.filter { values[it] == null }.map { Dimension.entries[it] }
        var lower = 0.0
        var missing = 0.0
        values.forEachIndexed { i, value ->
            if (value == null) missing += weights[i] else lower += weights[i] * value
        }
        return Ranked(candidate.index, lower.coerceAtMost(1.0), (lower + missing).coerceAtMost(1.0), unknown)
    }
    /** Unknown overlap is not evidence of clear speech. Keep every supplied competing
     * hypothesis. No reference to a device, person, or prior session. */
    fun review(candidates: List<Candidate>, overlap: Overlap = Overlap.UNKNOWN): Review {
        val byIndex = candidates.associateBy { it.index }
        require(byIndex.size == candidates.size)
        val ranked = candidates.map(::bounds).sortedWith(compareByDescending<Ranked> { it.lower }
            .thenByDescending { it.upper }.thenBy { it.index })
        if (ranked.isEmpty()) return Review(ranked, null, null, Reason.NO_CANDIDATE)
        if (ranked.size == 1) return Review(ranked, null, null, Reason.NO_COMPETITOR)
        val best = ranked.first()
        val margin = best.lower - ranked.drop(1).maxOf { it.upper }
        val c = checkNotNull(byIndex[best.index])
        val reason = when {
            overlap == Overlap.PRESENT -> Reason.OVERLAP_UNRESOLVED
            overlap == Overlap.UNKNOWN -> Reason.OVERLAP_UNKNOWN
            best.unknown.isNotEmpty() -> Reason.MISSING_EVIDENCE
            checkNotNull(c.noiseConflict) > .20 -> Reason.NOISE_CONFLICT
            checkNotNull(c.independentObservations) < 2 -> Reason.INSUFFICIENT_INDEPENDENT_OBSERVATIONS
            checkNotNull(c.similarity) < .70 || best.lower < .75 -> Reason.WEAK_EVIDENCE
            margin < .10 -> Reason.AMBIGUOUS_MARGIN
            else -> Reason.REVIEW_PRIORITY_ONLY
        }
        return Review(ranked, best.index.takeIf { reason == Reason.REVIEW_PRIORITY_ONLY }, margin, reason)
    }
}

package kr.kivilab.appbot.ui

/**
 * Read-only advisory re-ranker over the pinned WK15OBS1 observation archive
 * ([Rank15ObservationArchive], 1,062 observations, auto_accept 0).
 *
 * Pure Kotlin/JVM: no Android API, no I/O, no archive mutation, no text output, and no
 * accept path ([AUTO_ACCEPT] is always false). The only output is an advisory order of the
 * caller's existing candidate labels when the non-regression gate allows it.
 *
 * Scores are betterness scores (higher is better), matching the negated distance of the
 * existing [Rank15PublicCandidateBundle.Review] candidates: distance 0 -> score 0.0.
 *
 * Non-regression gate ("never overwrite a better existing prediction or score"):
 *  - no exact observation for the sequence -> baseline returned unchanged (zero impact);
 *  - ambiguous exact key (>1 distinct observed label) -> baseline unchanged;
 *  - the observed label is not already a baseline candidate -> baseline unchanged
 *    (no new label is ever introduced);
 *  - the baseline's top prediction has a strictly higher score than the observation
 *    evidence score -> baseline unchanged.
 * A unique synthetic reference exact key may promote its label to the evidence score
 * ([REFERENCE_EVIDENCE_SCORE], equal to distance 0) only when that score is strictly
 * higher than the existing best score; a candidate's existing score is only ever raised,
 * never lowered. A public human filename label has no canonical ID and is unverified, so
 * it never changes a score: it may only break an exact tie at the top.
 * When nothing is applied, [Decision.candidates] is the same baseline list instance.
 */
internal object Rank15ObservationAdvisory {
    /** No observation is ever promoted to an accepted answer; there is no accept API. */
    const val AUTO_ACCEPT = false
    /** Evidence score of a unique synthetic reference exact key: the same as distance 0. */
    const val REFERENCE_EVIDENCE_SCORE = 0.0

    enum class Basis { SYNTHETIC_REFERENCE, PUBLIC_HUMAN_GALLERY }

    enum class Outcome {
        APPLIED_REFERENCE_PROMOTION,
        APPLIED_REFERENCE_TIE_BREAK,
        APPLIED_HUMAN_TIE_BREAK,
        ALREADY_FIRST,
        NO_OBSERVATION,
        AMBIGUOUS_OBSERVATION,
        CANDIDATE_UNMATCHED,
        BASELINE_HIGHER,
        INVALID_BASELINE,
    }

    /** Existing candidate; [score] higher is better (negated search distance). */
    data class Candidate(val label: Char, val score: Double)

    /** Advisory-only observation label; not an accepted answer, confidence, or text. */
    data class Suggestion(val label: Char, val basis: Basis)

    /**
     * [candidates] is either the unchanged [baseline] instance or a new advisory order.
     * [suggestion] is present only when an exact unique observation was read.
     */
    data class Decision(val outcome: Outcome, val candidates: List<Candidate>,
        val suggestion: Suggestion? = null) {
        val applied: Boolean get() = outcome == Outcome.APPLIED_REFERENCE_PROMOTION ||
            outcome == Outcome.APPLIED_REFERENCE_TIE_BREAK || outcome == Outcome.APPLIED_HUMAN_TIE_BREAK
    }

    fun rerank(archive: Rank15ObservationArchive, rank15: IntArray,
        baseline: List<Candidate>): Decision {
        // Valid baseline: non-empty, distinct labels, finite scores, ordered best-first.
        if (baseline.isEmpty() || baseline.any { !it.score.isFinite() } ||
            baseline.map { it.label }.distinct().size != baseline.size ||
            baseline.zipWithNext().any { (a, b) -> a.score < b.score })
            return Decision(Outcome.INVALID_BASELINE, baseline)

        val reference = archive.reviewExact(rank15)
        val label: Char
        val basis: Basis
        when {
            reference.size == 1 -> { label = reference[0]; basis = Basis.SYNTHETIC_REFERENCE }
            reference.size > 1 -> return Decision(Outcome.AMBIGUOUS_OBSERVATION, baseline)
            else -> {
                val human = archive.reviewHumanExact(rank15)
                when {
                    human.size == 1 -> { label = human[0]; basis = Basis.PUBLIC_HUMAN_GALLERY }
                    human.size > 1 -> return Decision(Outcome.AMBIGUOUS_OBSERVATION, baseline)
                    else -> return Decision(Outcome.NO_OBSERVATION, baseline)
                }
            }
        }
        val suggestion = Suggestion(label, basis)
        val index = baseline.indexOfFirst { it.label == label }
        if (index < 0) return Decision(Outcome.CANDIDATE_UNMATCHED, baseline, suggestion)
        val best = baseline[0].score

        // A public human filename label is unverified and has no numeric evidence score
        // (null): tie-break only, never a score change.
        val evidence: Double? = if (basis == Basis.SYNTHETIC_REFERENCE) REFERENCE_EVIDENCE_SCORE else null
        if (evidence != null) {
            // Existing prediction score is higher than the observation evidence: never overwrite.
            if (best > evidence) return Decision(Outcome.BASELINE_HIGHER, baseline, suggestion)
            if (best == evidence) {
                // Same score as the evidence: only an exact tie at the top can be reordered.
                if (baseline[index].score < best) return Decision(Outcome.BASELINE_HIGHER, baseline, suggestion)
                if (index == 0) return Decision(Outcome.ALREADY_FIRST, baseline, suggestion)
                return Decision(Outcome.APPLIED_REFERENCE_TIE_BREAK, tieBreak(baseline, index), suggestion)
            }
            // best < evidence: the observation score is strictly better than every baseline
            // candidate and the observed candidate's own existing score is lower, so its
            // score is raised to the evidence score (no existing higher score is overwritten).
            val promoted = ArrayList<Candidate>(baseline.size)
            promoted.add(baseline[index].copy(score = evidence))
            for (i in baseline.indices) if (i != index) promoted.add(baseline[i])
            return Decision(Outcome.APPLIED_REFERENCE_PROMOTION, promoted, suggestion)
        }
        // Human filename label: never changes a score; only an exact top tie may move it first.
        if (baseline[index].score < best) return Decision(Outcome.BASELINE_HIGHER, baseline, suggestion)
        if (index == 0) return Decision(Outcome.ALREADY_FIRST, baseline, suggestion)
        return Decision(Outcome.APPLIED_HUMAN_TIE_BREAK, tieBreak(baseline, index), suggestion)
    }

    /** Moves [index] to the front, preserving every score and the order of the rest. */
    private fun tieBreak(baseline: List<Candidate>, index: Int): List<Candidate> {
        val out = ArrayList<Candidate>(baseline.size)
        out.add(baseline[index])
        for (i in baseline.indices) if (i != index) out.add(baseline[i])
        return out
    }
}

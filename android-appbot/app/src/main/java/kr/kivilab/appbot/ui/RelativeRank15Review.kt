package kr.kivilab.appbot.ui

/** Research-only aligned review seam. No accepted text, VAD, speaker, storage or live caller.
 * The caller MUST already have a verified preceding quiet span. If unavailable, keep legacy only.
 * Never infer quiet from energy ranking itself, never modify or retain the raw PCM. */
internal object RelativeRank15Review {
    data class Sequences(val legacy: IntArray, val relative: IntArray?)
    fun describe(pcm: ShortArray, count: Int, verifiedQuietPrefixSamples: Int?): Sequences? {
        if (count !in 1..minOf(pcm.size,288000)) return null
        val legacy = RetrySoundCode.sketch(pcm,count).toIntArray()
        val prefix = verifiedQuietPrefixSamples
        val relative = if(prefix != null && prefix in 512..minOf(1600,count))
            BaselineZeroRank15.sketch(pcm,count,prefix) else null
        return Sequences(legacy,relative)
    }
    /** [observation] is present only when a WK15OBS1 archive was supplied to [reviewAligned]. */
    data class Reviews(val legacy: Rank15PublicCandidateBundle.Review,
        val relative: Rank15PublicCandidateBundle.Review?,
        val observation: Observation? = null)
    /** Read-only WK15OBS1 advisory decisions for the same legacy/relative sequences. */
    data class Observation(val legacy: Rank15ObservationAdvisory.Decision,
        val relative: Rank15ObservationAdvisory.Decision?)

    /** Existing offline review bank API; caller still owns and authorizes the aligned PCM.
     * When [archive] is given, the same sequences also get a read-only advisory re-rank
     * (the baseline review itself is never changed). */
    fun reviewAligned(bank: Rank15PublicCandidateBundle, pcm: ShortArray, count: Int,
        verifiedQuietPrefixSamples: Int?, archive: Rank15ObservationArchive? = null): Reviews? {
        val sequences = describe(pcm, count, verifiedQuietPrefixSamples) ?: return null
        return try {
            val legacy = bank.reviewAlignedSequence(sequences.legacy)
            val relative = sequences.relative?.let(bank::reviewAlignedSequence)
            val observation = archive?.let { obs ->
                Observation(
                    Rank15ObservationAdvisory.rerank(obs, sequences.legacy, baseline(legacy)),
                    relative?.let { r ->
                        sequences.relative?.let { seq -> Rank15ObservationAdvisory.rerank(obs, seq, baseline(r)) }
                    })
            }
            Reviews(legacy, relative, observation)
        } finally { sequences.legacy.fill(0); sequences.relative?.fill(0) }
    }
    /** Maps existing candidate distances to betterness scores (higher is better, 0 = exact). */
    private fun baseline(review: Rank15PublicCandidateBundle.Review): List<Rank15ObservationAdvisory.Candidate> =
        review.candidates.map { Rank15ObservationAdvisory.Candidate(it.label.spelling, -it.distance.toDouble()) }
}

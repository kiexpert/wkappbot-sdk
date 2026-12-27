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
        return try {
            val relative = if(prefix != null && prefix in 512..minOf(1600,count))
                BaselineZeroRank15.sketch(pcm,count,prefix) else null
            Sequences(legacy,relative)
        } catch(e:Throwable) { legacy.fill(0); throw e }
    }
    data class Reviews(val legacy: Rank15PublicCandidateBundle.Review,
        val relative: Rank15PublicCandidateBundle.Review?)

    /** Existing offline review bank API; caller still owns and authorizes the aligned PCM. */
    fun reviewAligned(bank: Rank15PublicCandidateBundle, pcm: ShortArray, count: Int,
        verifiedQuietPrefixSamples: Int?): Reviews? {
        val sequences = describe(pcm, count, verifiedQuietPrefixSamples) ?: return null
        return try {
            Reviews(bank.reviewAlignedSequence(sequences.legacy),
                sequences.relative?.let(bank::reviewAlignedSequence))
        } finally { sequences.legacy.fill(0); sequences.relative?.fill(0) }
    }
}

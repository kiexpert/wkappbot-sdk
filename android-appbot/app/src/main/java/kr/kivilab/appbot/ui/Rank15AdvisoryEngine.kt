package kr.kivilab.appbot.ui

import java.io.InputStream

/** A rank bank is not a sentence decoder. Production qualification and trusted
 * syllable alignment must both exist before a caller can offer audio. */
internal object Rank15AdvisoryContract {
    const val VERSION = "rank15-wk15can2-e0-review-v1"
    const val BANK_SHA = "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"
    const val MAX_SAMPLES = 16_000 // one complete aligned item, never truncation
    /** Build-time qualification disabled: current lexical probe has no syllable alignment. */
    private const val PRODUCT_QUALIFIED = false
    fun productQualified() = PRODUCT_QUALIFIED
    fun productionAlignment(): AlignmentProvider? = null
    data class Descriptor(val version: String, val bankSha: String)
    val bundled = Descriptor(VERSION, BANK_SHA)

    /** Range validation is NOT acoustic validation. Only a qualified alignment
     * producer may call this, from actual aligned syllable evidence. */
    class Span private constructor(val start: Int, val end: Int, val quietPrefix: Int?) {
        companion object {
            fun aligned(start: Int, end: Int, total: Int, verifiedQuietPrefix: Int?): Span? {
                if (start < 0 || end <= start || end > total || end - start !in 512..MAX_SAMPLES) return null
                val prefix = verifiedQuietPrefix?.takeIf { it in 512..minOf(1600,end-start-1) }
                return Span(start,end,prefix)
            }
        }
    }
    fun interface AlignmentProvider {
        /** Called only for a genuine archived lexical probe; no text decomposition,
         * no energy-only guessing or arbitrary offsets. No production provider yet. */
        fun alignedSpan(key: DeferredRecognitionQueue.Key, count: Int): Span?
    }

    data class Evidence(val status: Rank15CandidateSearch.Status, val candidateCount: Int, val tied: Boolean) {
        init { require(candidateCount in 0..40 && (status == Rank15CandidateSearch.Status.CANDIDATE_ONLY || candidateCount == 0)) }
    }
    /** Read-only WK15OBS1 advisory re-rank of the same legacy/relative sequences. */
    data class Observation(val legacy: Rank15ObservationAdvisory.Decision, val relative: Rank15ObservationAdvisory.Decision?)
    /** RAM-only diagnostics, not a recognized label, confidence, speaker or text. */
    data class Metadata(val descriptor: Descriptor, val legacy: Evidence, val relative: Evidence?,
        val uniqueFirstAgreement: Boolean?, val observation: Observation? = null) {
        init { require(relative != null || uniqueFirstAgreement == null) }
    }
    interface Engine : AutoCloseable {
        val descriptor: Descriptor
        fun review(pcm: ShortArray, count: Int, verifiedQuietPrefix: Int?): Metadata?
        override fun close() {}
    }
    class BundledEngine private constructor(private val bank: Rank15PublicCandidateBundle,
        private val archive: Rank15ObservationArchive? = null) : Engine {
        override val descriptor = bundled
        override fun review(pcm: ShortArray, count: Int, verifiedQuietPrefix: Int?): Metadata? {
            if (count !in 512..minOf(pcm.size,MAX_SAMPLES)) return null
            val r = RelativeRank15Review.reviewAligned(bank,pcm,count,verifiedQuietPrefix,archive) ?: return null
            fun evidence(x: Rank15PublicCandidateBundle.Review) = Evidence(x.status,x.candidates.size,x.topTied)
            val relative = r.relative
            val first = r.legacy.candidates.firstOrNull()
            val next = relative?.candidates?.firstOrNull()
            val agreement = if (relative != null && first != null && next != null &&
                !r.legacy.topTied && !relative.topTied &&
                r.legacy.status == Rank15CandidateSearch.Status.CANDIDATE_ONLY &&
                relative.status == Rank15CandidateSearch.Status.CANDIDATE_ONLY) first.label == next.label else null
            val observation = r.observation?.let { Observation(it.legacy,it.relative) }
            return Metadata(descriptor,evidence(r.legacy),relative?.let(::evidence),agreement,observation)
        }
        companion object {
            /** Existing APK-pinned public candidate bank parser; reviewed snapshot
             * selector may replace it only with an explicitly qualified future version.
             * [observations] is the optional WK15OBS1 archive stream: when it loads, the
             * same review sequences also get a read-only advisory re-rank, never an accept. */
            fun open(input: () -> InputStream): BundledEngine? = open(input, null)
            fun open(input: () -> InputStream, observations: (() -> InputStream)?): BundledEngine? = try {
                Rank15PublicCandidateBundle.load(input())?.let { bank ->
                    val archive = observations?.let {
                        try { Rank15ObservationArchive.load(it(),bank) }
                        catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
                    }
                    BundledEngine(bank,archive)
                }
            } catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
        }
    }
}

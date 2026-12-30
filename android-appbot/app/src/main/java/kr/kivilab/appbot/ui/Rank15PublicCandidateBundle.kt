package kr.kivilab.appbot.ui

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Public synthetic-only review bank. No accepted answers or live recognition. */
internal class Rank15PublicCandidateBundle private constructor(
    private val labels: List<Label>,
    private val search: Rank15CandidateSearch,
    private val observations: List<Rank15CandidateSearch.Observation>,
    private val verifiedBankSha: String,
) {
    data class Label(val spelling: Char, val publicCanonicalId: Int?)
    data class Candidate(val label: Label, val distance: Int)
    data class Review(val status: Rank15CandidateSearch.Status, val candidates: List<Candidate>, val topTied: Boolean)
    data class PolicyCandidate(val label: Label, val distance: Double)
    data class PolicyReview(val status: Rank15PolicySearch.Status, val candidates: List<PolicyCandidate>, val topTied: Boolean)
    val labelCount get() = labels.size
    val observationCount get() = OBSERVATIONS
    fun labelFor(spelling: Char): Label? = labels.firstOrNull { it.spelling == spelling }
    internal fun matchesVerifiedBank(sha: String): Boolean = verifiedBankSha == sha
    internal fun sameReviewLabels(other: Rank15PublicCandidateBundle): Boolean = labels.toSet() == other.labels.toSet()
    fun reviewAlignedSequence(rank15: IntArray): Review {
        val result = search.query(rank15)
        // Inner engine IDs are strictly bundle-local 1-based review ordinals, not canonical IDs.
        return Review(result.status, result.candidates.map { Candidate(labels[it.canonicalSyllableId - 1], it.distance) }, result.topTied)
    }

    @Volatile private var policyCache: Pair<Rank15EnginePolicy, Rank15PolicySearch>? = null

    /**
     * Opt-in policy-scored search for this bundle (round-4 engine); null when the policy is not
     * supported by this engine or exceeds the bundle's label bounds. The legacy [reviewAlignedSequence]
     * path above is untouched. Built once per policy instance.
     */
    fun policySearch(policy: Rank15EnginePolicy): Rank15PolicySearch? {
        policyCache?.let { if (it.first === policy) return it.second }
        val built = Rank15PolicySearch.build(observations, policy) ?: return null
        policyCache = policy to built
        return built
    }

    /** Policy-scored review; [mode] 0 = normal, 1 = whisper variant (mode-split gallery). Null when unsupported. */
    fun policyReviewAlignedSequence(rank15: IntArray, policy: Rank15EnginePolicy, mode: Int = 0): PolicyReview? =
        policySearch(policy)?.query(rank15, mode)?.let { result ->
            PolicyReview(result.status, result.candidates.map {
                PolicyCandidate(labels[it.canonicalSyllableId - 1], it.distance)
            }, result.topTied)
        }
    /** Explicit local review only; no new labels, no accepted answers or live renderer. */
    internal fun policyReviewWithLocal(rank15: IntArray, policy: Rank15EnginePolicy,
        mode: Int, observations: Rank15LocalJoin.Observations): PolicyReview? {
        val engine = policySearch(policy) ?: return null
        val original = engine.query(rank15, mode)
        val result = Rank15LocalJoin.review(original, policy, mode, observations,
            { id -> labels[id - 1].spelling.code },
            { ref -> engine.localFineDistance(rank15, ref) }) ?: return null
        return PolicyReview(result.status, result.candidates.map {
            PolicyCandidate(labels[it.canonicalSyllableId - 1], it.distance)
        }, result.topTied)
    }

    companion object {
        const val ASSET_PATH = "dictation-candidates/rank15-public-syllables-v2.bin"
        private const val SIZE = 299504
        private const val LABELS = 619
        private const val OBSERVATIONS = 4770
        private const val SHA256 = "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"

        fun load(input: InputStream): Rank15PublicCandidateBundle? = loadSignedReview(input, SIZE, SHA256)

        /** Only for an already authenticated, compatible review-only package. No auto-accept or new identifiers. */
        internal fun loadSignedReview(input: InputStream, expectedSize: Int, expectedSha: String): Rank15PublicCandidateBundle? = try {
            input.use {
                if (expectedSize !in 12..(12 + OBSERVATIONS * 264) || !expectedSha.matches(Regex("[a-f0-9]{64}"))) return null
                val bytes = ByteArray(expectedSize)
                var offset = 0
                while (offset < expectedSize) {
                    val n = it.read(bytes, offset, expectedSize - offset)
                    if (n <= 0) return null
                    offset += n
                }
                if (it.read() != -1) return null
                val expected = expectedSha.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()
                if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(bytes))) return null
                parse(bytes, expectedSha)
            }
        } catch (cancel: java.util.concurrent.CancellationException) { throw cancel }
        catch (interrupted: java.nio.channels.ClosedByInterruptException) { throw interrupted }
        catch (interrupted: java.nio.channels.FileLockInterruptionException) { throw interrupted }
        catch (interrupted: java.io.InterruptedIOException) { throw interrupted }
        catch (interrupted: InterruptedException) { throw interrupted }
        catch (_: Exception) { null }

        private fun parse(bytes: ByteArray, expectedSha: String): Rank15PublicCandidateBundle? {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fun u16() = b.short.toInt() and 65535
            fun u8() = b.get().toInt() and 255
            val header = ByteArray(8)
            b.get(header)
            if (!header.contentEquals("WK15CAN2".toByteArray(Charsets.US_ASCII))) return null
            if (u16() != LABELS || u16() != OBSERVATIONS) return null
            val labels = mutableListOf<Label>()
            val ordinals = mutableMapOf<Char, Int>()
            val canonical = mutableSetOf<Int>()
            val seen = mutableSetOf<Int>()
            val observations = ArrayList<Rank15CandidateSearch.Observation>(OBSERVATIONS)
            val provenance = IntArray(4)
            repeat(OBSERVATIONS) {
                val id = u16()
                val spelling = u16().toChar()
                val mode = u8()
                val rate = u8()
                val count = u8()
                val source = u8()
                if ((id != 0 && id !in 634..897) || spelling !in '\uAC00'..'\uD7A3' ||
                    mode !in 0..1 || rate !in 0..4 || count !in 1..128 || source !in 1..3 ||
                    ((source and 1 != 0) != (id != 0))) return null
                if (source and 2 != 0 && ((spelling.code - 0xac00) % 28 != 0 || rate !in listOf(0,1,3))) return null
                provenance[source]++
                val label = Label(spelling, id.takeIf { it != 0 })
                val ordinal = ordinals[spelling] ?: run {
                    if (id != 0 && !canonical.add(id)) return null
                    labels.add(label)
                    labels.size.also { ordinals[spelling] = it }
                }
                if (labels[ordinal - 1] != label || !seen.add((ordinal - 1) * 10 + mode * 5 + rate)) return null
                observations.add(Rank15CandidateSearch.Observation(ordinal, IntArray(count) { u16() }, mode, rate))
            }
            if (b.hasRemaining() || labels.size != LABELS || canonical.size != 264 ||
                !provenance.contentEquals(intArrayOf(0,2376,2130,264))) return null
            return Rank15PublicCandidateBundle(labels.toList(), Rank15CandidateSearch.build(observations) ?: return null,
                observations.toList(), expectedSha)
        }
    }
}

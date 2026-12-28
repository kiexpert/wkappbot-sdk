package kr.kivilab.appbot.ui

import kotlin.math.max
import kotlin.math.min

/**
 * Candidate-only research stage for the unchanged RetrySoundCode 15-bit sequence.
 * No capture, segmentation, text decoding, dictionary mutation or auto acceptance.
 * Construction must be performed on a worker; callers must not use an invalidated
 * or unaligned acoustic span. The API supplies no confidence or accepted answer.
 */
internal class Rank15CandidateSearch private constructor(private val refs: List<Ref>, private val ids: IntArray) {
    /** [mode] 0 = normal, 1 = whisper variant; [rate] 0 = baseline rate 1 (the policy gallery), 1..4 the faster rates. */
    data class Observation(val canonicalSyllableId: Int, val rank15: IntArray, val mode: Int = 0, val rate: Int = 0)
    data class Candidate(val canonicalSyllableId: Int, val distance: Int)
    enum class Status { CANDIDATE_ONLY, INVALID_SEQUENCE, EMPTY_BANK, SHORTLIST_OVERFLOW }
    data class Result(val status: Status, val candidates: List<Candidate> = emptyList(), val topTied: Boolean = false)
    private data class Ref(val labelIndex: Int, val q8: IntArray, val q24: IntArray)

    fun query(sequence: IntArray): Result {
        if (!valid(sequence)) return Result(Status.INVALID_SEQUENCE)
        if (refs.isEmpty()) return Result(Status.EMPTY_BANK)
        val q8 = sampled(sequence, 8)
        val coarse = IntArray(ids.size) { INF }
        for (ref in refs) {
            var score = 0
            for (i in q8.indices) score += Integer.bitCount(q8[i] xor ref.q8[i])
            val index = ref.labelIndex
            coarse[index] = min(coarse[index], score)
        }
        // kth label, not kth observation; include all boundary ties, never trim silently.
        val cutoff = coarse.sorted()[min(23, ids.lastIndex)]
        val selected = BooleanArray(ids.size) { coarse[it] <= cutoff }
        if (selected.count { it } > 40) return Result(Status.SHORTLIST_OVERFLOW)
        val q24 = sampled(sequence, 24)
        val fine = IntArray(ids.size) { INF }
        for (ref in refs) if (selected[ref.labelIndex]) {
            fine[ref.labelIndex] = min(fine[ref.labelIndex], dtw24(q24, ref.q24))
        }
        val candidates = ids.indices.filter { selected[it] }.map { Candidate(ids[it], fine[it]) }
            .sortedWith(compareBy<Candidate> { it.distance }.thenBy { it.canonicalSyllableId })
        val cutoff5 = candidates[min(4, candidates.lastIndex)].distance
        return Result(Status.CANDIDATE_ONLY, candidates.takeWhile { it.distance <= cutoff5 },
            candidates.size >= 2 && candidates[0].distance == candidates[1].distance)
    }

    companion object {
        private const val INF = 30000
        private const val MAX_LABELS = 897
        private const val MAX_OBS_PER_LABEL = 10
        // Explicit finite scope: syllables only, at most five rates × two modes each.
        // Reject overflow/inconsistent bank rather than silently discarding observations.
        fun build(observations: List<Observation>): Rank15CandidateSearch? {
            if (observations.size > MAX_LABELS * MAX_OBS_PER_LABEL ||
                observations.any { it.canonicalSyllableId !in 1..MAX_LABELS || !valid(it.rank15) }) return null
            val ids = observations.map { it.canonicalSyllableId }.distinct().sorted().toIntArray()
            val counts = observations.groupingBy { it.canonicalSyllableId }.eachCount()
            if (counts.values.any { it > MAX_OBS_PER_LABEL }) return null
            return Rank15CandidateSearch(observations.map {
                Ref(ids.binarySearch(it.canonicalSyllableId), sampled(it.rank15, 8), sampled(it.rank15, 24))
            }, ids)
        }
        private fun valid(sequence: IntArray): Boolean = sequence.size in 1..128 && sequence.all { code ->
            if (code !in 0..32767) return@all false
            var seen = 0
            for (shift in 0..12 step 3) {
                val bit = 1 shl ((code ushr shift) and 7)
                if ((seen and bit) != 0) return@all false
                seen = seen or bit
            }
            true
        }
        private fun sampled(sequence: IntArray, count: Int): IntArray =
            IntArray(count) { i -> sequence[Math.rint((sequence.size - 1).toDouble() * i / (count - 1)).toInt()] }
        /** Fixed 24-position ±4-band symmetric weighted Hamming DTW; weight 48 per full path. */
        internal fun dtw24(q: IntArray, ref: IntArray): Int {
            require(q.size == 24 && ref.size == 24)
            var prev = IntArray(25) { INF }
            var cur = IntArray(25) { INF }
            prev[0] = 0
            for (i in 1..24) {
                cur.fill(INF)
                for (j in max(1, i - 4)..min(24, i + 4)) {
                    val cost = Integer.bitCount(q[i - 1] xor ref[j - 1])
                    cur[j] = if (i == 1 && j == 1) 2 * cost else
                        minOf(prev[j - 1] + 2 * cost, prev[j] + cost, cur[j - 1] + cost)
                }
                val tmp = prev; prev = cur; cur = tmp
            }
            return prev[24]
        }
    }
}

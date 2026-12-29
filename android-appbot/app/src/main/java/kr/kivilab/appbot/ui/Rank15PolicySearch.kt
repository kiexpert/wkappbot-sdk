package kr.kivilab.appbot.ui

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Policy-scored Rank15 candidate search (round-4 engine).
 *
 * Opt-in: the default [Rank15CandidateSearch] path is untouched and keeps running without any
 * policy. This class runs only when a signed [Rank15EnginePolicy] is supplied (for example the
 * one returned by `DictationEngineOta.activePolicy`). It reproduces the round-4 experiment
 * (`experiments/rank15-expansion/rank15_round4.py`, PR #1455):
 *
 *  1. coarse shortlist  : `coarseBits`-point sampled Hamming over the rate-1 gallery of the
 *                         requested mode (`modeSplit`), top `coarseTopK` labels, boundary ties
 *                         included, more than `coarseCap` -> SHORTLIST_OVERFLOW;
 *  2. optional stage 1  : `cascade.resample`-point CMVN band-rank profile L2, +/-`cascade.band`
 *                         symmetric-2 weighted DTW, best `cascade.topM` labels (score asc, tie by
 *                         label id) are reranked;
 *  3. stage 2           : `fineResample`-point band-rank (CMVN) profile, L1/L2 or Huber(delta)
 *                         cost plus `fineSetrankWeight` * discrete set+rank cost, +/-`fineBand`
 *                         symmetric-2 weighted DTW on float32 costs.
 *
 * Multiple rate-1 observations of one label (only when `modeSplit` is false) are aggregated with
 * the policy softmin tau, exactly like the round-4 template aggregation. `equivalenceClasses`
 * are exposed through [equivalenceGroup] (metric/tie metadata, ranking is unchanged);
 * `localJoin` weights are carried by the policy but no local store is read or written here.
 *
 * Candidate-only research output: no capture, decoding, dictionary mutation or auto acceptance.
 */
internal class Rank15PolicySearch private constructor(
    private val policy: Rank15EnginePolicy,
    private val ids: IntArray,
    private val galleries: Array<Gallery?>,
) {
    private class Gallery(
        /** Engine label indices present in this gallery, ascending. */
        val labelIndexes: IntArray,
        /** Per label slot: raw Rank15 sequences (rate-1 observations only). */
        val observations: Array<Array<IntArray>>,
        /** Per label slot: per observation, [policy.coarseBits]-point sampled codes. */
        val coarse: Array<Array<IntArray>>,
    )

    data class Scored(val canonicalSyllableId: Int, val distance: Double)

    enum class Status { CANDIDATE_ONLY, INVALID_SEQUENCE, INVALID_MODE, EMPTY_BANK, SHORTLIST_OVERFLOW }

    data class Result(
        val status: Status,
        /** Top-5 by score, boundary ties included (same rule as the legacy engine). */
        val candidates: List<Scored> = emptyList(),
        /** Every stage-2 reranked label, score ascending then label id. */
        val scored: List<Scored> = emptyList(),
        /** Every shortlisted label's stage-1 score, aligned with the ascending shortlist ids. */
        val stage1: List<Scored> = emptyList(),
        val topTied: Boolean = false,
    )

    private class QueryRep(val codes: IntArray, val feat: FloatArray)

    /** Index of the policy equivalence group that contains [canonicalSyllableId], or -1. */
    fun equivalenceGroup(canonicalSyllableId: Int): Int {
        for (i in policy.equivalenceClasses.indices) {
            for (id in policy.equivalenceClasses[i]) if (id == canonicalSyllableId) return i
        }
        return -1
    }

    fun query(sequence: IntArray, mode: Int = 0): Result {
        if (!validSequence(sequence)) return Result(Status.INVALID_SEQUENCE)
        if (mode !in 0..1) return Result(Status.INVALID_MODE)
        val gallery = (if (policy.modeSplit) galleries[mode] else galleries[MERGED]) ?: return Result(Status.EMPTY_BANK)
        if (gallery.labelIndexes.isEmpty()) return Result(Status.EMPTY_BANK)

        // ---- stage 0: coarse sampled Hamming shortlist over this mode's rate-1 gallery ----
        val bits = policy.coarseBits
        val qCoarse = sampled(sequence, bits)
        val labelCount = gallery.labelIndexes.size
        val coarse = IntArray(labelCount)
        for (li in 0 until labelCount) {
            var best = Int.MAX_VALUE
            for (c in gallery.coarse[li]) {
                var s = 0
                for (i in 0 until bits) s += Integer.bitCount(qCoarse[i] xor c[i])
                if (s < best) best = s
            }
            coarse[li] = best
        }
        val k = min(policy.coarseTopK, labelCount)
        val sortedCoarse = coarse.copyOf().also { it.sort() }
        val cutoff = sortedCoarse[k - 1]
        val selected = ArrayList<Int>(k + 8)
        for (li in 0 until labelCount) if (coarse[li] <= cutoff) selected.add(li)
        if (selected.size > policy.coarseCap) return Result(Status.SHORTLIST_OVERFLOW)

        // ---- stage 1 (optional cascade prefix): cheap L2 rerank of the shortlist ----
        val cascade = policy.cascade
        val stage1Scored: List<Scored>
        val picked: IntArray
        if (cascade != null) {
            val qStage1 = representation(sequence, cascade.resample, cmvnFor(policy.fineFeature))
            val stage1 = DoubleArray(selected.size)
            for (j in selected.indices) {
                val obs = gallery.observations[selected[j]]
                val scores = DoubleArray(obs.size) { t ->
                    score(qStage1, obs[t], cascade.resample, cascade.band, policy.fineFeature, "l2", 1f, 0f).toDouble()
                }
                stage1[j] = aggregate(scores)
            }
            stage1Scored = selected.indices.map { j -> Scored(ids[gallery.labelIndexes[selected[j]]], stage1[j]) }
            // Best cascade.topM labels (score asc, ties by ascending label id == shortlist order).
            val order = selected.indices.sortedWith(compareBy<Int> { stage1[it] }.thenBy { it })
            val m = min(cascade.topM, order.size)
            picked = order.take(m).sorted().toIntArray()
        } else {
            stage1Scored = emptyList()
            picked = IntArray(selected.size) { it }
        }

        // ---- stage 2: full round-4 fine rerank of the picked labels ----
        val p2 = policy.fineResample
        val cmvn2 = cmvnFor(policy.fineFeature)
        val qStage2 = representation(sequence, p2, cmvn2)
        val huberDelta = policy.fineHuberDelta.toFloat()
        val setrankWeight = policy.fineSetrankWeight.toFloat()
        val scored = ArrayList<Scored>(picked.size)
        for (pos in picked) {
            val obs = gallery.observations[selected[pos]]
            val scores = DoubleArray(obs.size) { t ->
                score(qStage2, obs[t], p2, policy.fineBand, policy.fineFeature, policy.fineDistance,
                    huberDelta, setrankWeight).toDouble()
            }
            scored.add(Scored(ids[gallery.labelIndexes[selected[pos]]], aggregate(scores)))
        }
        scored.sortWith(compareBy<Scored> { it.distance }.thenBy { it.canonicalSyllableId })
        if (scored.isEmpty()) return Result(Status.CANDIDATE_ONLY, emptyList(), emptyList(), stage1Scored, false)
        val cutoff5 = scored[min(4, scored.lastIndex)].distance
        val candidates = scored.takeWhile { it.distance <= cutoff5 }
        val topTied = scored.size >= 2 && scored[0].distance == scored[1].distance
        return Result(Status.CANDIDATE_ONLY, candidates, scored, stage1Scored, topTied)
    }

    /** Uses exactly the signed policy's fine-stage metric; candidate-only, no auto-accept. */
    internal fun localFineDistance(sequence: IntArray, reference: IntArray): Double? {
        if (!validSequence(sequence) || !validSequence(reference)) return null
        val p = policy.fineResample
        return score(representation(sequence, p, cmvnFor(policy.fineFeature)), reference,
            p, policy.fineBand, policy.fineFeature, policy.fineDistance,
            policy.fineHuberDelta.toFloat(), policy.fineSetrankWeight.toFloat()).toDouble()
    }

    private fun aggregate(scores: DoubleArray): Double {
        if (scores.size == 1) return scores[0]
        var m = scores[0]
        for (s in scores) if (s < m) m = s
        var sum = 0.0
        for (s in scores) sum += exp((m - s) / policy.softminTau)
        return m - policy.softminTau * ln(sum)
    }

    private fun representation(sequence: IntArray, p: Int, cmvn: Boolean): QueryRep {
        val codes = sampled(sequence, p)
        return QueryRep(codes, features(codes, cmvn))
    }

    companion object {
        private const val MERGED = 2
        private const val MAX_OBS_PER_LABEL = 10
        private const val INF_FLOAT = 1e12f
        private val SUPPORTED_FEATURES = setOf("band_rank", "band_rank_cmvn")
        private val SUPPORTED_DISTANCES = setOf("l1", "l2", "huber")

        /** True when this engine can apply every scoring field of [policy]. */
        fun supports(policy: Rank15EnginePolicy): Boolean =
            policy.fineSlope == "none" && policy.fineFeature in SUPPORTED_FEATURES &&
                policy.fineDistance in SUPPORTED_DISTANCES &&
                (policy.cascade == null || (policy.cascade.resample in 1..64 && policy.cascade.band in 1..24 &&
                    policy.cascade.topM in 1..policy.coarseTopK))

        /**
         * Build a policy-scored search over [observations]. Labels are the ascending distinct
         * `canonicalSyllableId`s (same numbering the policy's `maxLabels`/`equivalenceClasses` use).
         * Returns null when the policy is unsupported or the observations violate the bounds
         * (id outside `1..maxLabels`, invalid sequence, more than 10 observations per label).
         */
        fun build(observations: List<Rank15CandidateSearch.Observation>, policy: Rank15EnginePolicy): Rank15PolicySearch? {
            if (!supports(policy)) return null
            if (observations.size > policy.maxLabels * MAX_OBS_PER_LABEL) return null
            val counts = HashMap<Int, Int>()
            for (o in observations) {
                if (o.canonicalSyllableId !in 1..policy.maxLabels) return null
                if (o.mode !in 0..1 || o.rate !in 0..4) return null
                if (!validSequence(o.rank15)) return null
                val c = (counts[o.canonicalSyllableId] ?: 0) + 1
                if (c > MAX_OBS_PER_LABEL) return null
                counts[o.canonicalSyllableId] = c
            }
            val ids = counts.keys.toIntArray().also { it.sort() }
            val index = HashMap<Int, Int>(ids.size * 2)
            for (i in ids.indices) index[ids[i]] = i

            fun gallery(filter: (Rank15CandidateSearch.Observation) -> Boolean): Gallery {
                val perLabel = HashMap<Int, ArrayList<IntArray>>()
                for (o in observations) {
                    if (o.rate == 0 && filter(o)) {
                        perLabel.getOrPut(index.getValue(o.canonicalSyllableId)) { ArrayList() }.add(o.rank15)
                    }
                }
                val labelIdx = perLabel.keys.toIntArray().also { it.sort() }
                val obs = Array(labelIdx.size) { i -> perLabel.getValue(labelIdx[i]).toTypedArray() }
                val coarse = Array(labelIdx.size) { i -> Array(obs[i].size) { t -> sampled(obs[i][t], policy.coarseBits) } }
                return Gallery(labelIdx, obs, coarse)
            }

            val galleries = arrayOfNulls<Gallery>(3)
            if (policy.modeSplit) {
                for (m in 0..1) galleries[m] = gallery { it.mode == m }
            } else {
                galleries[MERGED] = gallery { true }
            }
            return Rank15PolicySearch(policy, ids, galleries)
        }

        private fun cmvnFor(feature: String): Boolean = feature == "band_rank_cmvn"

        /** Squared L2 norm of one 8-D frame, associativity matching the numpy einsum reference. */
        private fun norm8(f: FloatArray, pos: Int): Float {
            val b = pos * 8
            val p0 = f[b] * f[b]
            val p1 = f[b + 1] * f[b + 1]
            val p2 = f[b + 2] * f[b + 2]
            val p3 = f[b + 3] * f[b + 3]
            val p4 = f[b + 4] * f[b + 4]
            val p5 = f[b + 5] * f[b + 5]
            val p6 = f[b + 6] * f[b + 6]
            val p7 = f[b + 7] * f[b + 7]
            return ((p0 + p4) + (p1 + p5)) + ((p2 + p6) + (p3 + p7))
        }

        private fun validSequence(sequence: IntArray): Boolean = sequence.size in 1..128 && sequence.all { code ->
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

        /** 8 band ranks of a Rank15 code: 0 = strongest band .. 4, 5 = absent. */
        private fun rankProfiles(codes: IntArray): IntArray {
            val p = codes.size
            val rp = IntArray(p * 8) { 5 }
            for (t in 0 until p) {
                val c = codes[t]
                val base = t * 8
                for (r in 0..4) rp[base + ((c ushr (12 - 3 * r)) and 7)] = r
            }
            return rp
        }

        /** (P, 8) band-rank profile: present band (5 - rank) / 5, absent 0; optional per-band CMVN. */
        private fun features(codes: IntArray, cmvn: Boolean): FloatArray {
            val p = codes.size
            val out = FloatArray(p * 8)
            for (t in 0 until p) {
                val c = codes[t]
                val base = t * 8
                for (r in 0..4) out[base + ((c ushr (12 - 3 * r)) and 7)] = (5f - r.toFloat()) / 5f
            }
            if (!cmvn) return out
            for (b in 0..7) {
                var sum = 0f
                for (t in 0 until p) sum += out[t * 8 + b]
                val mean = sum / p
                var sq = 0f
                for (t in 0 until p) {
                    val d = out[t * 8 + b] - mean
                    sq += d * d
                }
                val denom = sqrt(sq / p) + 1e-3f
                for (t in 0 until p) {
                    val idx = t * 8 + b
                    out[idx] = (out[idx] - mean) / denom
                }
            }
            return out
        }

        private fun score(
            q: QueryRep, refRaw: IntArray, p: Int, band: Int, feature: String, distance: String,
            huberDelta: Float, setrankWeight: Float,
        ): Float {
            val refCodes = sampled(refRaw, p)
            val refFeat = features(refCodes, cmvnFor(feature))
            return dtwScore(q, refCodes, refFeat, p, band, distance, huberDelta, setrankWeight)
        }

        private fun dtwScore(
            q: QueryRep, refCodes: IntArray, refFeat: FloatArray, p: Int, band: Int, distance: String,
            huberDelta: Float, setrankWeight: Float,
        ): Float {
            val qf = q.feat
            val cost = FloatArray(p * p)
            when (distance) {
                "l2" -> {
                    val qn = FloatArray(p)
                    val rn = FloatArray(p)
                    for (i in 0 until p) qn[i] = norm8(qf, i)
                    for (j in 0 until p) rn[j] = norm8(refFeat, j)
                    for (i in 0 until p) for (j in 0 until p) {
                        // Same accumulation order as the numpy reference (einsum norm tree + FMA dot),
                        // done in Double: Math.fma(float) is not available at minSdk.
                        var dot = 0f
                        for (d in 0..7) dot = (qf[i * 8 + d].toDouble() * refFeat[j * 8 + d] + dot).toFloat()
                        var v = qn[i] + rn[j] - 2f * dot
                        if (v < 0f) v = 0f
                        cost[i * p + j] = v
                    }
                }
                "l1" -> for (i in 0 until p) for (j in 0 until p) {
                    var s = 0f
                    for (d in 0..7) s += abs(qf[i * 8 + d] - refFeat[j * 8 + d])
                    cost[i * p + j] = s
                }
                "huber" -> for (i in 0 until p) for (j in 0 until p) {
                    var s = 0f
                    for (d in 0..7) {
                        val diff = abs(qf[i * 8 + d] - refFeat[j * 8 + d])
                        s += if (diff <= huberDelta) (0.5f * diff) * diff else huberDelta * (diff - 0.5f * huberDelta)
                    }
                    cost[i * p + j] = s
                }
            }
            if (setrankWeight > 0f) {
                val qrp = rankProfiles(q.codes)
                val rrp = rankProfiles(refCodes)
                for (i in 0 until p) for (j in 0 until p) {
                    var overlap = 0
                    var rankDiff = 0
                    for (b in 0..7) {
                        val qr = qrp[i * 8 + b]
                        val rr = rrp[j * 8 + b]
                        if (qr < 5 && rr < 5) {
                            overlap++
                            rankDiff += abs(qr - rr)
                        }
                    }
                    val dc = 2f * (5 - overlap) + rankDiff.toFloat()
                    cost[i * p + j] += setrankWeight * dc
                }
            }
            return dtw(cost, p, band)
        }

        /** Symmetric-2 weighted float DTW with a +/-[band] Sakoe-Chiba band (same recurrence as round 4). */
        private fun dtw(cost: FloatArray, p: Int, band: Int): Float {
            val stride = p + 1
            val d = FloatArray(stride * stride) { INF_FLOAT }
            d[0] = 0f
            for (i in 1..p) {
                val lo = maxOf(1, i - band)
                val hi = min(p, i + band)
                for (j in lo..hi) {
                    val c = cost[(i - 1) * p + (j - 1)]
                    val diag = d[(i - 1) * stride + (j - 1)] + 2f * c
                    val up = d[(i - 1) * stride + j] + c
                    val left = d[i * stride + (j - 1)] + c
                    d[i * stride + j] = minOf(diag, up, left)
                }
            }
            return d[p * stride + p]
        }
    }
}

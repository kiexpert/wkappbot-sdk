package kr.kivilab.appbot.ui

/** Explicit candidate reranking, using only confirmed, distinct local templates.
 * The public coarse/cascade shortlist remains authoritative; no new labels, no text output.
 * Missing or invalid local data returns the unmodified public result when policy permits. */
internal object Rank15LocalJoin {
    data class Observation(val labelCp: Int, val mode: Int, val codes: IntArray, val confidence: Double)
    fun interface Observations { fun forLabel(labelCp: Int): List<Observation>? }

    fun review(original: Rank15PolicySearch.Result, policy: Rank15EnginePolicy, mode: Int,
        local: Observations, labelCp: (Int) -> Int, score: (IntArray) -> Double?): Rank15PolicySearch.Result? {
        if (!policy.localJoinEnabled || !policy.modeSplit ||
            original.status != Rank15PolicySearch.Status.CANDIDATE_ONLY || mode !in 0..1) return original
        fun fallback() = original.takeIf { policy.localPublicFallback }
        if (policy.localPersonalWeight == 0.0) return original
        val joined = ArrayList<Rank15PolicySearch.Scored>(original.scored.size)
        var changed = false
        for (pub in original.scored) {
            val cp = labelCp(pub.canonicalSyllableId)
            val rows = local.forLabel(cp) ?: return fallback()
            if (rows.size > 20) return fallback()
            if (rows.any { it.labelCp != cp || it.mode != mode || it.confidence !in 0.0..1.0 })
                return fallback()
            val distinct = rows.filter { it.confidence > 0.0 }.distinctBy { it.codes.toList() }
            if (distinct.isEmpty() || distinct.size < policy.localMinObservations) {
                joined.add(pub)
                continue
            }
            var best = Double.POSITIVE_INFINITY
            for (row in distinct) {
                val distance = score(row.codes) ?: return fallback()
                if (!distance.isFinite() || distance < 0) return fallback()
                best = minOf(best, distance)
            }
            // Signed policy personalWeight controls shrinkage towards clean local candidate.
            // Repeated observations are not independent votes; use unique confirmed templates.
            val n = distinct.sumOf { it.confidence } * policy.localPersonalWeight
            val distance = (pub.distance + n * best) / (1 + n)
            if (!distance.isFinite()) return fallback()
            joined.add(pub.copy(distance = distance))
            changed = true
        }
        if (!changed) return fallback()
        joined.sortWith(compareBy<Rank15PolicySearch.Scored> { it.distance }.thenBy { it.canonicalSyllableId })
        val cutoff = joined[minOf(4, joined.lastIndex)].distance
        return original.copy(candidates = joined.takeWhile { it.distance <= cutoff }, scored = joined,
            topTied = joined.size > 1 && joined[0].distance == joined[1].distance)
    }
}

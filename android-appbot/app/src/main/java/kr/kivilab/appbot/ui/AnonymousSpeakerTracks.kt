package kr.kivilab.appbot.ui

import kotlin.math.sqrt

/**
 * Non-production association state for future diarization embedding input.
 * Own this instance only for a live recording session. Labels are anonymous and
 * recyclable after reset; neither names nor voiceprint lookup/persistence exist.
 * One call per window, chronological order, with exclusive clean speech only.
 */
internal class AnonymousSpeakerTracks(private val dimension: Int, private val cap: Int = 16) {
    init { require(dimension in 1..4096 && cap in 1..64) }

    data class Observation(
        val localId: Int,
        val exclusiveEmbedding: FloatArray?,
        val priorOverlapSeconds: Map<Int, Float>,
        val cleanSeconds: Float,
    )
    private class Track(val vector: FloatArray)
    private data class Proposal(val track: Int?, val score: Float)
    private val tracks = LinkedHashMap<Int, Track>()
    private var next = 0
    val trackCount: Int @Synchronized get() = tracks.size

    private fun normalize(a: FloatArray?): FloatArray? {
        if (a == null || a.size != dimension || a.any { !it.isFinite() }) return null
        val norm = sqrt(a.sumOf { it.toDouble() * it })
        if (norm <= 1e-9 || !norm.isFinite()) return null
        return FloatArray(dimension) { (a[it] / norm).toFloat() }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float =
        a.indices.sumOf { a[it].toDouble() * b[it] }.toFloat().coerceIn(-1f, 1f)

    @Synchronized fun reset() {
        for (t in tracks.values) t.vector.fill(0f)
        tracks.clear()
        next = 0
    }

    /** Return null for ambiguity/short/overlapping-only speech; never invent a speaker. */
    @Synchronized fun assign(observations: List<Observation>): Map<Int, Int?> {
        require(observations.size <= 64 && observations.map { it.localId }.distinct().size == observations.size)
        val result = linkedMapOf<Int, Int?>()
        val vectors = mutableMapOf<Int, FloatArray>()
        val proposals = linkedMapOf<Int, Proposal>()
        try {
            val existing = tracks.keys.toList()
            for (o in observations) {
                result[o.localId] = null
                if (!o.cleanSeconds.isFinite() || o.cleanSeconds < 1.5f) continue
                val v = normalize(o.exclusiveEmbedding) ?: continue
                vectors[o.localId] = v
                if (existing.isEmpty()) {
                    proposals[o.localId] = Proposal(null, 1f)
                    continue
                }
                val scores = existing.map { it to cosine(v, tracks.getValue(it).vector) }
                    .sortedWith(compareByDescending<Pair<Int, Float>> { it.second }.thenByDescending { it.first })
                val (k, high) = scores.first()
                val second = scores.getOrNull(1)?.second ?: -1f
                val temporal = o.priorOverlapSeconds.entries.filter {
                    it.key in tracks && it.value.isFinite() && it.value >= 0f
                }.sortedWith(compareByDescending<Map.Entry<Int, Float>> { it.value }.thenByDescending { it.key })
                val td = temporal.firstOrNull()?.value ?: 0f
                val tk = temporal.firstOrNull()?.key
                val gap = td - (temporal.getOrNull(1)?.value ?: 0f)
                if (tk != null && td >= .8f && gap >= .6f) {
                    val sim = cosine(v, tracks.getValue(tk).vector)
                    if (sim >= .45f && (tk == k || high - sim < .1f)) {
                        proposals[o.localId] = Proposal(tk, sim + .25f)
                    }
                    continue // never override temporal/embedding disagreement
                }
                if (high >= .65f && high - second >= .1f) {
                    proposals[o.localId] = Proposal(k, high)
                } else if (high < .35f && o.cleanSeconds >= 2f && td < .3f) {
                    proposals[o.localId] = Proposal(null, 1f)
                }
            }
            for ((id, p) in proposals) {
                val k = p.track ?: continue
                val rival = proposals.filter { (other, q) -> id != other && q.track == k }
                    .values.maxOfOrNull { it.score }
                if (rival == null || p.score - rival >= .1f) result[id] = k
            }
            for ((id, p) in proposals) {
                if (p.track != null || tracks.size >= cap) continue
                val v = vectors.getValue(id)
                if (proposals.any { (other, q) ->
                    other != id && q.track == null && cosine(v, vectors.getValue(other)) >= .65f
                }) continue
                val k = next++
                tracks[k] = Track(v.copyOf())
                result[id] = k
            }
            for ((id, k) in result) {
                if (k == null || proposals[id]?.track == null) continue
                val t = tracks.getValue(k)
                val v = vectors.getValue(id)
                val blend = FloatArray(dimension) { .85f * t.vector[it] + .15f * v[it] }
                val unit = normalize(blend)
                blend.fill(0f)
                if (unit != null) {
                    unit.copyInto(t.vector)
                    unit.fill(0f)
                }
            }
            return result
        } finally { vectors.values.forEach { it.fill(0f) } }
    }
}

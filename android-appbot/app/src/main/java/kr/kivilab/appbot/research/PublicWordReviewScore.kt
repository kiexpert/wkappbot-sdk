package kr.kivilab.appbot.research

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Standalone review-only scoring contract; no provider/UI/IME/runtime registration. */
object PublicWordReviewScore {
    const val DIMENSION = 324
    data class Reference(val label: String, val rawLandmark: DoubleArray)
    data class Candidate(val label: String, val distance: Double, val autoAccept: Boolean = false)
    fun decodeLE(bytes: ByteArray): DoubleArray {
        require(bytes.size == DIMENSION * 8)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return DoubleArray(DIMENSION) { b.double }.also { require(it.all(Double::isFinite)) }
    }
    fun rank(query: DoubleArray, mean: DoubleArray, scale: DoubleArray, refs: List<Reference>): List<Candidate> {
        require(query.size == DIMENSION && mean.size == DIMENSION && scale.size == DIMENSION)
        require(query.all(Double::isFinite) && mean.all(Double::isFinite) && scale.all { it.isFinite() && it > 0.0 })
        if (refs.isEmpty()) return emptyList()
        require(refs.size <= 1352 && refs.all { it.label.isNotBlank() && it.rawLandmark.size == DIMENSION && it.rawLandmark.all(Double::isFinite) })
        val q = DoubleArray(DIMENSION) { (query[it] - mean[it]) / scale[it] }
        val mins = mutableMapOf<String, Double>()
        for (r in refs) {
            var d = 0.0
            for (i in 0 until DIMENSION) d += abs(q[i] - (r.rawLandmark[i] - mean[i]) / scale[i])
            require(d.isFinite())
            if (d < (mins[r.label] ?: Double.POSITIVE_INFINITY)) mins[r.label] = d
        }
        // Return all ranked labels, including ties; caller must not interpret as an accepted transcript.
        return mins.map { Candidate(it.key, it.value) }.sortedWith(compareBy<Candidate> { it.distance }.thenBy { it.label })
    }
}

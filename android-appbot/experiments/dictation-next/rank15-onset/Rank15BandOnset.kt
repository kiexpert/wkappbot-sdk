package kr.kivilab.appbot.ui

import kotlin.math.*

/** Research-only advisory. Canonical RetrySoundCode symbols stay intact. Each band
 * is independent; no speech hard gate or lexical inference. PCM borrowed per window. */
internal object Rank15BandOnset {
    const val N = 512
    const val HOP = 160
    private val edges = intArrayOf(70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197)
    private val band = IntArray(N / 2 + 1) { i ->
        val hz = i * 16000.0 / N
        (0 until edges.lastIndex).firstOrNull { hz >= edges[it] && hz < edges[it + 1] } ?: -1
    }
    private val hann = DoubleArray(N) { .5 - .5 * cos(2 * PI * it / (N - 1)) }
    /** 8 nibbles of dimensionless onset evidence. Zero = no rising evidence.
     * Low/high outer bands (0/7) still available as advisory noise indicators. */
    data class Frame(val onset: Int, val rank15: Int) {
        fun strength(b: Int): Int { require(b in 0..7); return (onset ushr (4*b)) and 15 }
    }
    class Detector(private val fallWeight: Double = 0.0,
                   private val reflectAttenuation: Boolean = true) {
        init { require(fallWeight in 0.0..0.5) }
        private val floor = DoubleArray(8)
        private val previous = DoubleArray(8)
        private val peak = DoubleArray(8)
        private val age = IntArray(8)
        private var initialized = false
        private val re = DoubleArray(N); private val im = DoubleArray(N); private val e = DoubleArray(8)
        /** Overlapping 32ms input windows with 10ms hop as RetrySoundCode.
         * Onset timing is window-level, not precise sample alignment or linguistic boundary. */
        fun observe(pcm: ShortArray, offset: Int): Frame = withBandEnergies(pcm, offset, ::observeEnergies)

        /** Synchronous borrow for parallel acoustic evidence; one FFT regardless of
         * hypotheses. Callers must not retain or mutate scratch energy values. */
        internal fun <T> withBandEnergies(pcm: ShortArray, offset: Int, consume: (DoubleArray) -> T): T {
            require(offset >= 0 && offset <= pcm.size - N)
            try {
                for (i in 0 until N) re[i] = pcm[offset+i] / 32768.0 * hann[i]
                im.fill(0.0); fft(re, im); e.fill(0.0)
                for (i in band.indices) if (band[i] >= 0) e[band[i]] += re[i]*re[i]+im[i]*im[i]
                return consume(e)
            } finally { re.fill(0.0); im.fill(0.0); e.fill(0.0) }
        }
        /** Exact same band rank/tie order, sans legacy low-power eligibility and
         * decimation. Compare only matching admitted frames; never replace sketch(). */
        fun observeEnergies(energy: DoubleArray): Frame {
            require(energy.size == 8 && energy.all { it.isFinite() && it >= 0.0 })
            var code = 0
            for (b in energy.indices.sortedWith(compareByDescending<Int> { energy[it] }.thenBy { it }).take(5))
                code = (code shl 3) or b
            var bits = 0
            for (b in 0..7) {
                val x = energy[b]
                // Slow-rising/fast-falling noise floor. Use previous band, not global energy.
                val f = max(floor[b], 1e-7)
                val last = previous[b]
                if (initialized) {
                    val ratio = x / max(f, last)
                    val rise = max(0.0, ln(max(1.0, ratio)))
                    // Nearby, weaker reappearance of a recently strong band gets
                    // softer scoring, not a zero/hard gate. Peak decays every hop.
                    val recent = age[b] < 12 && x < peak[b] * .65
                    val weight = if (recent) .25 else 1.0
                    val fall = max(0.0, ln(max(1.0, last / max(f, x))))
                    val advisory = rise * (if (reflectAttenuation) weight else 1.0) + fallWeight * fall
                    val q = (advisory * 3.0).roundToInt().coerceIn(0,15)
                    bits = bits or (q shl (4*b))
                    if (rise * 3.0 >= 4 && !recent) { peak[b] = x; age[b] = 0 }
                    else { peak[b] *= .95; age[b] = (age[b]+1).coerceAtMost(12) }
                    floor[b] += (x-floor[b]) * if (x < floor[b]) .18 else .005
                } else { floor[b] = x; peak[b] = 0.0; age[b] = 12 }
                previous[b] = x
            }
            initialized = true
            return Frame(bits, code)
        }
        /** Clear band recurrence landmarks only, preserving noise floor and previous
         * energy so a new credible boundary cannot erase its first positive rise. */
        internal fun clearLandmarkHistory() { peak.fill(0.0); age.fill(12) }
        /** Clone only bounded scalar history; no sample or spectrum buffer is copied. */
        internal fun copyHistoryFrom(other: Detector) {
            require(other.fallWeight == fallWeight && other.reflectAttenuation == reflectAttenuation)
            other.floor.copyInto(floor); other.previous.copyInto(previous)
            other.peak.copyInto(peak); other.age.copyInto(age); initialized=other.initialized
        }
        fun reset() {
            floor.fill(0.0); previous.fill(0.0); peak.fill(0.0); age.fill(0)
            initialized = false
        }
    }
    private fun fft(re: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val x = re[i]; re[i] = re[j]; re[j] = x }
        }
        var size = 2
        while (size <= N) {
            val angle = -2 * Math.PI / size
            val wr = cos(angle); val wi = sin(angle)
            for (start in 0 until N step size) {
                var r = 1.0; var q = 0.0
                for (i in start until start + size / 2) {
                    val k = i + size / 2
                    val tr = r * re[k] - q * im[k]; val ti = r * im[k] + q * re[k]
                    re[k] = re[i] - tr; im[k] = im[i] - ti
                    re[i] += tr; im[i] += ti
                    val nr = r * wr - q * wi
                    q = r * wi + q * wr; r = nr
                }
            }
            size *= 2
        }
    }
}

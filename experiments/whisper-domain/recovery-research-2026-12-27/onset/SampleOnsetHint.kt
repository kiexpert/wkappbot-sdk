package wkappbot.research.onset

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Route-relative sample coordinate, not a phonetic boundary or calibrated probability. */
internal data class SampleOnsetHint(val sample: Long?, val supportStart: Long,
    val supportEnd: Long, val observedThrough: Long)

/** Worker-only, causal advisory. Borrows existing PCM, retains no PCM.
 * Fixed 32/8ms Hann windows; 1ms fine grid; max 200ms. Never alters VAD or text. */
internal object SampleOnsetEstimator {
    const val MAX_SAMPLES = 3200
    private const val CAL = 1600
    private const val W = 512
    private const val H = 256
    private const val F = 128
    private const val FH = 16
    private val bands = intArrayOf(0, 250, 700, 1500, 3000, 5500, 8001)

    fun inspect(pcm: ShortArray, start: Int, count: Int, absoluteStart: Long): SampleOnsetHint {
        require(start >= 0 && count in 0..MAX_SAMPLES && start <= pcm.size - count && absoluteStart >= 0)
        val end = absoluteStart + count
        fun uncertain(lo: Int, hi: Int) = SampleOnsetHint(null, absoluteStart + lo, absoluteStart + hi, end)
        if (count < CAL + W + H) return uncertain(0, count)
        val coarse = Spectrum(W)
        val ct = coarse.threshold(pcm, start, H, 1.8, 5.0, 8.0, .003, 5e-7)
        val fine = Spectrum(F)
        val ft = fine.threshold(pcm, start, FH, 1.6, 4.5, 10.0, .0025, 4e-7)
        var first = -1
        var firstUnconfirmed = -1
        var s = ((CAL + H - 1) / H) * H
        while (s + W <= count) {
            if (!coarse.active(pcm, start + s, ct)) first = -1
            else if (first < 0) first = s
            else {
                val emission = s + W
                val low = maxOf(CAL, emission - MAX_SAMPLES, first - 640)
                var pos = ((low + FH - 1) / FH) * FH
                var lo = -1
                var last = -1
                var n = 0
                fun coherent() = n >= 6 && n.toDouble() / ((last - lo) / FH + 1) >= .65 &&
                    last + F >= first && lo <= first + W
                fun result() = SampleOnsetHint(absoluteStart + lo + F / 2,
                    absoluteStart + maxOf(CAL, lo - FH), absoluteStart + lo + F, absoluteStart + emission)
                while (pos + F <= emission) {
                    if (fine.active(pcm, start + pos, ft)) {
                        if (lo < 0 || pos - last > 5 * FH) {
                            if (lo >= 0 && coherent()) return result()
                            lo = pos; n = 0
                        }
                        last = pos; n++
                    }
                    pos += FH
                }
                if (lo >= 0 && coherent()) return result()
                if (firstUnconfirmed < 0) firstUnconfirmed = first
                first = -1
            }
            s += H
        }
        return if (firstUnconfirmed >= 0) uncertain(firstUnconfirmed, firstUnconfirmed + W)
        else uncertain(0, count)
    }

    private class Spectrum(private val size: Int) {
        private val hann = DoubleArray(size) { .5 - .5 * cos(2 * PI * it / (size - 1)) }
        private val re = DoubleArray(size)
        private val im = DoubleArray(size)
        private val out = DoubleArray(7)
        private val cosTable = DoubleArray(size / 2) { cos(-2 * PI * it / size) }
        private val sinTable = DoubleArray(size / 2) { sin(-2 * PI * it / size) }
        private val reverse = IntArray(size) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(size)) }
        private fun feature(pcm: ShortArray, offset: Int): DoubleArray {
            var square = 0.0
            for (i in 0 until size) {
                val x = pcm[offset + i] / 32768.0
                square += x * x
                re[reverse[i]] = x * hann[i]
                im[reverse[i]] = 0.0
            }
            var width = 2
            while (width <= size) {
                val half = width / 2
                val stride = size / width
                for (base in 0 until size step width) for (j in 0 until half) {
                    val a = base + j; val b = a + half
                    val c = cosTable[j * stride]; val s = sinTable[j * stride]
                    val r = re[b] * c - im[b] * s; val q = re[b] * s + im[b] * c
                    re[b] = re[a] - r; im[b] = im[a] - q
                    re[a] += r; im[a] += q
                }
                width *= 2
            }
            out.fill(0.0); out[0] = sqrt(square / size)
            var band = 0
            for (k in 0..size / 2) {
                val hz = k * 16000 / size
                while (hz >= bands[band + 1]) band++
                out[band + 1] += (re[k] * re[k] + im[k] * im[k]) / (size * size)
            }
            return out
        }
        private fun median(values: DoubleArray): Double {
            values.sort()
            val mid = values.size / 2
            return if (values.size % 2 != 0) values[mid] else (values[mid - 1] + values[mid]) / 2
        }
        fun threshold(pcm: ShortArray, offset: Int, hop: Int, rmsRatio: Double, bandRatio: Double,
            madRatio: Double, rmsFloor: Double, bandFloor: Double): DoubleArray {
            val rows = Array((CAL - size) / hop + 1) { feature(pcm, offset + it * hop).copyOf() }
            return DoubleArray(7) { col ->
                val m = median(DoubleArray(rows.size) { rows[it][col] })
                val mad = median(DoubleArray(rows.size) { abs(rows[it][col] - m) })
                maxOf(m * (if (col == 0) rmsRatio else bandRatio), m + madRatio * mad,
                    m + (if (col == 0) rmsFloor else bandFloor))
            }
        }
        fun active(pcm: ShortArray, offset: Int, threshold: DoubleArray): Boolean {
            val f = feature(pcm, offset)
            return f.indices.any { f[it] > threshold[it] }
        }
    }
}

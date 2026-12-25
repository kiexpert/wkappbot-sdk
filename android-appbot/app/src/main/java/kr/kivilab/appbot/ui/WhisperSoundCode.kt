package kr.kivilab.appbot.ui

import kotlin.math.*

/** Experimental acoustic shorthand; never speech detection, ASR evidence, or text. */
internal object WhisperSoundCode {
    private const val N = 512
    private const val HOP = 160
    private const val MAX = 288_000
    private const val BANDS = 16
    private const val POOLS = 3
    enum class Hint { NONE, LOW_TONE, HIGH_TONE, DIFFUSE, TRANSIENT, SILENT }
    data class Descriptor(val hint: Hint, val lowFraction: Double, val highFraction: Double,
        val interior: List<Double>, val frames: Int, val activeFrames: Int)
    private val window = DoubleArray(N) { .5 - .5 * cos(2 * PI * it / (N - 1)) }
    private val twCos = DoubleArray(N / 2) { cos(2 * PI * it / N) }
    private val twSin = DoubleArray(N / 2) { -sin(2 * PI * it / N) }
    private fun mel(hz: Double) = 2595 * log10(1 + hz / 700)
    private val band = IntArray(N / 2 + 1) { k ->
        val hz = k * 16000.0 / N
        if (hz < 1021 || hz >= 7000) -1 else
            (((mel(hz) - mel(1021.0)) / (mel(7000.0) - mel(1021.0))) * BANDS).toInt().coerceIn(0, BANDS - 1)
    }
    /** Production advisory path needs only this enum, not interior bands,
     * pooled vectors or aggregate fractions. Keep the same frame boundaries,
     * RMS eligibility, FFT, per-bin loop order and hint threshold arithmetic
     * as describe(). No PCM copy; the caller still owns the borrowed array. */
    fun hint(pcm: ShortArray, count: Int, allowed: () -> Boolean = { true }): Hint? {
        if (count !in N..minOf(MAX, pcm.size) || !allowed()) return null
        val frames = 1 + (count - N) / HOP
        val rms = DoubleArray(frames)
        val maxRms = fillFrameRms(pcm, rms, allowed) ?: return null
        if (maxRms == 0.0) {
            // The final FFT hop may leave a short tail unexamined. SILENT is
            // exact digital silence only, not a low-energy or partial-window guess.
            for (i in 0 until count) if (pcm[i] != 0.toShort()) return null
            return if (allowed()) Hint.SILENT else null
        }
        val re = DoubleArray(N); val im = DoubleArray(N)
        var active = 0; var lowT = 0; var highT = 0; var flatN = 0
        for (f in 0 until frames) {
            if (!allowed()) return null
            if (rms[f] < .1 * maxRms || rms[f] == 0.0) continue
            for (i in 0 until N) re[i] = pcm[f * HOP + i] * window[i]
            im.fill(0.0); fft(re, im)
            var total = 0.0; var narrow = 0.0; var high = 0.0; var peak = 0.0
            for (k in 0..N/2) {
                val e = re[k]*re[k] + im[k]*im[k]
                val hz = k * 16000.0 / N
                total += e; peak = max(peak,e)
                if (hz < 180) narrow += e
                if (hz >= 7507) high += e
            }
            if (total <= 0.0) continue
            active++
            if (peak/total >= .45 && narrow/total > .9) lowT++
            if (peak/total >= .45 && high/total > .9) highT++
            var logSum = 0.0
            for (k in 0..N/2) logSum += ln(max((re[k]*re[k] + im[k]*im[k])/total,1e-12))
            if (exp(logSum/(N/2+1)) * (N/2+1) >= .4) flatN++
        }
        if (!allowed() || active == 0) return null
        val result = classify(active, frames, lowT, highT, flatN)
        return if (allowed()) result else null
    }

    fun describe(pcm: ShortArray, count: Int, allowed: () -> Boolean = { true }): Descriptor? {
        if (count !in N..minOf(MAX, pcm.size) || !allowed()) return null
        val frames = 1 + (count - N) / HOP
        val rms = DoubleArray(frames)
        val maxRms = fillFrameRms(pcm, rms, allowed) ?: return null
        if (maxRms == 0.0) {
            for (i in 0 until count) if (pcm[i] != 0.toShort()) return null
            return if (allowed()) Descriptor(Hint.SILENT,0.0,0.0, emptyList(),frames,0) else null
        }
        val re = DoubleArray(N); val im = DoubleArray(N); val bins = DoubleArray(BANDS)
        val pooled = DoubleArray(POOLS * BANDS); val poolN = IntArray(POOLS)
        var active = 0; var lowT = 0; var highT = 0; var flatN = 0
        var lowSum = 0.0; var highSum = 0.0
        for (f in 0 until frames) {
            if (!allowed()) return null
            if (rms[f] < .1 * maxRms || rms[f] == 0.0) continue
            for (i in 0 until N) re[i] = pcm[f * HOP + i] * window[i]
            im.fill(0.0); fft(re, im); bins.fill(0.0)
            var total = 0.0; var low = 0.0; var narrow = 0.0; var high = 0.0; var peak = 0.0
            for (k in 0..N/2) {
                val e = re[k]*re[k] + im[k]*im[k]
                val hz = k * 16000.0 / N
                total += e; peak = max(peak,e)
                if (hz < 1021) low += e
                if (hz < 180) narrow += e
                if (hz >= 7507) high += e
                if (band[k] >= 0) bins[band[k]] += e
            }
            if (total <= 0.0) continue
            active++; lowSum += low/total; highSum += high/total
            if (peak/total >= .45 && narrow/total > .9) lowT++
            if (peak/total >= .45 && high/total > .9) highT++
            var logSum = 0.0
            for (k in 0..N/2) logSum += ln(max((re[k]*re[k] + im[k]*im[k])/total,1e-12))
            if (exp(logSum/(N/2+1)) * (N/2+1) >= .4) flatN++
            val interiorEnergy = bins.sum()
            if (interiorEnergy > 0.0) {
                val pool = minOf(POOLS-1, f * POOLS / frames)
                for (b in 0 until BANDS) pooled[pool*BANDS+b] += ln(max(bins[b]/interiorEnergy,1e-4))
                poolN[pool]++
            }
        }
        if (!allowed() || active == 0) return null
        val hint = classify(active, frames, lowT, highT, flatN)
        for (p in 0 until POOLS) if (poolN[p] > 0) for (b in 0 until BANDS) pooled[p*BANDS+b] /= poolN[p]
        // Empty pools carry zeros, not a classifier result. Outer bands never enter interior.
        return if (allowed()) Descriptor(hint,(lowSum/active).coerceIn(0.0,1.0),(highSum/active).coerceIn(0.0,1.0),pooled.toList(),frames,active) else null
    }
    // Callers validate the borrowed span and allocate exactly one slot per complete frame.
    // For 16-bit PCM, all 512 squares sum to at most 2^39, exactly representable
    // as Double. Removing the outgoing hop then adding the incoming hop therefore
    // gives the same exact sum as recomputing each frame, including full-scale PCM.
    // Keep one cancellation check before each frame, as in the original scan.
    internal fun fillFrameRms(pcm: ShortArray, rms: DoubleArray, allowed: () -> Boolean): Double? {
        var power = 0.0
        var maxRms = 0.0
        for (f in rms.indices) {
            if (!allowed()) return null
            if (f == 0) {
                for (i in 0 until N) { val x = pcm[i].toDouble(); power += x*x }
            } else {
                val prev = (f - 1) * HOP
                for (i in 0 until HOP) { val x = pcm[prev + i].toDouble(); power -= x*x }
                for (i in 0 until HOP) { val x = pcm[prev + N + i].toDouble(); power += x*x }
            }
            rms[f] = sqrt(power/N)
            maxRms = max(maxRms, rms[f])
        }
        return maxRms
    }

    private fun classify(active: Int, frames: Int, lowT: Int, highT: Int, flatN: Int): Hint = when {
        lowT.toDouble()/active >= .9 -> Hint.LOW_TONE
        highT.toDouble()/active >= .9 -> Hint.HIGH_TONE
        flatN.toDouble()/active >= .9 -> Hint.DIFFUSE
        active.toDouble()/frames < .25 && flatN.toDouble()/active >= .6 -> Hint.TRANSIENT
        else -> Hint.NONE
    }
    // The permutation is independent of PCM, so compute the same swap pairs once.
    // FFT callers still clear im before each transform; only re is permuted.
    private val fftSwaps = run {
        val swaps = IntArray(N)
        var used = 0
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { swaps[used++] = i; swaps[used++] = j }
        }
        swaps.copyOf(used)
    }
    private fun fft(re: DoubleArray, im: DoubleArray) {
        var q = 0
        while (q < fftSwaps.size) {
            val i = fftSwaps[q++]; val j = fftSwaps[q++]
            val t = re[i]; re[i] = re[j]; re[j] = t
        }
        var width = 2
        while (width <= N) {
            val half = width/2; val stride = N/width
            for (start in 0 until N step width) for (k in 0 until half) {
                val a = start+k; val b = a+half; val c = twCos[k*stride]; val s = twSin[k*stride]
                val rr = re[b]*c-im[b]*s; val ii = re[b]*s+im[b]*c
                re[b] = re[a]-rr; im[b] = im[a]-ii; re[a] += rr; im[a] += ii
            }
            width *= 2
        }
    }
}

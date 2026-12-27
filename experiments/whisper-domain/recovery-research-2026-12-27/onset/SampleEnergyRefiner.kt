package wkappbot.research.onset

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/** Research-only sample-index coordinate. Keeps the coarse detector's original
 * support and observed-through evidence; the selected index is a local energy
 * transition, not a phoneme boundary or calibrated probability. */
internal data class SampleEnergyRefinement(val sample: Long, val scannedFrom: Long, val scannedThrough: Long,
    val original: SampleOnsetHint)

/** Read-only causal refinement over an existing bounded, route-relative PCM span.
 * One rolling pass, at most 193 candidate samples, no FFT/PCM copy/retention.
 * Caller supplies RMS from its existing quiet calibration; never infer a speaker,
 * bypass VAD, change archive PCM, or choose a lexical result. */
internal object SampleEnergyRefiner {
    fun inspect(pcm: ShortArray, start: Int, count: Int, absoluteStart: Long,
        original: SampleOnsetHint, referenceRms: Double): SampleEnergyRefinement? {
        require(start >= 0 && count in 0..288000 && start <= pcm.size-count && absoluteStart >= 0)
        require(referenceRms.isFinite() && referenceRms in 0.0..1.0)
        val mid = original.sample ?: return null
        if (absoluteStart > Long.MAX_VALUE-count) return null
        val end=absoluteStart+count
        if (mid !in absoluteStart until end || original.observedThrough !in absoluteStart..end ||
            original.supportStart !in absoluteStart..mid ||
            original.supportEnd !in mid..original.observedThrough) return null
        val m=(mid-absoluteStart).toInt()
        val lo=maxOf(32,m-96,(original.supportStart-absoluteStart).toInt()-32)
        val hi=minOf(count-64,m+96,(original.supportEnd-absoluteStart).toInt()+32,
            (original.observedThrough-absoluteStart).toInt()-64)
        if(lo>hi)return null
        fun power(i:Int):Double { val x=pcm[start+i]/32768.0; return x*x }
        var pre=0.0;var post=0.0
        for(i in lo-32 until lo)pre+=power(i)
        for(i in lo until lo+64)post+=power(i)
        val floor=max(referenceRms*referenceRms,1e-9)
        var best=-Double.MAX_VALUE;var selected=lo
        for(i in lo..hi){
            val score=ln((post/64+floor)/(pre/32+floor))-.002*abs(i-m)
            if(score>best){best=score;selected=i}
            if(i<hi){
                pre+=power(i)-power(i-32)
                post+=power(i+64)-power(i)
            }
        }
        return SampleEnergyRefinement(absoluteStart+selected,absoluteStart+lo,absoluteStart+hi,original)
    }
}

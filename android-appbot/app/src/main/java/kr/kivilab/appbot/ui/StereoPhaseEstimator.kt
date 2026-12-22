package kr.kivilab.appbot.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bounded, streaming 16-kHz stereo relative-delay hints (GCC, PHAT-like weighting).
 * Positive lag means channel 1 arrived after channel 0, NOT a speaker ID or a
 * physical left/right label. Multiple peaks may be echoes, not proof of overlap.
 * Caller supplies a verified, separate stereo route; reset on any discontinuity.
 * No audio leaves the estimator. Single-worker only; offer copies borrowed PCM.
 */
internal class StereoPhaseEstimator(private val maxLagSamples: Int = 8) {
    init { require(maxLagSamples in 2..12) }
    enum class Status { WARMUP, SILENT_OR_DEAD, DUPLICATE_OR_CENTER, LOW_CONFIDENCE, CANDIDATE }
    data class Candidate(val lagSamples: Double, val strength: Double, val support: Double)
    // coincidentLagPeaks means co-present spatial correlation peaks only, never overlap or source count.
    data class Result(val status: Status, val candidates: List<Candidate> = emptyList(),
                      val coincidentLagPeaks: Boolean = false)
    companion object {
        const val SAMPLE_RATE = 16000
        private const val WINDOW = 1024
        private const val HOP = 512
        private const val FFT = 2048 // zero-padded: avoid circular wrapping of the raw window
        private const val HIST = 8
        private const val MIN_HISTORY = 4
        private const val MIN_RMS = 0.002
    }

    private val left = DoubleArray(WINDOW)
    private val right = DoubleArray(WINDOW)
    private val window = DoubleArray(WINDOW) { 0.5 - 0.5*cos(2*PI*it/(WINDOW-1)) }
    private val lr = DoubleArray(FFT)
    private val li = DoubleArray(FFT)
    private val rr = DoubleArray(FFT)
    private val ri = DoubleArray(FFT)
    private val twRe = DoubleArray(FFT/2) { cos(-2*PI*it/FFT) }
    private val twIm = DoubleArray(FFT/2) { sin(-2*PI*it/FFT) }
    private val reversed = IntArray(FFT) { Integer.reverse(it) ushr (32-11) }
    private val lo = (250*FFT/SAMPLE_RATE + 1)
    private val hi = 7000*FFT/SAMPLE_RATE
    // Include a guard bin on either edge so an out-of-range rising slope isn't a lag peak.
    private val radius = maxLagSamples + 1
    private val bins = 2*radius + 1
    private val widths = hi-lo+1
    private val invCos = Array(bins) { b -> DoubleArray(widths) { cos(2*PI*(lo+it)*(b-radius)/FFT) } }
    private val invSin = Array(bins) { b -> DoubleArray(widths) { sin(2*PI*(lo+it)*(b-radius)/FFT) } }
    private val crossRe = DoubleArray(widths)
    private val crossIm = DoubleArray(widths)
    private val mag = DoubleArray(widths)
    private val curve = DoubleArray(bins)
    private val sum = DoubleArray(bins)
    private val history = Array(HIST) { DoubleArray(bins) }
    // Eight short spectra, not audio or speaker features. High inter-window coherence
    // is evidence of a single coherent path/echo, vetoing ambiguous second peaks.
    private val spectra = Array(HIST) { Array(4) { DoubleArray(widths) } }
    private var count = 0
    private var next = 0
    private var fill = 0

    fun reset() {
        fill=0
        clearHistory()
        left.fill(0.0); right.fill(0.0)
        lr.fill(0.0); li.fill(0.0); rr.fill(0.0); ri.fill(0.0)
        crossRe.fill(0.0); crossIm.fill(0.0); mag.fill(0.0); curve.fill(0.0); sum.fill(0.0)
    }

    /** Return the most recent completed window result, or null if no window finished. */
    fun offer(interleaved: ShortArray, frames: Int, offsetFrames: Int = 0): Result? {
        require(offsetFrames >= 0 && frames >= 0 && offsetFrames <= interleaved.size/2 &&
            frames <= interleaved.size/2 - offsetFrames)
        var result: Result? = null
        for (i in offsetFrames until offsetFrames+frames) {
            left[fill] = interleaved[2*i] / 32768.0
            right[fill] = interleaved[2*i+1] / 32768.0
            if (++fill == WINDOW) {
                result=estimateWindow()
                System.arraycopy(left,HOP,left,0,WINDOW-HOP)
                System.arraycopy(right,HOP,right,0,WINDOW-HOP)
                fill=WINDOW-HOP
            }
        }
        return result
    }

    private fun clearHistory() { count=0; next=0; history.forEach{it.fill(0.0)}; spectra.forEach { it.forEach { row -> row.fill(0.0) } } }
    private fun abstain(status: Status): Result { clearHistory(); return Result(status) }

    private fun estimateWindow(): Result {
        var ml=0.0; var mr=0.0
        for(i in 0 until WINDOW) { ml+=left[i]; mr+=right[i] }
        ml/=WINDOW; mr/=WINDOW
        var el=0.0; var er=0.0; var dot=0.0
        lr.fill(0.0); li.fill(0.0); rr.fill(0.0); ri.fill(0.0)
        for(i in 0 until WINDOW) {
            val a=left[i]-ml; val b=right[i]-mr
            el+=a*a; er+=b*b; dot+=a*b
            lr[i]=a*window[i]; rr[i]=b*window[i]
        }
        // A dead/very quiet channel and heavily mismatched channel gain cannot localize.
        if (el<WINDOW*MIN_RMS*MIN_RMS || er<WINDOW*MIN_RMS*MIN_RMS ||
            minOf(el,er)<0.0009*max(el,er)) return abstain(Status.SILENT_OR_DEAD)
        // Gain-scaled or near-identical channels, including ambiguity at zero delay.
        if(abs(dot)/sqrt(el*er)>0.9995) return abstain(Status.DUPLICATE_OR_CENTER)
        fft(lr,li); fft(rr,ri)
        var largest=0.0
        for(j in 0 until widths) {
            val k=j+lo
            val a=rr[k]*lr[k]+ri[k]*li[k]
            val b=ri[k]*lr[k]-rr[k]*li[k]
            crossRe[j]=a; crossIm[j]=b
            mag[j]=sqrt(a*a+b*b)
            spectra[next][0][j]=a; spectra[next][1][j]=b
            spectra[next][2][j]=lr[k]*lr[k]+li[k]*li[k]
            spectra[next][3][j]=rr[k]*rr[k]+ri[k]*ri[k]
            largest=max(largest,mag[j])
        }
        if(largest<=1e-15) return abstain(Status.LOW_CONFIDENCE)
        // Suppress tiny bins that otherwise amplify uncorrelated noise equally under PHAT.
        var weights=0.0; var weights2=0.0
        val floor=largest*0.0015
        for(j in 0 until widths) {
            val m=mag[j]
            val weight=sqrt(m/(m+floor))
            weights+=weight; weights2+=weight*weight
            if(m>1e-15) { crossRe[j]*=weight/m; crossIm[j]*=weight/m }
            else { crossRe[j]=0.0; crossIm[j]=0.0 }
        }
        if(weights2<=0 || weights*weights/weights2<24.0) return abstain(Status.LOW_CONFIDENCE)
        for(b in 0 until bins) {
            var c=0.0
            for(j in 0 until widths) c+=crossRe[j]*invCos[b][j]-crossIm[j]*invSin[b][j]
            curve[b]=c/weights
        }
        // Central peak is intrinsically ambiguous, not a direction.
        if(peak(curve,radius) && curve[radius] >= 0.85*curve.maxOrNull()!!) return abstain(Status.DUPLICATE_OR_CENTER)
        curve.copyInto(history[next])
        next=(next+1)%HIST; count=minOf(count+1,HIST)
        if(count<MIN_HISTORY) return Result(Status.WARMUP)
        sum.fill(0.0)
        for(k in 0 until count) for(b in 0 until bins) sum[b]+=history[k][b]/count
        val peaks=(1 until bins-1).filter { abs(it-radius)>0 && peak(sum,it) }.sortedByDescending{sum[it]}
        val primary=peaks.firstOrNull() ?: return Result(Status.LOW_CONFIDENCE)
        if(sum[primary]<0.22 || support(primary)<0.5) return Result(Status.LOW_CONFIDENCE)
        if(sum[radius]>=sum[primary]*0.85 && peak(sum,radius)) return Result(Status.DUPLICATE_OR_CENTER)
        val first=candidate(primary)
        // Prefer abstention to a second peak unless separate and repeatedly co-present.
        val proposedSecond=peaks.drop(1).firstOrNull { abs(it-primary)>=3 && sum[it]>=max(0.15,sum[primary]*0.30) &&
            support(it)>=0.375 && simultaneous(primary,it)>=0.375 }
        val second=proposedSecond?.takeIf { coherence() < 0.90 }
        return Result(Status.CANDIDATE, if(second==null) listOf(first) else listOf(first,candidate(second)), second!=null)
    }

    private fun coherence():Double {
        var coherenceSum=0.0; var weightSum=0.0
        for(j in 0 until widths) {
            var a=0.0; var b=0.0; var l=0.0; var r=0.0
            for(k in 0 until count) {
                a+=spectra[k][0][j]; b+=spectra[k][1][j]
                l+=spectra[k][2][j]; r+=spectra[k][3][j]
            }
            val power=l*r
            if(power>1e-15) {
                // Quarter-power weight avoids domination by a few loud bins.
                val weight=sqrt(sqrt(power))
                coherenceSum+=weight*((a*a+b*b)/power).coerceIn(0.0,1.0)
                weightSum+=weight
            }
        }
        return if(weightSum>0) coherenceSum/weightSum else 1.0
    }
    private fun peak(v: DoubleArray,i: Int)=v[i]>=v[i-1] && v[i]>v[i+1]
    private fun nearby(v:DoubleArray,b:Int):Boolean {
        for(i in maxOf(1,b-1)..minOf(bins-2,b+1)) {
            if(i!=radius && v[i]>=0.12 && peak(v,i)) return true
        }
        return false
    }
    private fun support(b:Int):Double=(0 until count).count{nearby(history[it],b)}.toDouble()/count
    private fun simultaneous(a:Int,b:Int):Double=(0 until count).count{nearby(history[it],a)&&nearby(history[it],b)}.toDouble()/count
    private fun candidate(b:Int):Candidate {
        val d=sum[b-1]-2*sum[b]+sum[b+1]
        val frac=if(d < -1e-12) (0.5*(sum[b-1]-sum[b+1])/d).coerceIn(-0.5,0.5) else 0.0
        return Candidate((b-radius+frac).coerceIn(-maxLagSamples.toDouble(),maxLagSamples.toDouble()),sum[b],support(b))
    }
    private fun fft(re:DoubleArray,im:DoubleArray) {
        for(i in 0 until FFT) {
            val j=reversed[i]
            if(j>i) {
                val r=re[i]; re[i]=re[j]; re[j]=r
                val m=im[i]; im[i]=im[j]; im[j]=m
            }
        }
        var n=2
        while(n<=FFT) {
            val half=n/2; val step=FFT/n
            for(base in 0 until FFT step n) for(j in 0 until half) {
                val k=j*step; val a=base+j; val b=a+half
                val r=re[b]*twRe[k]-im[b]*twIm[k]
                val m=re[b]*twIm[k]+im[b]*twRe[k]
                re[b]=re[a]-r; im[b]=im[a]-m
                re[a]+=r; im[a]+=m
            }
            n*=2
        }
    }
}

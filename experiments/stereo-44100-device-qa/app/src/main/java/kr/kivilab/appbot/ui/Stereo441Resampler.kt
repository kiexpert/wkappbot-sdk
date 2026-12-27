package kr.kivilab.appbot.ui
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/** Research-only causal 441/160 stereo PCM16 FIR; independent channels. */
internal class Stereo441Resampler {
    private val left=ShortArray(TAPS)
    private val right=ShortArray(TAPS)
    private var inputFrames=0L
    private var outputFrames=0L
    data class Clock(val inputFrames:Long,val outputFrames:Long)
    fun clock()=Clock(inputFrames,outputFrames)
    /** Nominal source center numerator/320, including filter delay. Negative at startup. */
    fun centerNumerator(k:Long):Long {
        require(k>=0)
        return Math.subtractExact(Math.multiplyExact(k,882L), (TAPS-1)*160L)
    }
    fun push(pcm:ShortArray,count:Int,emit:(Long,Short,Short)->Unit) {
        require(count in 0..pcm.size && count%2==0)
        for(i in 0 until count step 2) {
            val ix=(inputFrames%TAPS).toInt()
            left[ix]=pcm[i];right[ix]=pcm[i+1]
            val newest=inputFrames++
            while(true) {
                val phaseIndex=Math.multiplyExact(outputFrames,441L)
                val n=phaseIndex/160
                if(n>newest)break
                check(n==newest)
                val c=coeff[(phaseIndex%160).toInt()];var a=0.0;var b=0.0
                var at=ix
                for(k in 0 until TAPS) {
                    a+=c[k]*left[at];b+=c[k]*right[at]
                    if(--at<0)at=TAPS-1
                }
                emit(outputFrames++,a.roundToInt().coerceIn(-32768,32767).toShort(),
                    b.roundToInt().coerceIn(-32768,32767).toShort())
            }
        }
    }
    fun reset(){left.fill(0);right.fill(0);inputFrames=0;outputFrames=0}
    companion object {
        const val TAPS=256
        private val coeff=Array(160){p->
            val frac=p/160.0;val cutoff=7200.0/44100.0
            val a=DoubleArray(TAPS){k->
                val d=k-(TAPS-1)/2.0+frac
                val sinc=if(d==0.0)2*cutoff else sin(2*PI*cutoff*d)/(PI*d)
                sinc*(.5-.5*cos(2*PI*k/(TAPS-1)))
            }
            val total=a.sum()
            DoubleArray(TAPS){a[it]/total}
        }
    }
}

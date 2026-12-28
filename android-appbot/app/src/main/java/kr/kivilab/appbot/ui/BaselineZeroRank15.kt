package kr.kivilab.appbot.ui
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.max

/** Research-only relative energy variant. Same 8 bands, 512 Hann/160 hop,
 * 5 ranked 3-bit fields and unchanged DTW matcher. Legacy untouched.
 * Calibration is existing preceding quiet context; no raw PCM is modified. */
internal object BaselineZeroRank15 {
    private const val FRAME=512
    private const val HOP=160
    private const val MAX_CODES=128
    private val edges=intArrayOf(70,1021,1397,1699,2647,3557,4919,7507,11197)
    private val hann=DoubleArray(FRAME){.5-.5*cos(2*Math.PI*it/(FRAME-1))}
    private val bandFor=IntArray(FRAME/2+1){i->edges.indices.firstOrNull{it<edges.lastIndex&&i*16000.0/FRAME>=edges[it]&&i*16000.0/FRAME<edges[it+1]}?:-1}
    fun sketch(pcm:ShortArray,count:Int,calibration:Int):IntArray {
        require(count in FRAME..minOf(pcm.size,288000)&&calibration in FRAME..count)
        val frames=(count-FRAME)/HOP+1;val step=(frames+MAX_CODES-1)/MAX_CODES
        val re=DoubleArray(FRAME);val im=DoubleArray(FRAME);val energy=DoubleArray(8);val base=DoubleArray(8)
        fun calc(offset:Int):Double {
            var power=0.0
            for(i in 0 until FRAME){val x=pcm[offset+i]/32768.0;power+=x*x;re[i]=x*hann[i];im[i]=0.0}
            fft(re,im);energy.fill(0.0)
            for(i in bandFor.indices){val b=bandFor[i];if(b>=0)energy[b]+=re[i]*re[i]+im[i]*im[i]}
            return power
        }
        try{
            var basePower=0.0;var n=0
            for(s in 0..calibration-FRAME step HOP){basePower+=calc(s);for(i in base.indices)base[i]+=energy[i];n++}
            basePower/=n;for(i in base.indices)base[i]/=n
            val result=ArrayList<Int>(minOf(frames,MAX_CODES))
            for(f in 0 until frames step step){
                val power=calc(f*HOP)
                if(power-basePower<FRAME*1e-6)continue
                for(i in energy.indices)energy[i]=max(0.0,energy[i]-base[i])
                var code=0;for(b in energy.indices.sortedWith(compareByDescending<Int>{energy[it]}.thenBy{it}).take(5))code=(code shl 3) or b
                result.add(code)
            }
            return result.toIntArray()
        }finally{re.fill(0.0);im.fill(0.0);energy.fill(0.0);base.fill(0.0)}
    }
    private fun fft(re:DoubleArray,im:DoubleArray){
        var j=0
        for(i in 1 until FRAME){var bit=FRAME shr 1;while(j and bit!=0){j=j xor bit;bit=bit shr 1};j=j xor bit
            if(i<j){val x=re[i];re[i]=re[j];re[j]=x;val y=im[i];im[i]=im[j];im[j]=y}}
        var size=2
        while(size<=FRAME){val angle=-2*Math.PI/size;val wr=cos(angle);val wi=sin(angle)
            for(start in 0 until FRAME step size){var r=1.0;var q=0.0;for(i in start until start+size/2){val k=i+size/2;val tr=r*re[k]-q*im[k];val ti=r*im[k]+q*re[k];re[k]=re[i]-tr;im[k]=im[i]-ti;re[i]+=tr;im[i]+=ti;val nr=r*wr-q*wi;q=r*wi+q*wr;r=nr}}
            size*=2
        }
    }
}

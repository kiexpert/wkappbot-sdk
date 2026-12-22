// Reference JVM port only. It is NOT wired to phone capture, ASR, or identity.
// Known candidate delays must be independently established by a genuine stereo
// front end. A split is a review-only candidate, not proof of multiple speakers.
package kr.kivilab.appbot.ui
import kotlin.math.*

internal object SpatialMask {
    const val SR = 16000
    const val N = 512
    const val H = 128
    data class Review(val samples: Array<FloatArray>?, val reason: String, val support: DoubleArray)
    private val hann = DoubleArray(N) { .5-.5*cos(2*PI*it/N) }
    private val cr=DoubleArray(N/2) { cos(2*PI*it/N) }
    private val ci=DoubleArray(N/2) { sin(2*PI*it/N) }
    private fun fft(r: DoubleArray, im: DoubleArray, inverse: Boolean=false) {
        var j=0
        for(i in 1 until N) {
            var bit=N shr 1
            while(j and bit != 0){j=j xor bit;bit=bit shr 1}
            j=j xor bit
            if(i<j){val t=r[i];r[i]=r[j];r[j]=t;val u=im[i];im[i]=im[j];im[j]=u}
        }
        var len=2
        while(len<=N){
            val h=len/2
            val stride=N/len
            for(k in 0 until N step len)for(m in 0 until h){
                val p=k+m; val q=p+h
                val c=cr[m*stride];val s=ci[m*stride]*(if(inverse) 1 else -1)
                val tr=c*r[q]-s*im[q];val ti=c*im[q]+s*r[q]
                r[q]=r[p]-tr;im[q]=im[p]-ti;r[p]+=tr;im[p]+=ti
            }
            len*=2
        }
        if(inverse) for(i in 0 until N){r[i]=r[i]/N;im[i]=im[i]/N}
    }
    fun split(left:FloatArray,right:FloatArray,d0:Double,d1:Double):Review {
        fun reject(reason:String,support:DoubleArray=doubleArrayOf(0.0,0.0))=Review(null,reason,support)
        if(left.size!=right.size || left.size !in SR..(SR*8))return reject("invalid_length")
        if(!d0.isFinite()||!d1.isFinite()||abs(d0)>12||abs(d1)>12||abs(d1-d0)<2)return reject("same_or_unresolved_direction")
        var difference=0.0;var sum=0.0;var energy0=0.0
        for(i in left.indices){
            val a=left[i].toDouble();val b=right[i].toDouble()
            if(!a.isFinite()||!b.isFinite())return reject("invalid_or_silent")
            difference+=(a-b)*(a-b);sum+=(a+b)*(a+b);energy0+=a*a+b*b
        }
        if(energy0<=0)return reject("invalid_or_silent")
        if(difference<.0001*sum)return reject("duplicate_channels")
        val r0=DoubleArray(N);val i0=DoubleArray(N)
        val r1=DoubleArray(N);val i1=DoubleArray(N)
        fun transform(frame:Int){
            for(i in 0 until N){
                val k=frame*H+i-N/2
                r0[i]=(if(k in left.indices)left[k].toDouble() else 0.0)*hann[i]
                r1[i]=(if(k in right.indices)right[k].toDouble() else 0.0)*hann[i]
                i0[i]=0.0;i1[i]=0.0
            }
            fft(r0,i0);fft(r1,i1)
        }
        val frames=(left.size+H-1)/H+1
        var peak=0.0
        for(frame in 0 until frames){
            transform(frame)
            for(k in 0..N/2)peak=max(peak,r0[k]*r0[k]+i0[k]*i0[k]+r1[k]*r1[k]+i1[k]*i1[k])
        }
        val ds=doubleArrayOf(d0,d1)
        val sr=Array(2){s->DoubleArray(N/2+1){k->cos(-2*PI*k*ds[s]/N)}}
        val si=Array(2){s->DoubleArray(N/2+1){k->sin(-2*PI*k*ds[s]/N)}}
        val distinguish=BooleanArray(N/2+1){hypot(sr[0][it]-sr[1][it],si[0][it]-si[1][it])>.7}
        val rr=Array(2){DoubleArray(N)};val ii=Array(2){DoubleArray(N)}
        val out=Array(2){DoubleArray(left.size)}
        val norm=DoubleArray(left.size)
        val activity=DoubleArray(2);var base=0.0
        val cost=DoubleArray(2)
        val weights=DoubleArray(2)
        for(frame in 0 until frames){
            transform(frame)
            for(k in 0..N/2){
                val energy=r0[k]*r0[k]+i0[k]*i0[k]+r1[k]*r1[k]+i1[k]*i1[k]
                val den=energy+max(peak*1e-12,1e-15)
                for(s in 0..1){
                    val er=r1[k]-(sr[s][k]*r0[k]-si[s][k]*i0[k])
                    val ei=i1[k]-(sr[s][k]*i0[k]+si[s][k]*r0[k])
                    cost[s]=(er*er+ei*ei)/den
                    weights[s]=exp(-cost[s]/.18)
                }
                if(distinguish[k] && energy>peak*1e-5){
                    base+=energy
                    val winner=if(cost[0]<=cost[1])0 else 1
                    if(cost[winner]<.12 && abs(cost[0]-cost[1])>.15)activity[winner]+=energy
                }
                val total=max(weights[0]+weights[1],1e-12)
                for(s in 0..1){
                    val mask=weights[s]/total
                    rr[s][k]=mask*.5*(r0[k]+sr[s][k]*r1[k]+si[s][k]*i1[k])
                    ii[s][k]=mask*.5*(i0[k]+sr[s][k]*i1[k]-si[s][k]*r1[k])
                    if(k>0&&k<N/2){rr[s][N-k]=rr[s][k];ii[s][N-k]=-ii[s][k]}
                }
            }
            for(s in 0..1)fft(rr[s],ii[s],true)
            for(i in 0 until N){
                val k=frame*H+i-N/2
                if(k in left.indices){
                    norm[k]+=hann[i]*hann[i]
                    for(s in 0..1)out[s][k]+=rr[s][i]*hann[i]
                }
            }
        }
        val share=DoubleArray(2){activity[it]/max(base,1e-15)}
        if(base<=0||share.min()<.12||share.sum()<.55)return reject("weak_or_poor_delay_fit",share)
        return Review(Array(2){s->FloatArray(left.size){i->(out[s][i]/max(norm[i],1e-15)).toFloat()}},"review_candidate",share)
    }
}

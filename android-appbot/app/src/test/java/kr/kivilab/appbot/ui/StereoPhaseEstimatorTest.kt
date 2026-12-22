package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class StereoPhaseEstimatorTest {
    private fun noise(seed:Int,n:Int=8192):ShortArray {
        val r=Random(seed); return ShortArray(n){r.nextInt(-9000,9001).toShort()}
    }
    private fun shift(a:ShortArray,i:Int,lag:Int)=a.getOrElse(i-lag){0}.toInt()
    private fun stereo(a:ShortArray, b:ShortArray)=ShortArray(a.size*2){if(it%2==0)a[it/2] else b[it/2]}
    private fun run(l:ShortArray,r:ShortArray):StereoPhaseEstimator.Result =
        StereoPhaseEstimator().offer(stereo(l,r),l.size)!!
    @Test fun signsAndFractionalInterpolationStayBounded() {
        val a=noise(17)
        for(lag in listOf(-8,-4,-2,2,4,8)) {
            val b=ShortArray(a.size){shift(a,it,lag).toShort()}
            val out=run(a,b)
            assertEquals(StereoPhaseEstimator.Status.CANDIDATE,out.status)
            assertEquals(1,out.candidates.size)
            assertEquals(lag.toDouble(),out.candidates[0].lagSamples,0.15)
        }
    }
    @Test fun persistentDistinctSimultaneousPeaks() {
        val a=noise(17); val b=noise(19)
        val l=ShortArray(a.size){(a[it]+b[it]).toShort()}
        val r=ShortArray(a.size){(shift(a,it,4)+shift(b,it,-4)).toShort()}
        val out=run(l,r)
        assertTrue(out.coincidentLagPeaks)
        assertEquals(2,out.candidates.size)
        assertTrue(out.candidates.any{abs(it.lagSamples-4)<0.3})
        assertTrue(out.candidates.any{abs(it.lagSamples+4)<0.3})
    }
    @Test fun strongCoherentReflectionDoesNotProveTwoSources() {
        val a=noise(91)
        val l=ShortArray(a.size){(a[it]+0.9*shift(a,it,20)).toInt().toShort()}
        val r=ShortArray(a.size){(shift(a,it,4)+0.9*shift(a,it,16)).toInt().toShort()}
        val out=run(l,r)
        assertEquals(1,out.candidates.size)
        assertFalse(out.coincidentLagPeaks)
        assertEquals(4.0,out.candidates.first().lagSamples,0.5)
    }
    @Test fun duplicateGainAndDeadChannelAbstain() {
        val a=noise(2)
        assertEquals(StereoPhaseEstimator.Status.DUPLICATE_OR_CENTER,run(a,a).status)
        assertEquals(StereoPhaseEstimator.Status.DUPLICATE_OR_CENTER,run(a,ShortArray(a.size){(a[it]/2).toShort()}).status)
        assertEquals(StereoPhaseEstimator.Status.SILENT_OR_DEAD,run(a,ShortArray(a.size)).status)
    }
    @Test fun independentNoiseAndOutOfRangeAbstain() {
        val a=noise(3)
        assertTrue(run(a,noise(4)).candidates.isEmpty())
        assertTrue(run(a,ShortArray(a.size){shift(a,it,20).toShort()}).candidates.isEmpty())
    }
    @Test fun chunkingAndReset() {
        val a=noise(5);val r=ShortArray(a.size){shift(a,it,4).toShort()};val pcm=stereo(a,r)
        val est=StereoPhaseEstimator()
        var out:StereoPhaseEstimator.Result?=null
        var off=0
        while(off<a.size) {
            val n=minOf(333,a.size-off); out=est.offer(pcm,n,off)?:out;off+=n
        }
        assertEquals(run(a,r),out)
        est.reset()
        assertNull(est.offer(pcm,100))
        assertEquals(StereoPhaseEstimator.Status.WARMUP,est.offer(pcm,924,100)!!.status)
    }
    @Test fun boundsRejectBadArguments() {
        val e=StereoPhaseEstimator()
        for((frames,offset) in listOf(-1 to 0,1 to -1,2 to 0,Int.MAX_VALUE to 1))
            assertThrows(IllegalArgumentException::class.java){e.offer(ShortArray(2),frames,offset)}
        assertThrows(IllegalArgumentException::class.java){StereoPhaseEstimator(13)}
    }
}

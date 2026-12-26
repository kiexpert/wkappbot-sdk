package kr.kivilab.appbot.ui
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
class Rank15BoundaryOnsetFlowTest {
    private fun e(x:Double)=DoubleArray(8).also { it[2]=x;it[0]=2000.0 }
    private fun init(h:Rank15BoundaryOnsetFlow) {
        repeat(8){h.observeEnergies(e(.001))};h.observeEnergies(e(.05));repeat(4){h.observeEnergies(e(.001))}
    }
    @Test fun credibleBoundaryPreservesQuietFirstRiseAndCanonicalRank() {
        val a=Rank15BoundaryOnsetFlow();val b=Rank15BoundaryOnsetFlow();init(a);init(b)
        val no=a.observeEnergies(e(.012));val yes=b.observeEnergies(e(.012),Rank15BoundaryOnsetFlow.Boundary.CREDIBLE)
        println("same-band direct repeat continuous=${no.primary.strength(2)}, boundary=${yes.primary.strength(2)}")
        assertEquals(no.primary.rank15,yes.primary.rank15)
        assertEquals(2,no.primary.strength(2));assertEquals(7,yes.primary.strength(2));assertNotNull(yes.continuity)
        assertNull(yes.alternative)
    }
    @Test fun ambiguousForkPreservesBothAndExpires() {
        val flow=Rank15BoundaryOnsetFlow();init(flow)
        val v=flow.observeEnergies(e(.012),Rank15BoundaryOnsetFlow.Boundary.AMBIGUOUS)
        assertNotNull(v.alternative);assertEquals(v.primary.rank15,v.alternative!!.rank15)
        assertTrue(v.alternative.strength(2)>v.primary.strength(2))
        repeat(11) { assertNotNull(flow.observeEnergies(e(.001),Rank15BoundaryOnsetFlow.Boundary.AMBIGUOUS).alternative) }
        assertNull(flow.observeEnergies(e(.001)).alternative)
    }
    @Test fun stopResetClearsBothHypothesesAndContinuity() {
        val h=Rank15BoundaryOnsetFlow();init(h)
        assertNotNull(h.observeEnergies(e(.012),Rank15BoundaryOnsetFlow.Boundary.AMBIGUOUS).alternative)
        h.stop();assertThrows(IllegalStateException::class.java){h.observeEnergies(e(.012))}
        h.reset();val first=h.observeEnergies(e(.012));assertEquals(0,first.primary.onset)
        assertNull(first.alternative);assertNull(first.continuity);assertEquals(FallingConsensus.Cue.NONE,first.boundaryCue)
    }
    @Test fun resetClearsPendingFallingState() {
        val h=Rank15BoundaryOnsetFlow()
        fun bands(a:Double,b:Double)=doubleArrayOf(1.0,.001,a,b,.001,.001,.001,1.0)
        repeat(5){h.observeEnergies(bands(.001,.001))};h.observeEnergies(bands(1.0,.8));h.observeEnergies(bands(.7,.5))
        assertEquals(FallingConsensus.Cue.DECLINE_PENDING,h.observeEnergies(bands(.45,.3)).boundaryCue)
        h.stop();h.reset();val frame=h.observeEnergies(bands(.85,.6))
        assertEquals(FallingConsensus.Cue.NONE,frame.boundaryCue);assertNull(frame.alternative)
    }
    @Test fun credibleExternalBoundarySupersedesPendingAcousticHypothesis() {
        val h=Rank15BoundaryOnsetFlow()
        fun bands(a:Double,b:Double)=doubleArrayOf(1.0,.001,a,b,.001,.001,.001,1.0)
        repeat(5){h.observeEnergies(bands(.001,.001))};h.observeEnergies(bands(1.0,.8));h.observeEnergies(bands(.7,.5))
        assertEquals(FallingConsensus.Cue.DECLINE_PENDING,h.observeEnergies(bands(.45,.3)).boundaryCue)
        h.observeEnergies(bands(.25,.15),Rank15BoundaryOnsetFlow.Boundary.CREDIBLE)
        val frame=h.observeEnergies(bands(.85,.6));assertNull(frame.alternative)
        assertEquals(FallingConsensus.Cue.NONE,frame.boundaryCue);assertTrue(frame.primary.strength(2)>0)
    }
    @Test fun labeledSyntheticPcmBoundaryKeepsNewWeakBurst() {
        val pcm=ShortArray(12000){ i ->
            fun pulse(start:Int,end:Int,amp:Double):Double {
                if(i !in start until end)return 0.0
                return amp*minOf(1.0,(i-start)/80.0,(end-i)/80.0)*sin(2*PI*1510*i/16000)
            }
            (9000*sin(2*PI*500*i/16000)+pulse(4800,5280,420.0)+pulse(5760,6240,150.0)).roundToInt().toShort()
        }
        val original=pcm.copyOf();val a=Rank15BoundaryOnsetFlow();val b=Rank15BoundaryOnsetFlow()
        var no=0;var yes=0
        for(off in 0..pcm.size-512 step 160) {
            val x=a.observe(pcm,off)
            val y=b.observe(pcm,off,if(off==5280)Rank15BoundaryOnsetFlow.Boundary.CREDIBLE else Rank15BoundaryOnsetFlow.Boundary.NONE)
            assertEquals(x.primary.rank15,y.primary.rank15)
            if(off in 5280..6240){no=maxOf(no,x.primary.strength(2));yes=maxOf(yes,y.primary.strength(2))}
        }
        println("PCM synthetic labeled boundary: no=$no credible=$yes")
        assertEquals(2,no);assertEquals(7,yes);assertArrayEquals(original,pcm)
    }
}

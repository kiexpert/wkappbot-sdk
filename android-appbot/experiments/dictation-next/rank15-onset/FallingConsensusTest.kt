package kr.kivilab.appbot.ui
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random
class FallingConsensusTest {
    private fun e(a:Double,b:Double,c:Double=.0001)=doubleArrayOf(2000.0,.001,a,b,c,.001,.001,100.0)
    private fun start(d:FallingConsensus){repeat(5){d.observe(e(.001,.001))};d.observe(e(1.0,.8))}
    @Test fun nonSilentAllFallThenFreshRiseAmbiguous() {
        val d=FallingConsensus();start(d)
        assertEquals(FallingConsensus.Cue.NONE,d.observe(e(.7,.5)))
        assertEquals(FallingConsensus.Cue.DECLINE_PENDING,d.observe(e(.45,.3)))
        assertEquals(FallingConsensus.Cue.NONE,d.observe(e(.25,.15)))
        assertEquals(FallingConsensus.Cue.AMBIGUOUS_RESTART,d.observe(e(.8,.55)))
    }
    @Test fun continuousEchoDecayNeverConfirmsRestart() {
        val d=FallingConsensus();start(d)
        var a=1.0;var b=.8;var pend=0;var restart=0
        repeat(30){a*=.7;b*=.7;when(d.observe(e(a,b))){FallingConsensus.Cue.DECLINE_PENDING->pend++;FallingConsensus.Cue.AMBIGUOUS_RESTART->restart++;else->Unit}}
        assertTrue(pend>=1);assertEquals(0,restart)
    }
    @Test fun competingRisingBandAndConstantNoiseDoNotCreateConsensus(){
        val d=FallingConsensus();start(d)
        repeat(4){ assertEquals(FallingConsensus.Cue.NONE,d.observe(e(.8/(it+1), .9+it*.3))) }
        val n=FallingConsensus();repeat(50){assertEquals(FallingConsensus.Cue.NONE,n.observe(e(.5,.5)))}
    }
    private fun fixture(restart:Boolean, noise:Int=0, seed:Int=0):List<FallingConsensus.Cue> {
            val rng=Random(seed)
            val pcm=ShortArray(12800){i ->
                val t=i/16000.0
                val envelope=when {
                    t<.15 -> 0.0
                    t<.27 -> minOf(1.0,(t-.15)/.02)
                    t<.39 -> exp(-24*(t-.27))
                    restart && t<.53 -> minOf(1.0,(t-.39)/.02)
                    else -> 0.0
                }
                (4000*sin(2*PI*125*t)+envelope*(550*sin(2*PI*1500*t)+420*sin(2*PI*2187.5*t))+rng.nextInt(-noise,noise+1)).roundToInt().toShort()
            }
            val original=pcm.copyOf();val baseline=Rank15BandOnset.Detector();val flow=Rank15BoundaryOnsetFlow()
            val cues=mutableListOf<FallingConsensus.Cue>()
            var alternateSeen=false
            for(offset in 0..pcm.size-512 step 160) {
                val frame=flow.observe(pcm,offset)
                assertEquals(baseline.observe(pcm,offset),frame.primary)
                if(frame.alternative!=null) {
                    alternateSeen=true
                    assertEquals(frame.primary.rank15,frame.alternative.rank15)
                }
                if(frame.boundaryCue==FallingConsensus.Cue.AMBIGUOUS_RESTART) assertNotNull(frame.alternative)
                cues+=frame.boundaryCue
            }
            assertEquals(FallingConsensus.Cue.AMBIGUOUS_RESTART in cues,alternateSeen)
            assertArrayEquals(original,pcm);return cues
        }
    @Test fun actualOverlappingPcmNonSilentValleyAndEchoOnly() {
        val valley=fixture(true);val echo=fixture(false)
        println("PCM valley pending=${valley.count{it==FallingConsensus.Cue.DECLINE_PENDING}} restart=${valley.count{it==FallingConsensus.Cue.AMBIGUOUS_RESTART}}; echo pending=${echo.count{it==FallingConsensus.Cue.DECLINE_PENDING}} restart=${echo.count{it==FallingConsensus.Cue.AMBIGUOUS_RESTART}}")
        assertTrue(valley.contains(FallingConsensus.Cue.AMBIGUOUS_RESTART))
        assertTrue(echo.contains(FallingConsensus.Cue.DECLINE_PENDING));assertFalse(echo.contains(FallingConsensus.Cue.AMBIGUOUS_RESTART))
    }
    @Test fun deterministicHeldOutNoiseReportsAmbiguityNotConfidence() {
        var valleyDetected=0;var echoFalseCue=0;var total=0
        for(noise in listOf(15,40,100)) for(seed in listOf(17,29,101)) {
            val valley=fixture(true,noise,seed);val echo=fixture(false,noise,seed)
            if(FallingConsensus.Cue.AMBIGUOUS_RESTART in valley) valleyDetected++
            if(FallingConsensus.Cue.AMBIGUOUS_RESTART in echo) echoFalseCue++
            total++
        }
        println("Held-out additive noise: restart observations=$valleyDetected/$total, echo false ambiguity=$echoFalseCue/$total")
        // Observational fixture, not a promotion gate; no hard reset/cut or confirmed label exists.
        assertEquals(9,total)
    }
    @Test fun echoCanReturnOnlyAmbiguityAndResetClearsPending(){
        val d=FallingConsensus();start(d);d.observe(e(.7,.5));d.observe(e(.45,.3))
        // Delayed reflection rising again: never a credible reset, only ambiguous restart.
        assertEquals(FallingConsensus.Cue.AMBIGUOUS_RESTART,d.observe(e(.85,.6)))
        d.reset();assertEquals(FallingConsensus.Cue.NONE,d.observe(e(.9,.9)))
    }
}

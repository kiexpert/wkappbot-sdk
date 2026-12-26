package kr.kivilab.appbot.ui

import kotlin.math.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class Rank15BandOnsetTest {
    private fun e(vararg values: Pair<Int,Double>) = DoubleArray(8).also { a -> values.forEach { (b,x) -> a[b]=x } }
    @Test fun independentQuietBandAndEchoAdvisory() {
        val d=Rank15BandOnset.Detector()
        repeat(10) { d.observeEnergies(e(0 to 2000.0, 2 to .001, 3 to .001)) }
        val first=d.observeEnergies(e(0 to 2000.0, 2 to .05, 3 to .001))
        assertTrue(first.strength(2)>=8); assertEquals(0, first.strength(0))
        repeat(4) { d.observeEnergies(e(0 to 2000.0, 2 to .001, 3 to .001)) }
        val echo=d.observeEnergies(e(0 to 2000.0, 2 to .012, 3 to .03))
        assertTrue(echo.strength(2)<first.strength(2)); assertTrue(echo.strength(3)>=8)
        repeat(16) { d.observeEnergies(e(0 to 2000.0, 2 to .001, 3 to .001)) }
        val later=d.observeEnergies(e(0 to 2000.0,2 to .05,3 to .001))
        assertTrue(later.strength(2)>=8)
    }
    @Test fun onsetOnlyVersusHalfWeightFallingEdge() {
        val rise=Rank15BandOnset.Detector(0.0)
        val half=Rank15BandOnset.Detector(.5)
        for (d in listOf(rise, half)) repeat(5) { d.observeEnergies(e(2 to .001)) }
        val direct=rise.observeEnergies(e(2 to .05)).strength(2)
        assertEquals(direct,half.observeEnergies(e(2 to .05)).strength(2))
        val down=rise.observeEnergies(e(2 to .001)).strength(2)
        val halfDown=half.observeEnergies(e(2 to .001)).strength(2)
        assertEquals(0,down); assertTrue(halfDown in 1..(direct/2+1))
    }
    @Test fun weakerRealRepetitionCanAlsoBeAttenuatedRatherThanDeleted() {
        val d=Rank15BandOnset.Detector()
        repeat(8) { d.observeEnergies(e(2 to .001)) }
        val first=d.observeEnergies(e(2 to .05)).strength(2)
        repeat(4) { d.observeEnergies(e(2 to .001)) }
        // A genuine weaker repeat is indistinguishable from echo in this mono energy fixture.
        val repeat=d.observeEnergies(e(2 to .012)).strength(2)
        assertTrue(repeat in 1 until first)
        println("Genuine close same-band repetition direct=$first repeat=$repeat, not a gate")
    }
    @Test fun resetAndFirstWindowDoesNotInventOnset() {
        val d=Rank15BandOnset.Detector()
        val a=e(3 to 5.0)
        assertEquals(0,d.observeEnergies(a).onset)
        d.observeEnergies(e()); d.reset()
        assertEquals(0,d.observeEnergies(a).onset)
    }
    @Test fun fftRankParityAndPcmUnchanged() {
        val random=Random(2718)
        val pcm=ShortArray(16000){random.nextInt(-3000,3001).toShort()}
        val copy=pcm.copyOf()
        val d=Rank15BandOnset.Detector()
        val ranks=(0..pcm.size-512 step 160).map{ d.observe(pcm,it).rank15 }
        assertEquals(RetrySoundCode.sketch(pcm,pcm.size),ranks)
        assertArrayEquals(copy,pcm)
    }
    @Test fun overlappingAcousticBurstsKeepWeakBandAndDiscountEcho() {
        val pcm=ShortArray(16000) { i ->
            fun pulse(start:Int, end:Int, hz:Double, amp:Double):Double {
                if(i !in start until end) return 0.0
                val edge=minOf(1.0,(i-start)/80.0,(end-i)/80.0)
                return amp*edge*sin(2*PI*hz*i/16000)
            }
            (9000*sin(2*PI*500*i/16000) + pulse(4800,5280,1510.0,420.0) +
                pulse(5760,6240,1510.0,150.0)+pulse(5760,6240,2100.0,420.0)).roundToInt().toShort()
        }
        val d=Rank15BandOnset.Detector()
        val unweighted=Rank15BandOnset.Detector(reflectAttenuation=false)
        val half=Rank15BandOnset.Detector(.5)
        val frames=(0..pcm.size-512 step 160).map{d.observe(pcm,it)}
        val baseline=(0..pcm.size-512 step 160).map{unweighted.observe(pcm,it)}
        val halfFrames=(0..pcm.size-512 step 160).map{half.observe(pcm,it)}
        val first=frames.subList(25,34).maxOf { it.strength(2) }
        val echo=frames.subList(34,40).maxOf { it.strength(2) }
        val other=frames.subList(34,40).maxOf { it.strength(3) }
        val oldEcho=baseline.subList(34,40).maxOf { it.strength(2) }
        val halfEcho=halfFrames.subList(34,40).maxOf { it.strength(2) }
        println("PCM band strength direct=$first echo=$echo new=$other unattenuatedEcho=$oldEcho halfWeightEcho=$halfEcho")
        assertTrue(echo<oldEcho)
        assertTrue(first>=4); assertTrue(echo<first); assertTrue(other>=4)
    }
}

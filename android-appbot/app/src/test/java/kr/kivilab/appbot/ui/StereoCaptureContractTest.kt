package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class StereoCaptureContractTest {
    private fun mic(id: Int, channel: Int, direct: Boolean = true) =
        StereoCaptureContract.Mic(id, "fixture$id", listOf(StereoCaptureContract.Channel(channel, direct)))
    private val expected = StereoCaptureContract.DirectRoute(11, 12, 13, "fixture12", "fixture13")
    private fun verify(mics: List<StereoCaptureContract.Mic>, channels: Int = 2,
        pcm: Boolean = true, rate: Int = 16000, silent: Boolean = false) =
        StereoCaptureContract.verify(rate, pcm, channels, 11, silent, mics)

    @Test fun distinctDirectMappingsRequireExactFormatAndRoute() {
        val good = listOf(mic(13, 1), mic(12, 0))
        assertEquals(expected, verify(good))
        assertNull(verify(listOf(mic(12,0),mic(12,1))))
        assertNull(verify(listOf(mic(12,0),mic(13,0))))
        assertNull(verify(listOf(mic(12,0),mic(13,1,false))))
        assertNull(verify(listOf(mic(12,0),mic(13,2))))
        assertNull(verify(listOf(mic(12,0),mic(13,1).copy(description="fixture12"))))
        assertNull(verify(listOf(mic(12,0).copy(mapping=emptyList()),mic(13,1))))
        assertNull(verify(listOf(mic(12,0).copy(mapping=listOf(
            StereoCaptureContract.Channel(0,true), StereoCaptureContract.Channel(1,true))),mic(13,1))))
        assertNull(verify(good,channels=1))
        assertNull(verify(good,pcm=false))
        assertNull(verify(good,rate=48000))
        assertNull(verify(good,silent=true))
        assertNull(StereoCaptureContract.verify(16000,true,2,null,false,good))
    }

    @Test fun noTrialNeverOpensStereoAndFallbackClosesBeforeMono() {
        val calls = mutableListOf<String>()
        fun choose(trial:Boolean, route:StereoCaptureContract.DirectRoute?) =
            StereoCaptureContract.open(trial,{calls += "stereo";"s"},
                {calls += "verify";route},{calls += "close:$it"},{calls += "mono";"m"})
        assertEquals("m" to null, choose(false,expected))
        assertEquals(listOf("mono"),calls)
        calls.clear()
        assertEquals("m" to null,choose(true,null))
        assertEquals(listOf("stereo","verify","close:s","mono"),calls)
        calls.clear()
        assertEquals("s" to expected,choose(true,expected))
        assertEquals(listOf("stereo","verify"),calls)
    }

    @Test fun exactChannelZeroAndScratchWipeIncludingExtremeAntiphase() {
        val output=ShortArray(320)
        var borrowed:ShortArray?=null
        val reader=StereoCaptureContract.Reader()
        val n=reader.read(output,expected,{expected},{true}) { pcm,limit ->
            assertEquals(640,limit); borrowed=pcm
            pcm[0]=123;pcm[1]=-123;pcm[2]=-32768;pcm[3]=32767;4
        }
        assertEquals(2,n)
        assertEquals(123,output[0].toInt())
        assertEquals(-32768,output[1].toInt())
        assertTrue(borrowed!!.all { it==0.toShort() })
    }

    @Test fun routeChangeOddCountRevokeAndReadFailureNeverAdmitPcm() {
        val output=ShortArray(320){9}; val reader=StereoCaptureContract.Reader()
        var checks=0
        assertNull(reader.read(output,expected,{if(checks++==0)expected else expected.copy(channel1=14)},{true}) { pcm,_ ->
            pcm[0]=123;pcm[1]=234;2
        })
        assertTrue(output.all { it==0.toShort() })
        assertNull(reader.read(output,expected,{expected},{true}) { pcm,_ -> pcm[0]=123;3 })
        var allowed=true
        assertNull(reader.read(output,expected,{expected},{allowed}) { _,_ -> allowed=false;2 })
        assertNull(reader.read(output,expected,{expected},{true}) { _,_ -> -1 })
        assertTrue(output.all { it==0.toShort() })
        assertEquals(0,reader.read(output,expected,{expected},{true}) { _,_ -> 0 })
    }

    @Test fun oneShotChoiceOnlyChangesPendingState() {
        val trial=DictationStereoTrial()
        assertFalse(trial.take())
        trial.setPending(true); assertTrue(trial.pending())
        trial.setPending(false); assertFalse(trial.take())
        trial.setPending(true); assertTrue(trial.take()); assertFalse(trial.take())
    }

    @Test fun stereoBuffersPreserveFullFrameDurationAndMonoSizes() {
        assertEquals(listOf(640000,1280),DictationRecordBuffer.sizes(1024))
        assertEquals(listOf(1280000,2560),DictationRecordBuffer.sizes(1024,2))
    }

    @Test fun retirementWithoutMeasuredLossDoesNotInventLostAudio() {
        var time = 0L
        val monitor = DictationBacklogMonitor(320000) { time }
        monitor.sourceRetired()
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, monitor.level)
        assertEquals(0L, monitor.estimatedLostSamples)
        monitor.onRead(320)
        // First captured frame exactly accounts for the estimated elapsed audio.
        monitor.sourceRetired()
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, monitor.level)
        assertEquals(0L, monitor.estimatedLostSamples)
        time += 2_000_000_000L
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP, monitor.onRead(320))
        assertEquals(0L, monitor.estimatedLostSamples)
    }

    @Test fun capacityResetCountsOldEpochOnlyOnceAndKeepsHistoricalLoss() {
        var time=0L
        val monitor=DictationBacklogMonitor(320000){time}
        monitor.onRead(320)
        time+=25_000_000_000L
        monitor.onRead(320)
        val lost=monitor.estimatedLostSamples
        assertTrue(lost>0)
        monitor.sourceRetired()
        val retired=monitor.estimatedLostSamples
        assertTrue(retired>lost)
        monitor.updateCapacity(16000)
        time+=2_000_000_000L
        assertEquals(DictationBacklogMonitor.Level.LOST,monitor.onRead(320))
        assertEquals(DictationBacklogMonitor.Level.KEEPING_UP,monitor.currentPressureLevel)
        assertEquals(retired,monitor.estimatedLostSamples)
    }
}

package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

/** Existing capture contract, synthetic sample pairs only; never opens a microphone. */
class StereoSignalEvidenceTest {
    private val route = StereoCaptureContract.DirectRoute(11,12,13,"fixture12","fixture13")
    private val ready = StereoCaptureContract.Probe.Ready(route)
    private fun pcm(count: Int = 320, kind: String): ShortArray = ShortArray(count*2) { k ->
        val i=k/2; val left=if(i%2==0) 1500 else -1500
        when(kind) {
            "quiet" -> 0
            "constant" -> 900
            "duplicate" -> left
            "gain" -> if(k%2==0)left else left/2
            "inverse" -> if(k%2==0)left else -left
            "left-only" -> if(k%2==0)left else 0
            "different" -> if(k%2==0)left else if(i%3==0)1300 else -800
            else -> error("fixture")
        }.toShort()
    }
    @Test fun silenceConstantSingleChannelAndCorrelatedWavesStayUnknown() {
        for(kind in listOf("quiet","constant","gain","inverse","left-only")) {
            val e=StereoCaptureContract.ChannelEvidence()
            repeat(30){ val p=pcm(kind=kind); e.observe(p,p.size) }
            assertEquals(kind, StereoCaptureContract.ChannelEvidence.State.UNKNOWN,e.state)
        }
    }
    @Test fun distinctSignalEvidenceNeedsThreeWindowsAndFragmentsAccumulate() {
        val e=StereoCaptureContract.ChannelEvidence();val p=pcm(kind="different")
        repeat(2){e.observe(p,p.size)}
        assertEquals(StereoCaptureContract.ChannelEvidence.State.UNKNOWN,e.state)
        e.observe(p.copyOfRange(0,200),200)
        assertEquals(StereoCaptureContract.ChannelEvidence.State.UNKNOWN,e.state)
        e.observe(p.copyOfRange(200,p.size),p.size-200)
        assertEquals(StereoCaptureContract.ChannelEvidence.State.DISTINCT,e.state)
        repeat(20){e.observe(pcm(kind="quiet"),640)}
        assertEquals(StereoCaptureContract.ChannelEvidence.State.DISTINCT,e.state)
        e.reset(); assertEquals(StereoCaptureContract.ChannelEvidence.State.UNKNOWN,e.state)
    }
    @Test fun duplicateNeedsFiveActiveConsecutiveWindowsAndRejectsEvenAfterDistinct() {
        val e=StereoCaptureContract.ChannelEvidence();val d=pcm(kind="duplicate")
        repeat(3){e.observe(pcm(kind="different"),640)}
        repeat(4){e.observe(d,d.size)}
        assertEquals(StereoCaptureContract.ChannelEvidence.State.DISTINCT,e.state)
        e.observe(pcm(kind="quiet"),640)
        repeat(4){e.observe(d,d.size)}
        assertEquals(StereoCaptureContract.ChannelEvidence.State.DISTINCT,e.state)
        e.observe(d,d.size)
        assertEquals(StereoCaptureContract.ChannelEvidence.State.DUPLICATE,e.state)
    }
    @Test fun readerNeverAdmitsDuplicateTerminalFrameAndWipesAllScratch() {
        val r=StereoCaptureContract.Reader(); val out=ShortArray(320){9}; var borrowed:ShortArray?=null
        fun read()=r.readWithProbe(out,route,{ready},{true}){a,_ ->
            borrowed=a; pcm(kind="duplicate").copyInto(a);640
        }
        repeat(4){ assertEquals(320,read());assertTrue(borrowed!!.all{it==0.toShort()}) }
        assertNull(read());assertEquals(StereoCaptureContract.Failure.DUPLICATE_CHANNELS,r.lastFailure)
        assertTrue(out.all{it==0.toShort()});assertTrue(borrowed!!.all{it==0.toShort()})
        r.reset();assertEquals(StereoCaptureContract.ChannelEvidence.State.UNKNOWN,r.signalState)
    }
    @Test fun readFailuresKeepExactMetadataOrCountReasonAndNoSamples() {
        val r=StereoCaptureContract.Reader();val out=ShortArray(320){9}
        val bad=StereoCaptureContract.Failure.ROUTED_DEVICE_NULL
        assertNull(r.readWithProbe(out,route,{StereoCaptureContract.Probe.Rejected(bad)},{true}){_,_->error("read not allowed")})
        assertEquals(bad,r.lastFailure)
        var probes=0
        assertNull(r.readWithProbe(out,route,{if(probes++==0)ready else StereoCaptureContract.Probe.Rejected(bad)},{true}){a,_->a[0]=123;2})
        assertEquals(bad,r.lastFailure);assertTrue(out.all{it==0.toShort()})
        assertNull(r.readWithProbe(out,route,{ready},{true}){_,_->-6})
        assertEquals(StereoCaptureContract.Failure.READ_ERROR,r.lastFailure);assertEquals(-6,r.lastReadError)
        assertNull(r.readWithProbe(out,route,{ready},{true}){_,_->3})
        assertEquals(StereoCaptureContract.Failure.READ_COUNT,r.lastFailure);assertNull(r.lastReadError)
        assertNull(r.readWithProbe(out,route,{ready},{false}){_,_->error("after revoke")})
        assertEquals(StereoCaptureContract.Failure.REVOKED,r.lastFailure)
    }
    @Test fun categoryLabelsDoNotClaimStereoRecognitionOrSilentFallback() {
        for(mode in DictationStereoTrial.Mode.entries)assertTrue(mode.displayKorean().isNotBlank())
        assertTrue(DictationStereoTrial.Mode.VERIFIED_STEREO.displayKorean().contains("인식은 채널 0"))
        assertTrue(DictationStereoTrial.Mode.CHECKING_CHANNELS.displayKorean().contains("확인 중"))
        for(failure in listOf(StereoCaptureContract.Failure.OPEN_MIN_BUFFER, StereoCaptureContract.Failure.OPEN_MIN_BUFFER_BAD_VALUE,
            StereoCaptureContract.Failure.OPEN_BUILD,StereoCaptureContract.Failure.OPEN_START,StereoCaptureContract.Failure.READ_ERROR,
            StereoCaptureContract.Failure.READ_COUNT,StereoCaptureContract.Failure.DUPLICATE_CHANNELS)) {
            assertTrue(DictationStereoTrial.fallbackFor(failure).displayKorean().contains("모노 복귀"))
            assertFalse(failure.startupUnavailable)
        }
        assertTrue(DictationStereoTrial.Mode.MONO_OPEN_FAILED.displayKorean().contains("입력 종료"))
    }
}

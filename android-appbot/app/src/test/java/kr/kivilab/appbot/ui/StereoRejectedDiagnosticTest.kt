package kr.kivilab.appbot.ui
import org.junit.Assert.*
import org.junit.Test

class StereoRejectedDiagnosticTest {
    private val fmt = StereoCaptureContract.FormatKind.PCM16_STEREO_16K
    private val value = StereoCaptureContract.StartupDiagnostic(StereoCaptureContract.RawSourceSupport.UNSUPPORTED,
        fmt,fmt,fmt,StereoCaptureContract.MappingKind.NON_INDEPENDENT)
    private data class Config(val session:Int,val silenced:Boolean)
    @Test fun stableOwnConfigOnlyAndNoAdmission() {
        var c:Config?=Config(7,true);var id=7;var recording=true;var allowed=true
        var route:StereoCaptureContract.DeviceProbe=StereoCaptureContract.DeviceProbe.Rejected(StereoCaptureContract.Failure.SILENCED)
        var reads=0
        var probe:StereoCaptureContract.Probe=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.SILENCED)
        fun run(change:()->Unit={})=StereoRejectedDiagnostic.inspect({allowed},{c},{id},{it.session},{recording},{route},StereoCaptureContract.Failure.SILENCED,{probe}) {
            reads++;change();value
        }
        assertEquals(value,run())
        assertNull(run { c=Config(7,false) })
        c=Config(7,true)
        assertNull(run { id=8 });id=7
        assertNull(run { recording=false });recording=true
        assertNull(run { route=StereoCaptureContract.DeviceProbe.Ready(3) })
        route=StereoCaptureContract.DeviceProbe.Rejected(StereoCaptureContract.Failure.SILENCED)
        assertNull(run { probe=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.MAPPING) })
        val beforeChanged=reads
        assertNull(run());assertEquals(beforeChanged,reads)
        probe=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.SILENCED)
        val validRoute=StereoCaptureContract.DirectRoute(7,1,2,"a","b")
        assertNull(run { probe=StereoCaptureContract.Probe.Ready(validRoute) })
        val beforeResolved=reads
        assertNull(run());assertEquals(beforeResolved,reads)
        probe=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.SILENCED)
        assertNull(run { allowed=false });val before=reads
        assertNull(run());assertEquals(before,reads)
        allowed=true;c=Config(99,true)
        assertNull(run());assertEquals(before,reads)
        c=null
        assertNull(run());assertEquals(before,reads)
    }
    @Test fun mappingShapeDistinguishesOneMicTwoChannelsFromTwoDirectMics() {
        fun c(i:Int,d:Boolean)=StereoCaptureContract.Channel(i,d)
        val a=listOf(StereoCaptureContract.Mic(10,"secret only in fixture",listOf(c(0,true),c(1,true))))
        val one=checkNotNull(StereoRejectedDiagnostic.shape(a))
        assertEquals(1,one.microphones);assertEquals(1,one.direct0);assertEquals(1,one.direct1)
        assertEquals(StereoCaptureContract.MappingKind.NON_INDEPENDENT,StereoCaptureContract.mappingKind(a))
        val b=listOf(StereoCaptureContract.Mic(10,"x",listOf(c(0,true))),
            StereoCaptureContract.Mic(11,"y",listOf(c(1,true))))
        val two=checkNotNull(StereoRejectedDiagnostic.shape(b))
        assertEquals(2,two.microphones);assertEquals(2,two.distinctIds)
        assertEquals(StereoCaptureContract.MappingKind.INDEPENDENT_DIRECT,StereoCaptureContract.mappingKind(b))
        assertNull(StereoRejectedDiagnostic.shape(List(33){a.single()}))
        assertFalse(one.toString().contains("secret"))
    }
}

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

    @Test fun routeNullDiagnosticsAreCategoricalAndNeverAuthorizeStereo() {
        val format = StereoCaptureContract.Format(16000,true,2)
        val mics = listOf(mic(12,0),mic(13,1))
        val snapshot = StereoCaptureContract.diagnoseRouteNull({true},{"same"},{true},
            {"true"}, {format},{format},{format.copy(rate=48000)},{mics})!!
        assertEquals(StereoCaptureContract.RawSourceSupport.SUPPORTED,snapshot.rawSource)
        assertEquals(StereoCaptureContract.FormatKind.PCM16_STEREO_16K,snapshot.record)
        assertEquals(StereoCaptureContract.FormatKind.PCM16_STEREO_48K,snapshot.device)
        assertEquals(StereoCaptureContract.MappingKind.INDEPENDENT_DIRECT,snapshot.mapping)
        assertFalse(snapshot.toString().contains("fixture"))
        assertNull(StereoCaptureContract.verify(16000,true,2,null,false,mics))
    }

    @Test fun diagnosticDiscardsChangedRouteConfigOrAuthorization() {
        val f = StereoCaptureContract.Format(16000,true,2)
        var config = "same"; var allowed = true; var nullRoute = true
        fun diagnostic(change: () -> Unit) = StereoCaptureContract.diagnoseRouteNull(
            {allowed}, {config}, {nullRoute}, {"false"}, {f},{f},{f},
            {change(); listOf(mic(12,0),mic(13,1))})
        assertNull(diagnostic { config = "changed" })
        assertNull(diagnostic { nullRoute = false })
        nullRoute = true
        assertNull(diagnostic { allowed = false })
        assertNull(StereoCaptureContract.diagnoseRouteNull<String>({false}, {error("configuration read")},
            {error("route read")}, {error("property read")},{f},{f},{f},{error("mic read")}))
    }

    @Test fun unknownAndUnsupportedPropertyAndUnavailableMicMapStayCategorical() {
        val f = StereoCaptureContract.Format(16000,true,2)
        val result = StereoCaptureContract.diagnoseRouteNull({true},{1},{true},
            {throw SecurityException("private")},{f},{f},{f.copy(channels=1)},
            {throw java.io.IOException("private")})!!
        assertEquals(StereoCaptureContract.RawSourceSupport.UNKNOWN,result.rawSource)
        assertEquals(StereoCaptureContract.FormatKind.OTHER,result.device)
        assertEquals(StereoCaptureContract.MappingKind.UNAVAILABLE,result.mapping)
        assertEquals(StereoCaptureContract.RawSourceSupport.UNSUPPORTED,StereoCaptureContract.rawSupport("false"))
        assertEquals(StereoCaptureContract.RawSourceSupport.UNKNOWN,StereoCaptureContract.rawSupport("not_a_boolean"))
        assertEquals(StereoCaptureContract.MappingKind.EMPTY,StereoCaptureContract.mappingKind(emptyList()))
        assertEquals(StereoCaptureContract.MappingKind.NON_INDEPENDENT,StereoCaptureContract.mappingKind(listOf(mic(12,0),mic(13,0))))
    }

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

    @Test fun deviceStereo48kCanResampleButClientFormatAndMapStayStrict() {
        val client = StereoCaptureContract.Format(16000, true, 2)
        val hardware = StereoCaptureContract.Format(48000, true, 2)
        assertTrue(StereoCaptureContract.validFormats(client, client, client))
        assertTrue(StereoCaptureContract.validFormats(client, client, hardware))
        assertFalse(StereoCaptureContract.validFormats(hardware, client, hardware))
        assertFalse(StereoCaptureContract.validFormats(client, hardware, hardware))
        assertFalse(StereoCaptureContract.validFormats(client, client.copy(pcm16=false), hardware))
        assertFalse(StereoCaptureContract.validFormats(client, client, hardware.copy(channels=1)))
        assertFalse(StereoCaptureContract.validFormats(client, client, hardware.copy(pcm16=false)))
        assertFalse(StereoCaptureContract.validFormats(client, client, hardware.copy(rate=44100)))
        val good = listOf(mic(12,0),mic(13,1))
        assertEquals(expected.copy(deviceRate=48000),
            StereoCaptureContract.verify(16000,true,2,11,false,good,48000))
        assertNull(StereoCaptureContract.verify(16000,true,2,11,false,good,44100))
        assertNull(StereoCaptureContract.verify(16000,true,2,11,false,listOf(mic(12,0),mic(13,0)),48000))
        val out=ShortArray(320){9}; var checks=0
        assertNull(StereoCaptureContract.Reader().read(out,expected,
            {if(checks++==0)expected else expected.copy(deviceRate=48000)},{true}) { a,_ -> a[0]=9;2 })
        assertTrue(out.all{it==0.toShort()})
    }

    @Test fun startupWaitsOnlyForMissingMetadataAndUsesSameRecorder() {
        val unavailable=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.UNAVAILABLE)
        val calls=mutableListOf<String>()
        var probes=0
        val selected=StereoCaptureContract.open({calls+="stereo";"recorder"},
            { recorder ->
                check(recorder=="recorder")
                val outcome=StereoCaptureContract.awaitStartup({true},{
                    calls+="probe:$recorder"; if(++probes < 3) unavailable else StereoCaptureContract.Probe.Ready(expected)
                },{calls+="pause"})
                (outcome as? StereoCaptureContract.Probe.Ready)?.route
            },{calls+="close:$it"},{calls+="mono";"mono"})
        assertEquals("recorder" to expected, selected)
        assertEquals(listOf("stereo","probe:recorder","pause","probe:recorder","pause","probe:recorder"),calls)
    }

    @Test fun startupUnavailableMaxFiveThenCloseBeforeMonoAndInvalidNeverWaits() {
        val calls=mutableListOf<String>()
        val unavailable=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.UNAVAILABLE)
        val selected=StereoCaptureContract.open({calls+="stereo";"s"},
            { StereoCaptureContract.awaitStartup({true},{calls+="probe";unavailable},{calls+="pause"})
                .let{(it as? StereoCaptureContract.Probe.Ready)?.route} },
            {calls+="close:$it"},{calls+="mono";"m"})
        assertEquals("m" to null,selected)
        assertEquals(5,calls.count{it=="probe"});assertEquals(4,calls.count{it=="pause"})
        assertEquals(listOf("close:s","mono"),calls.takeLast(2))
        for(reason in listOf(StereoCaptureContract.Failure.FORMAT,StereoCaptureContract.Failure.MAPPING,
            StereoCaptureContract.Failure.SILENCED)) {
            val rejected=StereoCaptureContract.Probe.Rejected(reason)
            assertEquals(rejected,StereoCaptureContract.awaitStartup({true},{rejected},{error("must not wait")}))
        }
    }

    @Test fun revokeDuringWaitClosesRecorderWithoutMonoOrFurtherProbe() {
        val calls=mutableListOf<String>();var allowed=true
        val denied=StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.UNAVAILABLE)
        assertNull(StereoCaptureContract.open({calls+="stereo";"s"},
            { val result=StereoCaptureContract.awaitStartup({allowed},{calls+="probe";denied},{calls+="pause";allowed=false})
                assertEquals(StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.REVOKED),result)
                null },
            {calls+="close:$it"},{calls+="mono";"m"},{allowed}))
        assertEquals(listOf("stereo","probe","pause","close:s"),calls)
    }

    @Test fun interruptedStartupClosesRecorderAndNeverStartsMono() {
        val calls=mutableListOf<String>()
        try {
            StereoCaptureContract.open({calls+="stereo";"s"},
                { StereoCaptureContract.awaitStartup({true},{StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.UNAVAILABLE)},
                    {throw InterruptedException("fixture")}); null },
                {calls+="close:$it"},{calls+="mono";"m"})
            fail("Interrupted startup must propagate")
        } catch (_: InterruptedException) {}
        assertEquals(listOf("stereo","close:s"),calls)
    }

    @Test fun eachAuthorizedStartNegotiatesAndInvalidStereoClosesBeforeMono() {
        val calls = mutableListOf<String>()
        fun choose(route:StereoCaptureContract.DirectRoute?) =
            StereoCaptureContract.open({calls += "stereo";"s"},
                {calls += "verify";route},{calls += "close:$it"},{calls += "mono";"m"})
        // No one-shot setting or history: fresh authorized sessions repeat negotiation.
        assertEquals("m" to null,choose(null))
        assertEquals(listOf("stereo","verify","close:s","mono"),calls)
        calls.clear()
        assertEquals("s" to expected,choose(expected))
        assertEquals(listOf("stereo","verify"),calls)
        calls.clear()
        assertEquals("m" to null,StereoCaptureContract.open<String>(
            {calls+="stereo-unavailable";null},{error("no recorder")},{error("no recorder")},
            {calls+="mono";"m"}))
        assertEquals(listOf("stereo-unavailable","mono"),calls)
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

    @Test fun metadataFailuresAreExactFixedReasonsWithoutInventingRoute() {
        val good = StereoCaptureContract.Format(16000, true, 2)
        val goodMics = listOf(mic(12,0),mic(13,1))
        fun inspect(config:()->Unit?={Unit}, routed:()->Int?={11},
            muted:(Unit)->Boolean={false}, record:()->StereoCaptureContract.Format={good},
            microphones:()->List<StereoCaptureContract.Mic> = {goodMics}) =
            StereoCaptureContract.inspectMetadata(config,{
                routed()?.let { StereoCaptureContract.DeviceProbe.Ready(it) }
                    ?: StereoCaptureContract.DeviceProbe.Rejected(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
            },muted,record,{good},{good},microphones)
        fun fail(reason:StereoCaptureContract.Failure)=StereoCaptureContract.Probe.Rejected(reason)
        assertEquals(fail(StereoCaptureContract.Failure.CONFIGURATION_NULL),
            inspect(config={null},routed={error("must not access next getter")}))
        assertEquals(fail(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL),
            inspect(routed={null},muted={error("must not access next getter")}))
        assertEquals(fail(StereoCaptureContract.Failure.MICROPHONES_EMPTY),inspect(microphones={emptyList()}))
        assertEquals(fail(StereoCaptureContract.Failure.METADATA_IO),
            inspect(microphones={throw java.io.IOException("fixture private details")}))
        assertEquals(fail(StereoCaptureContract.Failure.METADATA_RUNTIME),
            inspect(config={throw IllegalStateException("fixture private details")}))
        assertEquals(fail(StereoCaptureContract.Failure.SILENCED),
            inspect(muted={true},record={error("must not access format")}))
        assertEquals(fail(StereoCaptureContract.Failure.FORMAT),
            inspect(record={good.copy(channels=1)},microphones={error("must not access maps")}))
        assertEquals(fail(StereoCaptureContract.Failure.MAPPING),
            inspect(microphones={listOf(mic(12,0),mic(13,0))}))
        assertEquals(StereoCaptureContract.Probe.Ready(expected),inspect())
    }

    private data class Recording(val session: Int = 7, val patch: Int = 3, val muted: Boolean = false)
    private val config=Recording()
    private val input=StereoCaptureContract.InputDevice(11,true)
    private fun deviceProbe(config:Recording=this.config, session:()->Int={7}, active:()->Boolean={true},
        routed:()->StereoCaptureContract.InputDevice?={null},
        configured:(Recording)->StereoCaptureContract.InputDevice?={input},
        current:()->Recording?={config.copy()}):StereoCaptureContract.DeviceProbe =
        StereoCaptureContract.corroborateDevice(config,session,active,{it.session},{it.muted},routed,configured,current)
    private fun routeFailure(reason:StereoCaptureContract.Failure)=StereoCaptureContract.DeviceProbe.Rejected(reason)

    @Test fun currentSameRecorderPatchIsValidOnlyAsAlternativeToAbsentPrimary() {
        assertEquals(StereoCaptureContract.DeviceProbe.Ready(11),
            deviceProbe(routed={input},configured={error("no patch query on primary")},current={error("no extra config query")}))
        assertEquals(StereoCaptureContract.DeviceProbe.Ready(11),deviceProbe())
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL),deviceProbe(configured={null}))
        var queries=0
        assertEquals(StereoCaptureContract.DeviceProbe.Ready(11),deviceProbe(routed={if(queries++==0)null else input}))
        assertEquals(2,queries)
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID),
            deviceProbe(configured={input.copy(isInput=false)}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID),
            deviceProbe(configured={input.copy(id=0)}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID),
            deviceProbe(routed={input.copy(isInput=false)},configured={error("invalid primary is not absence")}))
    }

    @Test fun absentStaleMismatchedMutedAndConflictingRouteCannotPass() {
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH),
            deviceProbe(config=config.copy(session=8),configured={error("no patch for other session")}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH),
            deviceProbe(session={0}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED),
            deviceProbe(active={false},configured={error("not recording")}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.SILENCED),
            deviceProbe(config=config.copy(muted=true),configured={error("silenced input")}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED),
            deviceProbe(current={null}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED),
            deviceProbe(current={config.copy(patch=4)}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH),
            deviceProbe(current={config.copy(session=8)}))
        assertEquals(routeFailure(StereoCaptureContract.Failure.SILENCED),
            deviceProbe(current={config.copy(muted=true)}))
        var reads=0
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH),
            deviceProbe(session={if(reads++==0)7 else 8}))
        reads=0
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED),
            deviceProbe(active={reads++==0}))
        reads=0
        assertEquals(routeFailure(StereoCaptureContract.Failure.ROUTE_DEVICE_CONFLICT),
            deviceProbe(routed={if(reads++==0)null else input.copy(id=12)}))
    }

    @Test fun routeAlternateStillRequiresStrictDirectMappingsBeforeAndAfterRead() {
        val format=StereoCaptureContract.Format(16000,true,2)
        fun verify(current:()->Recording?, mics:List<StereoCaptureContract.Mic>):
            StereoCaptureContract.Probe = StereoCaptureContract.inspectMetadata(
                {config},{deviceProbe(current=current)},{false},{format},{format},{format},{mics})
        val goodMics=listOf(mic(12,0),mic(13,1))
        assertEquals(StereoCaptureContract.Probe.Ready(expected),verify({config},goodMics))
        assertEquals(StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.MAPPING),
            verify({config},listOf(mic(12,0),mic(13,0))))
        assertEquals(StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.MAPPING),
            verify({config},listOf(StereoCaptureContract.Mic(12,"fixture12",listOf(
                StereoCaptureContract.Channel(0,true),StereoCaptureContract.Channel(1,true))))))
        val output=ShortArray(320){9};var checks=0
        fun route()=(verify({if(checks++==0)config else config.copy(patch=4)},goodMics) as? StereoCaptureContract.Probe.Ready)?.route
        assertNull(StereoCaptureContract.Reader().read(output,expected,::route,{true}) { a, _ -> a[0]=123;2 })
        assertTrue(output.all{it==0.toShort()})
    }

    @Test fun contradictoryRouteFailuresAreFixedAndNotRetried() {
        val pairs=mapOf(
            StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH to DictationStereoTrial.Mode.FALLBACK_ROUTE_SESSION_MISMATCH,
            StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED to DictationStereoTrial.Mode.FALLBACK_ROUTE_CONFIGURATION_CHANGED,
            StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID to DictationStereoTrial.Mode.FALLBACK_ROUTE_DEVICE_INVALID,
            StereoCaptureContract.Failure.ROUTE_DEVICE_CONFLICT to DictationStereoTrial.Mode.FALLBACK_ROUTE_DEVICE_CONFLICT)
        for((failure,mode) in pairs) {
            assertFalse(failure.startupUnavailable)
            assertEquals(mode,DictationStereoTrial.fallbackFor(failure))
            val rejected=StereoCaptureContract.Probe.Rejected(failure)
            assertEquals(rejected,StereoCaptureContract.awaitStartup({true},{rejected},{error("no speculative retry")}))
        }
    }

    @Test fun startupPreservesFiveProbeBudgetAndLastUnavailableReason() {
        val reasons = listOf(StereoCaptureContract.Failure.CONFIGURATION_NULL,
            StereoCaptureContract.Failure.ROUTED_DEVICE_NULL,StereoCaptureContract.Failure.MICROPHONES_EMPTY,
            StereoCaptureContract.Failure.METADATA_IO,StereoCaptureContract.Failure.METADATA_RUNTIME)
        var i=0;var pauses=0
        val result=StereoCaptureContract.awaitStartup({true},
            {StereoCaptureContract.Probe.Rejected(reasons[i++])},{pauses++})
        assertEquals(StereoCaptureContract.Probe.Rejected(reasons.last()),result)
        assertEquals(5,i);assertEquals(4,pauses)
        i=0;pauses=0
        assertEquals(StereoCaptureContract.Probe.Ready(expected),
            StereoCaptureContract.awaitStartup({true},{
                if(i++==0)StereoCaptureContract.Probe.Rejected(reasons.first()) else StereoCaptureContract.Probe.Ready(expected)
            },{pauses++}))
        assertEquals(2,i);assertEquals(1,pauses)
        i=0;pauses=0
        assertEquals(StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.FORMAT),
            StereoCaptureContract.awaitStartup({true},{
                if(i++==0)StereoCaptureContract.Probe.Rejected(reasons.first())
                else StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.FORMAT)
            },{pauses++}))
        assertEquals(2,i);assertEquals(1,pauses)
    }

    @Test fun fixedFallbackModesDistinguishEveryMetadataFailureWithoutDetail() {
        val expectedModes=mapOf(
            StereoCaptureContract.Failure.CONFIGURATION_NULL to DictationStereoTrial.Mode.FALLBACK_CONFIGURATION_NULL,
            StereoCaptureContract.Failure.ROUTED_DEVICE_NULL to DictationStereoTrial.Mode.FALLBACK_ROUTED_DEVICE_NULL,
            StereoCaptureContract.Failure.MICROPHONES_EMPTY to DictationStereoTrial.Mode.FALLBACK_MICROPHONES_EMPTY,
            StereoCaptureContract.Failure.METADATA_IO to DictationStereoTrial.Mode.FALLBACK_METADATA_IO,
            StereoCaptureContract.Failure.METADATA_RUNTIME to DictationStereoTrial.Mode.FALLBACK_METADATA_RUNTIME)
        for((failure,mode) in expectedModes) {
            assertEquals(mode,DictationStereoTrial.fallbackFor(failure))
            assertTrue(failure.startupUnavailable)
        }
        assertEquals(expectedModes.size,expectedModes.values.toSet().size)
        for(failure in listOf(StereoCaptureContract.Failure.FORMAT,StereoCaptureContract.Failure.MAPPING,
            StereoCaptureContract.Failure.SILENCED,StereoCaptureContract.Failure.REVOKED)) assertFalse(failure.startupUnavailable)
    }

    @Test fun noAuthorizationNeverOpensEitherRecorder() {
        val calls=mutableListOf<String>()
        assertNull(StereoCaptureContract.open({calls+="stereo";"s"},
            {calls+="verify";expected},{calls+="close:$it"},{calls+="mono";"m"},{false}))
        assertTrue(calls.isEmpty())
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

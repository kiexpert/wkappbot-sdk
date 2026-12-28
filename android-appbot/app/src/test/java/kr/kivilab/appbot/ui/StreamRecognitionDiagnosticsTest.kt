package kr.kivilab.appbot.ui

import org.junit.Test

class StreamRecognitionDiagnosticsTest {
@Test fun actualCurrentProducerAndCanonicalCounters() {
    val route=Any();var current:Any?=route;var time=1000L
    val d=StreamRecognitionDiagnostics({current},{time})
    val stats=DictationLiveStats().also{it.start()}
    var frames=0
    val asr=object:StreamingAsr {
        override fun feed(pcm:ShortArray,offset:Int,count:Int):List<StreamingAsr.Token> {
            time+=3000;frames++
            return if(frames==1)emptyList()else listOf(StreamingAsr.Token(0f," word"))
        }
        override fun finish():List<StreamingAsr.Token> {time+=5000;return listOf(StreamingAsr.Token(0f," word"),StreamingAsr.Token(.2f," tail"))}
        override fun reset(){}
    }
    val wrapped=CountedLiveWordStream(StreamingLiveWords(d){asr},stats)
    check(wrapped.begin())
    repeat(3){wrapped.frame(ShortArray(320),0,320,null)}
    check(wrapped.finish()!=null);wrapped.reset()
    val s=d.snapshot()!!
    check(s.beginAttempts==1L&&s.beginUnavailable==0L&&s.feedCalls==3L&&s.feedSamples==960L)
    check(s.feedTokenBearingCalls==2L&&s.feedWallUs==9L&&s.maxFeedWallUs==3L)
    check(s.finishCalls==1L&&s.finishTokenBearingCalls==1L&&s.finishWallUs==5L)
    val canonical=stats.snapshot()
    check(canonical.streamsBegun==1L&&canonical.wordUpdates==2L&&canonical.streamFailures==0L&&!canonical.streamOpen)
    println("PASS actual StreamingLiveWords+Counted canonical counters: token-bearing 2 feed/1 finish, canonical visible revisions 2; timing exact")
    // Old work after replacement/revoke not included. New route starts new aggregates.
    val late=CountedLiveWordStream(StreamingLiveWords(d){object:StreamingAsr {
        override fun feed(pcm:ShortArray,offset:Int,count:Int):List<StreamingAsr.Token>{current=Any();return emptyList()}
        override fun reset(){}
    }},stats)
    check(late.begin());late.frame(ShortArray(320),0,320,null);check(d.snapshot()==null)
    val absent=CountedLiveWordStream(StreamingLiveWords(d){null},stats)
    check(!absent.begin());d.fallbackCheck(false);d.fallbackCheck(true)
    check(d.snapshot()!!.beginUnavailable==1L&&d.snapshot()!!.feedCalls==0L)
    check(d.snapshot()!!.fallbackEligibleChecks==1L&&d.snapshot()!!.fallbackIneligibleChecks==1L)
    current=null;check(d.snapshot()==null);d.fallbackCheck(true);check(d.snapshot()==null)
    println("PASS route replacement/revocation rejects stale metrics, unavailable/fallback checks")
    // Exact existing recognizer selected-empty path: the preview fills in at the cadence deadline (#1421).
    current=Any();val emptyStats=DictationLiveStats().also{it.start()}
    val emptyD=StreamRecognitionDiagnostics({current})
    val empty=object:StreamingAsr{
        override fun feed(pcm:ShortArray,offset:Int,count:Int)=emptyList<StreamingAsr.Token>()
        override fun reset(){}
    }
    var spoken=0;var fallback=0
    val detector=object:BoundedOfflineUtterance.Detector{
        override fun speech(frame:ShortArray)=spoken++<200
        override fun reset(){spoken=0}
    }
    val recognizer=BoundedOfflineUtterance(detector,{_,_->OfflineDictationPipeline.Observation.Discard},null,
        livePreview=LiveWordPreviewCadence({_,_->fallback++;"fixture"},{true.also(emptyD::fallbackCheck)}),
        liveStream=CountedLiveWordStream(StreamingLiveWords(emptyD){empty},emptyStats))
    repeat(200){recognizer.acceptPcm16(ShortArray(320),320)}
    val e=emptyD.snapshot()!!;check(e.feedCalls==200L&&e.feedSamples==64000L&&e.feedTokenBearingCalls==0L)
    // Until the stream shows its first word the preview keeps the row filled: one gate check, at frame 140 of 200.
    check(e.fallbackEligibleChecks==1L&&e.fallbackIneligibleChecks==0L)
    check(fallback==1&&emptyStats.snapshot().streamsBegun==1L&&emptyStats.snapshot().wordUpdates==0L)
    repeat(32){recognizer.acceptPcm16(ShortArray(320),320)}
    check(emptyD.snapshot()!!.finishCalls==1L&&emptyD.snapshot()!!.finishTokenBearingCalls==0L)
    check(emptyStats.snapshot().wordUpdates==0L&&!emptyStats.snapshot().streamOpen)
    println("PASS exact current VAD stream selected/empty 200 frames=64000 samples, one fallback gate/decode, finish attempted and empty")
    val errors=CountedLiveWordStream(StreamingLiveWords(emptyD){object:StreamingAsr {
        override fun feed(pcm:ShortArray,offset:Int,count:Int):List<StreamingAsr.Token>{error("synthetic failure")}
        override fun reset(){}
    }},emptyStats)
    check(errors.begin());val before=emptyD.snapshot()!!.feedCalls;check(errors.frame(ShortArray(320),0,320,null)==null)
    check(emptyD.snapshot()!!.feedCalls==before+1&&emptyStats.snapshot().streamFailures==1L)
    println("PASS throwing feed counted once supplemental, canonical stream failure unchanged")
    // Diagnostic callbacks can fail independently before/after a successful engine result.
    // Preserve actual native calls, words, canonical count and genuine native exceptions.
    var routeId=Any()
    var routeReads=0;var clockReads=0;var throwRouteAt=-1;var throwClockAt=-1
    val safe=StreamRecognitionDiagnostics(
        currentRoute={routeReads++;if(routeReads==throwRouteAt)error("route telemetry");routeId},
        nanoTime={clockReads++;if(clockReads==throwClockAt)error("clock telemetry");clockReads*1000L})
    val safeStats=DictationLiveStats().also{it.start()}
    var safeFeeds=0;var safeFinishes=0;var engineThrows=false
    val safeStream=CountedLiveWordStream(StreamingLiveWords(safe){object:StreamingAsr{
        override fun feed(pcm:ShortArray,offset:Int,count:Int):List<StreamingAsr.Token>{
            safeFeeds++;if(engineThrows)error("native failure")
            return listOf(StreamingAsr.Token(0f," word"+safeFeeds))
        }
        override fun finish():List<StreamingAsr.Token>{
            safeFinishes++;return listOf(StreamingAsr.Token(0f," tail"))
        }
        override fun reset(){}
    }},safeStats)
    // Begin mark and feed mark route exceptions cannot abort work.
    throwRouteAt=routeReads+1
    check(safeStream.begin())
    check(safe.snapshot()==null)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    // Unknown mark failure binds the next observed route; no same-route partial metrics.
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    throwRouteAt=routeReads+1
    check(safeStream.frame(ShortArray(320),0,320,null)!=null&&safeFeeds==1)
    check(safe.snapshot()==null&&!safeStream.failed)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    // Mark clock and record clock exceptions preserve native result.
    throwClockAt=clockReads+1
    check(safeStream.frame(ShortArray(320),0,320,null)!=null&&safeFeeds==2)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    throwClockAt=clockReads+2
    check(safeStream.frame(ShortArray(320),0,320,null)!=null&&safeFeeds==3)
    check(safe.snapshot()==null&&!safeStream.failed)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    // Inner synchronized route recheck also cannot suppress successful feed.
    throwRouteAt=routeReads+3
    check(safeStream.frame(ShortArray(320),0,320,null)!=null&&safeFeeds==4)
    check(safe.snapshot()==null&&!safeStream.failed)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    // Route throws in record after native finish: still return final words.
    throwRouteAt=routeReads+2
    check(safeStream.finish()!=null&&safeFinishes==1&&!safeStream.failed)
    check(safe.snapshot()==null&&safeStats.snapshot().wordUpdates==5L)
    // A successful metric is invalidated on snapshot or fallback observation failure.
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!=null)
    throwRouteAt=routeReads+2;check(safe.snapshot()==null)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!=null)
    throwRouteAt=routeReads+1;safe.fallbackCheck(true);check(safe.snapshot()==null)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!=null)
    throwRouteAt=routeReads+2;safe.fallbackCheck(true);check(safe.snapshot()==null)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    // Failed native invocation remains failed, even when telemetry itself also fails.
    engineThrows=true;throwClockAt=clockReads+2
    check(safeStream.frame(ShortArray(320),0,320,null)==null&&safeFeeds==5&&safeStream.failed)
    check(safeStats.snapshot().streamFailures==1L&&safeStats.snapshot().wordUpdates==5L)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    // An old mark completing with a diagnostic exception cannot clear a newer route's poison.
    val oldMark=safe.mark();check(oldMark!=null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!=null)
    throwClockAt=clockReads+1;safe.fallbackCheck(true);check(safe.snapshot()==null)
    throwRouteAt=routeReads+1;safe.begin(oldMark,true)
    safe.fallbackCheck(true);check(safe.snapshot()==null)
    routeId=Any();safe.fallbackCheck(true);check(safe.snapshot()!!.fallbackEligibleChecks==1L)
    println("PASS diagnostic exceptions preserve native/canonical outcomes; same-route aggregates remain unavailable until new route")
    // Exact concurrency regression: old A feed is held, B records valid
    // metrics, A returns successful native tokens while its clock throws.
    val concurrentRoute=java.util.concurrent.atomic.AtomicReference<Any>(Any())
    val entered=java.util.concurrent.CountDownLatch(1)
    val released=java.util.concurrent.CountDownLatch(1)
    val oldThread=java.util.concurrent.atomic.AtomicReference<Thread?>()
    val failOldClock=java.util.concurrent.atomic.AtomicBoolean(false)
    val failNewClock=java.util.concurrent.atomic.AtomicBoolean(false)
    val concurrentD=StreamRecognitionDiagnostics({concurrentRoute.get()},{
        if(failOldClock.get() && Thread.currentThread()===oldThread.get() ||
            failNewClock.compareAndSet(true,false))error("clock telemetry")
        System.nanoTime()
    })
    val concurrentStats=DictationLiveStats().also{it.start()}
    val concurrentStream=CountedLiveWordStream(StreamingLiveWords(concurrentD){object:StreamingAsr{
        override fun feed(pcm:ShortArray,offset:Int,count:Int):List<StreamingAsr.Token>{
            entered.countDown();check(released.await(3,java.util.concurrent.TimeUnit.SECONDS))
            return listOf(StreamingAsr.Token(0f," old native token"))
        }
        override fun reset(){}
    }},concurrentStats)
    val successful=java.util.concurrent.atomic.AtomicBoolean(false)
    val worker=Thread {
        oldThread.set(Thread.currentThread());check(concurrentStream.begin())
        successful.set(concurrentStream.frame(ShortArray(320),0,320,null)!=null)
    }
    worker.start()
    try {
        check(entered.await(3,java.util.concurrent.TimeUnit.SECONDS))
        concurrentRoute.set(Any())
        concurrentD.fallbackCheck(true)
        check(concurrentD.snapshot()!!.fallbackEligibleChecks==1L)
        failOldClock.set(true)
    } finally { released.countDown();worker.join(3000) }
    check(!worker.isAlive&&successful.get()&&!concurrentStream.failed)
    check(concurrentD.snapshot()!!.fallbackEligibleChecks==1L)
    concurrentD.fallbackCheck(true)
    check(concurrentD.snapshot()!!.fallbackEligibleChecks==2L)
    check(concurrentStats.snapshot().wordUpdates==1L&&concurrentStats.snapshot().streamFailures==0L)
    // New route clock failure before the first record must still poison the new route.
    concurrentRoute.set(Any());failNewClock.set(true)
    concurrentD.fallbackCheck(true);check(concurrentD.snapshot()==null)
    concurrentD.fallbackCheck(true);check(concurrentD.snapshot()==null)
    concurrentRoute.set(Any());concurrentD.fallbackCheck(true)
    check(concurrentD.snapshot()!!.fallbackEligibleChecks==1L)
    // If a failed new known route is replaced before any snapshot, the
    // next distinct route is not incorrectly bound to its already known poison.
    concurrentRoute.set(Any());failNewClock.set(true);concurrentD.fallbackCheck(true)
    concurrentRoute.set(Any());concurrentD.fallbackCheck(true)
    check(concurrentD.snapshot()!!.fallbackEligibleChecks==1L)
    println("PASS blocked old A native return survives late telemetry failure; B count1 to2 preserved; new route clock failure poisons only that route")

}
}

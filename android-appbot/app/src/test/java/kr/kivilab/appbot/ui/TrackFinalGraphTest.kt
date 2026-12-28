package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class TrackFinalGraphTest {
    private class Source : LocalPcmCapture.Source {
        val frames=ConcurrentLinkedQueue<Short>()
        override val needsRestart=false
        override fun restartAfterDiscontinuity()=false
        override fun activeDeviceId():Int?=1
        override fun read(buffer:ShortArray):Int {
            val sample=frames.poll()?:return 0
            buffer.fill(sample); return buffer.size
        }
        override fun close(){}
    }
    @Test fun speakerPreviewDoesNotBecomeConfirmedTrack() {
        val speakers=LiveUtteranceSpeakers(embed={floatArrayOf(1f,0f)})
        try {
            speakers.voice(1,ShortArray(100){1},ended=false)
            val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(speakers.of(1)==null){check(System.nanoTime()<end);Thread.sleep(1)}
            assertNull(speakers.confirmedOf(1))
            speakers.voice(1,ShortArray(100){1},ended=true)
            while(speakers.confirmedOf(1)==null){check(System.nanoTime()<end);Thread.sleep(1)}
            assertEquals(1,speakers.confirmedOf(1))
        } finally {speakers.close()}
        assertNull(speakers.confirmedOf(1))
    }
    @Test fun realGraphIndependentFinalsAndChronologicalArchive() {
        val rows=mutableListOf<String>()
        val results=OfflineDictationResults({_,_,_,text,_-> rows.add(text); OfflineDictationResults.Write.INSERTED})
        val life=DictationCaptureLifecycle(results)
        val owner=checkNotNull(life.start(true,true,true,true))
        val source=Source()
        val a=CountDownLatch(1)
        val unknownA=CountDownLatch(1)
        val started=ConcurrentLinkedQueue<Int>()
        val finished=ConcurrentLinkedQueue<Int>()
        val raw=ConcurrentLinkedQueue<ShortArray>()
        val slots=AtomicInteger()
        val handed=AtomicInteger()
        // Known track IDs are fixture-owner-supplied, not acoustic classification.
        val assigned=mutableMapOf<Any,Int?>()
        val config=TrackFinalQueue.Config(2,2,{key->assigned[key]}) {
            slots.incrementAndGet()
            object : TrackFinalScheduler.Decoder<OfflineDictationPipeline.Decoded> {
                override fun decode(job:TrackFinalScheduler.Job):OfflineDictationPipeline.Decoded {
                    val v=job.pcm.first{it!=0.toShort()}.toInt()
                    raw.add(job.pcm); started.add(v)
                    if(v==100) check(a.await(8,TimeUnit.SECONDS))
                    if(v==400) check(unknownA.await(8,TimeUnit.SECONDS))
                    finished.add(v)
                    return OfflineDictationPipeline.Decoded(OfflineDictationPipeline.Observation.Endpoint(
                        "final$v",OfflineDictationResults.Evidence.CONFIRMED_REVIEW),null)
                }
                override fun cancel(){a.countDown();unknownA.countDown()}
                override fun close(){}
            }
        }
        val graph=OfflineDictationPipeline(results,life,owner,source,{true},
            BoundedOfflineUtterance(object:BoundedOfflineUtterance.Detector {
                override fun speech(frame:ShortArray)=frame[0]!=0.toShort()
                override fun reset(){}
            },{_,_->error("legacy decoder must not run in experiment")},null,deferFinals=true),
            asynchronousCapture=true,asyncFinals=true,
            onFinalWaiting={key,_,_-> assigned[key]=when(handed.incrementAndGet()){1,2->1;3->2;else->null}},
            trackFinalConfig=config)
        fun until(done:()->Boolean) {
            val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(!done()){check(System.nanoTime()<end);graph.advance();Thread.sleep(1)}
        }
        fun say(v:Int){repeat(10){source.frames.add(v.toShort())};repeat(32){source.frames.add(0)}}
        try {
            say(100);until{100 in started}
            say(200);say(300);say(400);say(500)
            until{300 in finished && 400 in started && 500 in finished}
            assertEquals(5,handed.get())
            assertFalse(200 in started)
            assertTrue(rows.isEmpty())
            unknownA.countDown();a.countDown();until{rows.size==5}
            assertEquals(listOf("final100","final200","final300","final400","final500"),rows)
            assertTrue(raw.all{p->p.all{it==0.toShort()}})
            assertEquals(4,slots.get())
        } finally {a.countDown();unknownA.countDown();graph.close()}
    }
}

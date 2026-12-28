package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Rank15AdvisoryModuleTest {
    private fun bank(): Rank15AdvisoryContract.BundledEngine {
        val asset = "dictation-candidates/rank15-public-syllables-v2.bin"
        val path = listOf("src/main/assets","app/src/main/assets","android-appbot/app/src/main/assets")
            .map{Path.of(it).resolve(asset)}.first{Files.isRegularFile(it)}
        return checkNotNull(Rank15AdvisoryContract.BundledEngine.open { Files.newInputStream(path) })
    }
    private fun waitFor(test: () -> Boolean) {
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        while(!test()){check(System.nanoTime()<until);Thread.sleep(2)}
    }
    @Test fun bundledVersionAndLegacyRelativeMetadataRawParity() {
        assertFalse(Rank15AdvisoryContract.productQualified());assertNull(Rank15AdvisoryContract.productionAlignment())
        val pcm=ShortArray(5600){ i->if(i<1600)0 else (if(i%20<10)2400 else -2400).toShort() }
        val original=pcm.copyOf()
        bank().use { engine ->
            assertEquals(Rank15AdvisoryContract.bundled,engine.descriptor)
            val legacy=checkNotNull(engine.review(pcm,pcm.size,null))
            val full=checkNotNull(engine.review(pcm,pcm.size,1600))
            assertEquals(legacy.legacy,full.legacy)
            assertEquals(full.legacy,full.relative)
            assertNull(legacy.relative)
            assertArrayEquals(original,pcm)
        }
        pcm.fill(0);original.fill(0)
    }

    @Test fun boundedWorkerReplacesPendingRejectsStaleAndWipesBorrowedOnStop() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        val reads=ConcurrentLinkedQueue<ShortArray>();val allowed=AtomicBoolean(true)
        val engine=bank()
        val worker=Rank15AdvisoryWorker(Rank15AdvisoryContract.bundled,allowed::get){
            object:Rank15AdvisoryContract.Engine{
                override val descriptor=engine.descriptor
                override fun review(pcm:ShortArray,count:Int,verifiedQuietPrefix:Int?):Rank15AdvisoryContract.Metadata?{
                    reads.add(pcm);if(calls.incrementAndGet()==1){entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                    return engine.review(pcm,count,verifiedQuietPrefix)
                }
                override fun close(){engine.close()}
            }
        }
        val pcm=ShortArray(16000){1};val span=checkNotNull(Rank15AdvisoryContract.Span.aligned(0,pcm.size,pcm.size,null))
        try{
            assertTrue(worker.offer(DeferredRecognitionQueue.Key("s",1,1),pcm,pcm.size,span))
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertTrue(worker.offer(DeferredRecognitionQueue.Key("s",2,2),pcm,pcm.size,span))
            assertTrue(worker.offer(DeferredRecognitionQueue.Key("s",3,3),pcm,pcm.size,span))
            assertEquals(32000,worker.ownedSamplesForTest())
            assertTrue(pcm.all{it==1.toShort()})
            worker.clearRoute();assertEquals(16000,worker.ownedSamplesForTest())
            assertNull(worker.poll())
            allowed.set(false);worker.close()
            assertEquals(16000,worker.ownedSamplesForTest())
            assertTrue(reads.single().all{it==1.toShort()})
            release.countDown();worker.joinForTest(5000)
            assertEquals(0,worker.ownedSamplesForTest())
            assertTrue(reads.single().all{it==0.toShort()});assertEquals(1,calls.get())
            assertNull(worker.poll())
        }finally{release.countDown();worker.close();worker.joinForTest(5000);pcm.fill(0)}
    }

    @Test fun actualPipelineFinalsContinueWhileAdvisoryBlockedOnlyExactUncertainRowReceivesMetadata() {
        val allowed=AtomicBoolean(true);val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val engine=bank();val calls=AtomicInteger()
        val worker=Rank15AdvisoryWorker(Rank15AdvisoryContract.bundled,allowed::get){
            object:Rank15AdvisoryContract.Engine{
                override val descriptor=engine.descriptor
                override fun review(pcm:ShortArray,count:Int,verifiedQuietPrefix:Int?):Rank15AdvisoryContract.Metadata?{
                    if(calls.incrementAndGet()==1){entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                    return engine.review(pcm,count,verifiedQuietPrefix)
                }
                override fun close(){engine.close()}
            }
        }
        val store=WhisperReviewStore();val capture=checkNotNull(store.beginAuthorizedDefault(allowed::get))
        val canary=DeferredReviewCanary(true,allowed::get,.55,review=capture,retainRetryPcm=false,
            rankAdvisory=worker,rankAlignment=Rank15AdvisoryContract.AlignmentProvider { _,count ->
                // Only this synthetic fixture is an explicitly pre-aligned item.
                Rank15AdvisoryContract.Span.aligned(0,count,count,null)
            })
        val frames=ConcurrentLinkedQueue<Short>()
        val source=object:LocalPcmCapture.Source {
            override fun activeDeviceId()=1
            override fun read(buffer:ShortArray):Int{
                val v=frames.poll()?:return 0;buffer.fill(v);return buffer.size
            }
            override fun close(){}
        }
        val rows=mutableListOf<String>()
        val results=OfflineDictationResults({_,_,_,text,ime->check(!ime);rows.add(text);OfflineDictationResults.Write.INSERTED})
        val life=DictationCaptureLifecycle(results);val owner=checkNotNull(life.start(true,true,true,true))
        val detector=object:BoundedOfflineUtterance.Detector{
            override fun speech(frame:ShortArray)=frame[0]!=0.toShort()
            override fun reset(){}
        }
        val probe={pcm:ShortArray,count:Int ->
            val value=(0 until count).first{pcm[it]!=0.toShort()}.let{pcm[it]}
            OfflineWhisperSession.LexicalProbe("final$value",RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.1f)))
        }
        val graph=OfflineDictationPipeline(results,life,owner,source,allowed::get,
            BoundedOfflineUtterance(detector,{_,_->OfflineDictationPipeline.Observation.Discard},probe,deferFinals=true),
            canary,asynchronousCapture=false,asyncFinals=true)
        fun sentence(v:Short){repeat(10){frames.add(v)};repeat(32){frames.add(0)}}
        fun advance(){graph.advance();canary.drainRankAdvisory()}
        try{
            sentence(100);waitFor{advance();rows.size==1}
            // Queue receives first item after the actual original archive succeeds.
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            sentence(200);waitFor{advance();rows.size==2}
            assertEquals(listOf("final100","final200"),rows)
            assertEquals(1,calls.get());assertTrue(store.snapshot().all{it.rankReview==null})
            release.countDown()
            waitFor{advance();store.snapshot().any{it.rankReview!=null}}
            val review=store.snapshot()
            assertEquals(2,review.size);assertNull(review[0].rankReview)
            assertEquals(Rank15AdvisoryContract.bundled,review[1].rankReview!!.descriptor)
            assertEquals(listOf("final100","final200"),rows)
        }finally{release.countDown();allowed.set(false);graph.close();worker.close();worker.joinForTest(5000)}
    }
    @Test fun mismatchedVersionCannotDecodeOrPublishAndRejectedSpanNeverOpens() {
        val opens=AtomicInteger();val reads=AtomicInteger()
        val worker=Rank15AdvisoryWorker(Rank15AdvisoryContract.bundled,{true}){
            opens.incrementAndGet()
            object:Rank15AdvisoryContract.Engine{
                override val descriptor=Rank15AdvisoryContract.Descriptor("wrong",Rank15AdvisoryContract.BANK_SHA)
                override fun review(pcm:ShortArray,count:Int,verifiedQuietPrefix:Int?):Rank15AdvisoryContract.Metadata?{
                    reads.incrementAndGet();return null
                }
            }
        }
        val pcm=ShortArray(640){1}
        val span=checkNotNull(Rank15AdvisoryContract.Span.aligned(0,640,640,null))
        try {
            assertNull(Rank15AdvisoryContract.Span.aligned(0,16001,16001,null))
            assertFalse(worker.offer(DeferredRecognitionQueue.Key("",0,0),pcm,pcm.size,span))
            assertEquals(0,opens.get())
            assertTrue(worker.offer(DeferredRecognitionQueue.Key("s",0,0),pcm,pcm.size,span))
            waitFor { worker.availability()==Rank15AdvisoryWorker.Availability.UNAVAILABLE&&worker.ownedSamplesForTest()==0 }
            assertEquals(1,opens.get());assertEquals(0,reads.get());assertNull(worker.poll())
        } finally { worker.close();worker.joinForTest(5000);pcm.fill(0) }
    }

}

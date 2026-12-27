package kr.kivilab.appbot.ui
import java.nio.file.Path
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

private val asr=OfflineWhisperSession.Model(190_085_487,"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb")
private val vad=OfflineWhisperSession.Model(885_098,"2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987")
private fun norm(s:String)=Normalizer.normalize(s,Normalizer.Form.NFC).lowercase().filter{it.isLetterOrDigit()}
private fun edit(a:String,b:String):Int {var p=IntArray(b.length+1){it};for((i,x)in a.withIndex()){val n=IntArray(b.length+1);n[0]=i+1;for((j,y)in b.withIndex())n[j+1]=min(min(p[j+1]+1,n[j]+1),p[j]+if(x==y)0 else 1);p=n};return p.last()}
private fun rawArchiveHash(rows:List<String>):String {
    val d=MessageDigest.getInstance("SHA-256")
    fun size(n:Int){for(i in 3 downTo 0)d.update((n ushr (i*8)).toByte())}
    size(rows.size);for(row in rows){val bytes=row.toByteArray(Charsets.UTF_8);size(bytes.size);d.update(bytes);bytes.fill(0)}
    return d.digest().joinToString(""){"%02x".format(it)}
}
private fun digest(pcm:ShortArray,n:Int):String { val d=MessageDigest.getInstance("SHA-256");for(i in 0 until n){val v=pcm[i].toInt();d.update(v.toByte());d.update((v shr 8).toByte())};return d.digest().joinToString(""){"%02x".format(it)} }

/** Test-only graph. Actual JNI/actual VAD and archive admission, no Android microphone/UI.
 * Optional async receipts aren't injected into archive; compare observable lexical evidence separately. */
fun main(args:Array<String>){
    check(args.size==3 && args[1] in listOf("serial","dual"))
    val root=Path.of(args[0]);val dual=args[1]=="dual";val reference=args[2]
    val bytes=System.`in`.readNBytes(60*32000+1);check(bytes.size in 640..60*32000 && bytes.size%2==0)
    val sampleCount=bytes.size/2;val samples=ShortArray(sampleCount){i->((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort()};bytes.fill(0)
    val refs=reference.split(Regex("\\s+")).map(::norm).filter{it.length>=2}.toSet();check(refs.isNotEmpty())
    val setupStart=System.nanoTime();val outputs=mutableListOf<String>();val archiveSeq=mutableListOf<Long>();val spans=mutableListOf<String>()
    val opened=AtomicInteger();val calls=AtomicInteger();val previewActive=AtomicInteger();val previewNs=java.util.concurrent.atomic.AtomicLong();val previewSetup=java.util.concurrent.atomic.AtomicLong()
    val authorized=java.util.concurrent.atomic.AtomicBoolean(true)
    val preview=if(!dual)null else AsyncPrefixResearch{
        val t=System.nanoTime();val session=OfflineWhisperSession.open(root,asr,authorized::get);previewSetup.set(System.nanoTime()-t)
        if(session==null)null else {opened.incrementAndGet();object:AsyncPrefixResearch.Dedicated{
            override fun decode(pcm:ShortArray,count:Int):String? {val t0=System.nanoTime();calls.incrementAndGet();previewActive.incrementAndGet();return try{session.decodeLivePrefix(pcm,count)}finally{previewActive.decrementAndGet();previewNs.addAndGet(System.nanoTime()-t0)}}
            override fun close(){session.close()}
        }}
    }
    try{
      checkNotNull(OfflineSileroDetector.open(root,vad,authorized::get)).use{detector->
        checkNotNull(OfflineWhisperSession.open(root,asr,authorized::get)).use{decoder->
          val setupNs=System.nanoTime()-setupStart
          val sourceStart=System.nanoTime();val frameCount=(sampleCount+319)/320+35+150;val sent=AtomicInteger();val accepted=AtomicInteger()
          val source=object:LocalPcmCapture.Source {
            override fun activeDeviceId()=7
            override fun read(buffer:ShortArray):Int {
              val frame=sent.get();if(frame>=frameCount || (System.nanoTime()-sourceStart)/20_000_000L<frame)return 0
              val offset=(frame-35)*320;buffer.fill(0);if(offset>=0 && offset<samples.size)samples.copyInto(buffer,0,offset,min(offset+320,samples.size));sent.incrementAndGet();return 320
            };override fun frameAccepted(){accepted.incrementAndGet()};override fun close(){}
          }
          val sink=OfflineDictationResults({_,seq,_,text,ime->check(!ime && seq !in archiveSeq);archiveSeq.add(seq);outputs.add(text);OfflineDictationResults.Write.INSERTED})
          val life=DictationCaptureLifecycle(sink);val owner=checkNotNull(life.start(true,true,true,true));lateinit var graph:OfflineDictationPipeline
          var ordinal=0L;var key:AsyncPrefixResearch.Key?=null;var revision=0L;var offered=0;var denied=0;var endpointNs=0L;var endpointOverlap=0;var firstReceipt=-1L;var firstRef=-1L;var receipts=0;var lastText:String?=null
          fun observed(text:String){if(lastText==text)return;lastText=text;receipts++
            val ms=(System.nanoTime()-sourceStart)/1_000_000L;if(firstReceipt<0)firstReceipt=ms
            if(firstRef<0&&text.split(Regex("\\s+")).map(::norm).any{it in refs})firstRef=ms
          }
          val worker=BoundedOfflineUtterance(detector,{pcm,n->
             spans.add("$n:${digest(pcm,n)}");if(previewActive.get()>0)endpointOverlap++;val start=System.nanoTime();try{val p=decoder.probeLexicalReview(pcm,n)
             if(p==null)OfflineDictationPipeline.Observation.Discard else OfflineDictationPipeline.Observation.Endpoint(p.reviewText,OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
             }finally{endpointNs+=System.nanoTime()-start;preview?.endpointFinished()}
          },null,retainLeadingAudio=true,onProgress={ progress->
             if(progress==null){key?.let{preview?.finish(it)};key=null;lastText=null}
             else if(progress.stage==DictationLiveProgress.Stage.COLLECTING && key==null){
               val route=graph.routeForPresentation();if(route!=null){key=AsyncPrefixResearch.Key(route,++ordinal);revision=0;preview?.begin(checkNotNull(key))}
             }else if(progress.stage==DictationLiveProgress.Stage.DECODING){key?.let{preview?.endpointStarting(it)}}
          },livePreview=LiveWordPreviewCadence(decode={pcm,n->
             if(!dual){calls.incrementAndGet();val t=System.nanoTime();try{decoder.decodeLivePrefix(pcm,n)?.also(::observed)}finally{previewNs.addAndGet(System.nanoTime()-t)}}
             else {val k=key;if(k!=null && preview!!.offer(k,++revision,pcm,n,false))offered++ else denied++;null}
          },canAttempt={graph.canPreviewNow()}))
          graph=OfflineDictationPipeline(sink,life,owner,source,authorized::get,worker,asynchronousCapture=true,onCaptureEnded={})
          val deadline=sourceStart+150_000_000_000L
          var finalMs=-1L;var finalSnapshot:DictationQueueSnapshot?=null
          graph.use{
            while(System.nanoTime()<deadline){
              val state=graph.advance();if(state==OfflineDictationPipeline.Outcome.ARCHIVED)finalMs=(System.nanoTime()-sourceStart)/1_000_000L
              key?.let{k->preview?.poll(k)?.let{r->check(r.key===k);observed(r.reviewOnly)}}
              if(state==OfflineDictationPipeline.Outcome.CLOSED)error("unexpected capture close")
              if(accepted.get()>=frameCount && !graph.backlogged && worker.betweenUtterances){finalSnapshot=graph.queueSnapshot();break}
              if(!graph.backlogged)Thread.sleep(2)
            }
            check(finalSnapshot!=null)
          }
          preview?.close();preview?.joinForTest(5000)
          val sum=checkNotNull(finalSnapshot);val ref=norm(reference);val hyp=norm(outputs.joinToString(" "));val s=preview?.counters()
          println("METRIC mode=${args[1]} ref=${ref.length} hyp=${hyp.length} errors=${edit(ref,hyp)} archives=${outputs.size} endpoint_overlap=$endpointOverlap raw_archive_sha=${rawArchiveHash(outputs)} normalized_text_sha=${MessageDigest.getInstance("SHA-256").digest(hyp.toByteArray()).joinToString(""){"%02x".format(it)}} spans=${spans.size} span_sha=${MessageDigest.getInstance("SHA-256").digest(spans.joinToString("|").toByteArray()).joinToString(""){"%02x".format(it)}} first_receipt_ms=$firstReceipt first_ref_word_ms=$firstRef last_archive_ms=$finalMs wall_ms=${(System.nanoTime()-sourceStart)/1_000_000} setup_ms=${setupNs/1_000_000} preview_setup_ms=${previewSetup.get()/1_000_000} preview_ms=${previewNs.get()/1_000_000} endpoint_ms=${endpointNs/1_000_000} calls=${calls.get()} offered=$offered denied=$denied receipts=$receipts stale=${s?.stale?:0} dedicated_open=${opened.get()} dedicated_unavailable=${if(s?.unavailable==true)1 else 0} queue_peak_ms=${sum.peakMillis} lost=${sum.droppedSamples+sum.platformEstimatedLostSamples} route_discarded=${sum.routeDiscardedSamples} input_samples=$sampleCount")
          outputs.clear()
        }
      }
    } finally{authorized.set(false);preview?.close();preview?.joinForTest(5000);samples.fill(0)}
}

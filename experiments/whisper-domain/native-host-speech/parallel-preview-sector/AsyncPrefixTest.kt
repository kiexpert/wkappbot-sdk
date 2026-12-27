package kr.kivilab.appbot.ui
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
fun main(){
    val opened=AtomicInteger();val closed=AtomicInteger();val invokes=AtomicInteger()
    val slow=CountDownLatch(1);val release=CountDownLatch(1);val next=CountDownLatch(1);val buffers=mutableListOf<ShortArray>()
    val worker=AsyncPrefixResearch{opened.incrementAndGet();object:AsyncPrefixResearch.Dedicated{
      override fun decode(pcm:ShortArray,count:Int):String{
        buffers.add(pcm); val n=invokes.incrementAndGet()
        if(n==1){slow.countDown();check(release.await(3,TimeUnit.SECONDS))}else next.countDown()
        return "fixture-$n-${pcm[0]}"
      }
      override fun close(){closed.incrementAndGet()}
    }}
    try{
      val a=AsyncPrefixResearch.Key(Any(),1);val b=AsyncPrefixResearch.Key(Any(),2)
      worker.begin(a);val pcm=ShortArray(48_000){1}
      check(worker.offer(a,1,pcm,48_000,false));pcm.fill(9)
      check(slow.await(2,TimeUnit.SECONDS))
      check(worker.offer(a,2,pcm,20_000,false)); worker.endpointStarting(a)
      check(!worker.offer(a,3,pcm,20_000,false));worker.begin(b)
      check(!worker.offer(b,1,pcm,20_000,false));worker.endpointFinished()
      check(!worker.offer(b,1,pcm,20_000,true)); check(!worker.offer(b,1,ShortArray(48_001),48_001,false))
      check(worker.offer(b,1,pcm,20_000,false));check(worker.offer(b,2,pcm,20_000,false))
      check(!worker.offer(b,1,pcm,20_000,false));check(worker.counters().active==1 && worker.counters().pending==1)
      check(worker.poll(a)==null && worker.poll(b)==null)
      // Owner is already at B; primary endpoint A is marked finished without joining preview.
      release.countDown();check(next.await(2,TimeUnit.SECONDS))
      val deadline=System.nanoTime()+2_000_000_000L;var got:AsyncPrefixResearch.Receipt?=null
      while(got==null && System.nanoTime()<deadline){got=worker.poll(b);Thread.sleep(1)}
      check(got?.revision==2L && got.reviewOnly=="fixture-2-9")
      check(worker.poll(a)==null && worker.counters().stale==1 && invokes.get()==2)
      worker.finish(b);check(worker.poll(b)==null)
      println("PASS active1 pending1, two obsolete pending coalesced/revoked, stale A rejected, B revision2, pressure/oversize/old revision rejected")
    }finally{release.countDown();worker.close();worker.joinForTest(5000)}
    check(opened.get()==1 && closed.get()==1 && buffers.all{b->b.all{it==0.toShort()}})
    val missing=AsyncPrefixResearch{null};val key=AsyncPrefixResearch.Key(Any(),1)
    missing.begin(key);check(missing.offer(key,1,ShortArray(320),320,false))
    val deadline=System.nanoTime()+2_000_000_000L;while(!missing.counters().unavailable&&System.nanoTime()<deadline)Thread.sleep(1)
    check(missing.counters().unavailable&&!missing.offer(key,2,ShortArray(320),320,false));missing.close();missing.joinForTest(1000)
    println("PASS dedicated open/close exactly once and active PCM wiped; unavailable dedicated session fails closed")
    for(stop in listOf(false,true)){
      val setup=CountDownLatch(1);val setupRelease=CountDownLatch(1);val decoded=AtomicInteger();val closedCount=AtomicInteger()
      val late=AsyncPrefixResearch{setup.countDown();check(setupRelease.await(2,TimeUnit.SECONDS));object:AsyncPrefixResearch.Dedicated{
        override fun decode(pcm:ShortArray,count:Int):String{decoded.incrementAndGet();return "must not decode"}
        override fun close(){closedCount.incrementAndGet()}
      }}
      try{
        val k=AsyncPrefixResearch.Key(Any(),1);late.begin(k);check(late.offer(k,1,ShortArray(320){7},320,false));check(setup.await(2,TimeUnit.SECONDS))
        if(stop)late.close() else late.endpointStarting(k)
        setupRelease.countDown();val limit=System.nanoTime()+2_000_000_000L
        while(late.counters().active!=0 && System.nanoTime()<limit)Thread.sleep(1)
        check(late.counters().active==0 && decoded.get()==0 && late.poll(k)==null)
      }finally{setupRelease.countDown();late.close();late.joinForTest(2000)}
      check(closedCount.get()==1)
    }
    println("PASS blocked dedicated setup invalidated by endpoint or Stop: zero stale decode calls")
}

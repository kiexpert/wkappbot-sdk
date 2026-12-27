package kr.kivilab.appbot.ui

/** Research-only worker. Do not instantiate with the endpoint decoder/session.
 * The owner supplies an independently opened decoder with its own native state;
 * opening, decoding and closing occur solely on this worker. No actual Android
 * decoder concurrency, memory budget or permission integration has been established. */
internal class AsyncPrefixResearch(private val openDedicated: () -> Dedicated?) : AutoCloseable {
    interface Dedicated : AutoCloseable { fun decode(pcm: ShortArray, count: Int): String? }
    class Key(val route: Any, val ordinal: Long)
    data class Receipt(val key: Key, val revision: Long, val reviewOnly: String)
    private data class Work(val key: Key, val revision: Long, val samples: ShortArray)
    private val lock = Object()
    private var current: Key? = null
    private var pending: Work? = null
    private var receipt: Receipt? = null
    private var latestOffered=0L
    private var latestPublished=0L
    private var stopped=false
    private var unavailable=false
    private var endpointBusy=false
    private var active: Work?=null
    private var stale=0; private var completed=0
    data class Counters(val active: Int,val pending: Int,val stale: Int,val completed: Int,val unavailable:Boolean)
    fun counters()=synchronized(lock){Counters(if(active==null)0 else 1,if(pending==null)0 else 1,stale,completed,unavailable)}
    private fun scrubPending(){ pending?.samples?.fill(0);pending=null }
    /** Route and ordinal originate from authorized VAD owner, not worker guesses. */
    fun begin(key:Key)=synchronized(lock){
      if(stopped || unavailable)return@synchronized
      require(key.ordinal>0)
      if(current===key)return@synchronized
      scrubPending();receipt=null;current=key;latestOffered=0;latestPublished=0
    }
    /** Call before scheduling primary endpoint; don't initiate extra preview work.
     * Running optional decode may finish independently; its late data cannot attach. */
    fun endpointStarting(key:Key)=synchronized(lock){
      endpointBusy=true
      if(current===key){current=null;scrubPending();receipt=null}
    }
    fun endpointFinished()=synchronized(lock){endpointBusy=false;lock.notifyAll()}
    /** Snapshot only complete causal prefix <=3s. No tail-only slicing, no endpoint truncation.
     * When congested, decline before allocation. Copy at most 96KB on caller. */
    fun offer(key:Key,revision:Long,source:ShortArray,count:Int,pressure:Boolean):Boolean=synchronized(lock){
      if(stopped||unavailable||endpointBusy||pressure||current!==key||revision<=latestOffered || count !in 1..minOf(MAX_SAMPLES,source.size))return false
      scrubPending();pending=Work(key,revision,source.copyOf(count));latestOffered=revision;lock.notifyAll();true
    }
    fun poll(key:Key):Receipt?=synchronized(lock){
      if(stopped||current!==key)return null
      receipt.also{receipt=null}
    }
    fun finish(key:Key)=synchronized(lock){if(current===key){current=null;scrubPending();receipt=null}}
    private val worker=Thread({runWorker()},"research-preview-only").apply{isDaemon=true;start()}
    private fun runWorker(){
      var session:Dedicated?=null
      try{
        while(true){
          val work=synchronized(lock){
            while(!stopped && (pending==null||endpointBusy))lock.wait()
            if(stopped)return
            checkNotNull(pending).also{pending=null;active=it}
          }
          var text:String?=null
          try {
            if(session==null)session=openDedicated()
            if(session==null){synchronized(lock){unavailable=true;scrubPending()};return}
            // Setup can outlast the utterance or Stop. Admission is rechecked
            // under the same owner lock; endpointStarting after admission may overlap.
            val admitted=synchronized(lock){!stopped&&!endpointBusy&&current===work.key}
            if(admitted)text=try{session.decode(work.samples,work.samples.size)}catch(_:RuntimeException){null}
          } finally {
            work.samples.fill(0)
            synchronized(lock){
              active=null;completed++
              if(stopped||current!==work.key||endpointBusy||work.revision<=latestPublished)stale++
              else if(!text.isNullOrBlank() && text.length<=1600){
                latestPublished=work.revision;receipt=Receipt(work.key,work.revision,text)
              }
            }
          }
        }
      }catch(_:InterruptedException){Thread.currentThread().interrupt()}
      catch(_:RuntimeException){synchronized(lock){unavailable=true;scrubPending()}}
      finally{session?.close()}
    }
    /** Nonblocking owner revocation; dedicated worker scrubs borrowed active PCM upon return. */
    override fun close(){synchronized(lock){stopped=true;current=null;receipt=null;scrubPending();lock.notifyAll()}}
    fun joinForTest(ms:Long){worker.join(ms);check(!worker.isAlive)}
    companion object{const val MAX_SAMPLES=48_000}
}

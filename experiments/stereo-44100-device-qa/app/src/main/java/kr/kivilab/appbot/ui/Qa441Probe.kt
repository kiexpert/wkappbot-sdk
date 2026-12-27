package kr.kivilab.appbot.ui

/** Disposable QA-only reader adapter. Caller must own a single already-authorized
 * foreground AudioRecord and supply real fresh strict proof before/after each read.
 * No PCM leaves this helper; only categorical evidence and numeric sample counts. */
internal class Qa441Probe(private val expected:Strict441Route.Proof) : AutoCloseable {
    enum class Result { WAIT, OBSERVED, REJECTED }
    private val scratch=ShortArray(882*2)
    private val resampler=Stereo441Resampler()
    private val evidence=Strict441Route.Evidence()
    private var closed=false
    val frames get()=resampler.clock()
    val signalState get()=evidence.state
    fun tick(authorized:()->Boolean,current:()->Strict441Route.Proof?,
        pull:(ShortArray,Int)->Int):Result {
        if(closed)return Result.REJECTED
        fun reject():Result{close();return Result.REJECTED}
        return try {
            if(!authorized() || current()!=expected || !authorized())return reject()
            val n=pull(scratch,scratch.size)
            if(n<0 || n>scratch.size || n%2!=0 || !authorized() || current()!=expected || !authorized())return reject()
            if(n==0)return Result.WAIT
            resampler.push(scratch,n){_,l,r->evidence.observe(l,r)}
            if(!authorized() || evidence.state==StereoCaptureContract.ChannelEvidence.State.DUPLICATE)return reject()
            Result.OBSERVED
        } catch (_:RuntimeException){reject()}
        finally {scratch.fill(0)}
    }
    override fun close(){closed=true;scratch.fill(0);resampler.reset();evidence.reset()}
}

package kr.kivilab.appbot.ui

import kotlin.math.roundToInt

/** Optional file QA, never live dictation. Bounded mono 16 kHz working chunks;
 * raw borrowed PCM is wiped after decode, no URI/text/model changes/persistence. */
internal class SelectedAudioReplayCore(
    private val sourceRate: Int,
    private val channels: Int,
    private val current: () -> Boolean,
    private val onChunk: (ShortArray, Int) -> Unit,
    private val maxSamples: Int = 5 * 60 * 16_000,
    private val chunkSamples: Int = 288_000,
) : AutoCloseable {
    init {
        require(sourceRate in 8_000..192_000 && channels in 1..8)
        require(maxSamples in 1..5*60*16_000 && chunkSamples in 1..288_000)
    }
    private val buffer = ShortArray(chunkSamples)
    private var count=0
    private var sourceFrame=0L
    private var total=0
    private var previous=0
    private var closed=false
    val samples: Int get()=total
    val atLimit: Boolean get()=total>=maxSamples
    private fun allowed() = !closed && current()

    /** Android decoded interleaved PCM16. Downmix is a mono comparator only,
     * never evidence of independent stereo microphones or speaker identity. */
    fun offer(pcm: ShortArray, shorts: Int): Boolean {
        require(shorts in 0..pcm.size && shorts % channels == 0)
        if(!allowed()) { close(); return false }
        var i=0
        while(i<shorts && !atLimit) {
            if(!allowed()) { close();return false }
            var sum=0
            repeat(channels) { sum+=pcm[i++] }
            val now=sum/channels
            if(sourceFrame==0L) append(now)
            else {
                // Causal rational linear interpolation, no future frame or hidden input buffer.
                val left=(sourceFrame-1)*16_000L
                val right=sourceFrame*16_000L
                while(total.toLong()*sourceRate<=right && !atLimit) {
                    val position=total.toLong()*sourceRate-left
                    check(position in 0..16_000)
                    val value=(previous+(now-previous)*position/16_000.0).roundToInt()
                    append(value)
                }
            }
            previous=now
            sourceFrame++
        }
        if(!allowed()) { close();return false }
        return true
    }

    private fun append(value: Int) {
        buffer[count++]=value.coerceIn(Short.MIN_VALUE.toInt(),Short.MAX_VALUE.toInt()).toShort()
        total++
        if(count==buffer.size) deliver()
    }
    private fun deliver() {
        if(count==0)return
        try { if(allowed()) onChunk(buffer,count) }
        finally { buffer.fill(0);count=0 }
    }
    /** Finish the accepted sample range; no synthetic extrapolation beyond end. */
    fun finish(): Boolean {
        if(!allowed()) { close(); return false }
        try { deliver();return allowed() } finally { close() }
    }
    override fun close() {
        buffer.fill(0);count=0;previous=0;closed=true
    }
}

/** Aggregate results only, no transcript exposed or retained by this comparator.
 * Accuracy cannot be inferred from character coverage without reference text. */
internal class ReplayComparator(
    private val current: () -> Boolean,
    private val baseline: (ShortArray,Int) -> String?,
    private val research: ((ShortArray,Int) -> String?)? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    data class Metrics(val chunks: Int, val inputSamples: Long, val outputs: Int,
        val emittedChars: Long, val wallNanos: Long)
    private var base=Metrics(0,0,0,0,0)
    private var candidate=Metrics(0,0,0,0,0)
    fun accept(pcm: ShortArray,n: Int) {
        if(!current())return
        base=measure(base,pcm,n,baseline)
        if(current() && research!=null) candidate=measure(candidate,pcm,n,research)
    }
    private fun measure(old: Metrics,pcm: ShortArray,n:Int,decoder:(ShortArray,Int)->String?):Metrics {
        require(n in 1..minOf(pcm.size,288_000))
        val start=nanoTime()
        val text=decoder(pcm,n)
        val elapsed=(nanoTime()-start).coerceAtLeast(0)
        if(!current())return old
        return Metrics(old.chunks+1,old.inputSamples+n,old.outputs+if(text.isNullOrBlank())0 else 1,
            old.emittedChars+(text?.length?:0),old.wallNanos+elapsed)
    }
    fun baselineMetrics():Metrics?=base.takeIf { current() }
    fun researchMetrics():Metrics?=candidate.takeIf { research!=null && current() }
}

package kr.kivilab.appbot.ui

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Host-only benchmark: the Python companion produces public mixed speech PCM fixtures. */
fun main(args:Array<String>) {
    require(args.size==1)
    val truth=mapOf("left" to listOf(4), "right" to listOf(-4), "noise15" to listOf(4),
        "overlap" to listOf(4,-4), "overlap_noise15" to listOf(4,-4), "overlap_weak" to listOf(4,-4),
        "single_echo" to listOf(4), "single_strong_echo" to listOf(4), "alternating" to listOf(4,-4), "overlap_echo" to listOf(4,-4), "zero_lag" to emptyList(),
        "duplicate" to emptyList(), "dead_channel" to emptyList(), "independent" to emptyList())
    val root=File(args[0])
    val warm=File(root,"left.pcm").readBytes()
    val warmPcm=ShortArray(warm.size/2).also{ByteBuffer.wrap(warm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)}
    repeat(5){StereoPhaseEstimator().offer(warmPcm,warmPcm.size/2)}
    val times=mutableListOf<Double>()
    for((name,lags) in truth) {
        val bytes=File(root,"$name.pcm").readBytes()
        val pcm=ShortArray(bytes.size/2).also{ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)}
        val estimator=StereoPhaseEstimator()
        var off=0;var windows=0;var hints=0;var all=0;var falsePeak=0;var falseMulti=0;var both=0
        val observed=mutableMapOf<String,Int>();val localTimes=mutableListOf<Double>()
        while(off<pcm.size/2) {
            val n=minOf(512,pcm.size/2-off)
            val t=System.nanoTime();val r=estimator.offer(pcm,n,off);val dt=(System.nanoTime()-t)/1e6
            off+=n
            if(r==null)continue
            localTimes+=dt;windows++
            if(r.candidates.isNotEmpty())hints++
            if(r.coincidentLagPeaks)both++
            if(r.coincidentLagPeaks && (lags.size<2 || name=="alternating"))falseMulti++
            if(lags.isNotEmpty() && lags.all{v->r.candidates.any{abs(it.lagSamples-v)<=1.0}})all++
            if(r.candidates.any{c->lags.none{abs(c.lagSamples-it)<=1.0}})falsePeak++
            val key=r.candidates.joinToString(","){String.format(java.util.Locale.ROOT,"%.1f",it.lagSamples)}.ifEmpty{r.status.name}
            observed[key]=(observed[key]?:0)+1
        }
        times+=localTimes
        println("$name windows=$windows hints=$hints allTruth=$all falsePeakFrames=$falsePeak multi=$both falseMulti=$falseMulti p50ms=${"%.3f".format(java.util.Locale.ROOT,localTimes.sorted()[localTimes.size/2])} outcomes=$observed")
    }
    println("overall p50ms=${"%.3f".format(java.util.Locale.ROOT,times.sorted()[times.size/2])} p95ms=${"%.3f".format(java.util.Locale.ROOT,times.sorted()[(times.size*0.95).toInt()])} frames=${times.size}")
}

package kr.kivilab.appbot.ui

import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

/** Research-only host input: exact app JNI, detector, 20ms frame endpoint and single lexical decode.
 * No Android mic, no archive/IME, no real-time queue claim. Output aggregate counts only. */
fun main(arg: Array<String>) {
    check(arg.size == 3)
    val root = Path.of(arg[0])
    val metric = arg[1]
    fun tokens(s: String): List<String> {
        val normalized = Normalizer.normalize(s, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        return if (metric == "ko") normalized.filter { it.isLetterOrDigit() }.map { it.toString() }
        else Regex("[a-z0-9]+(?:'[a-z0-9]+)?").findAll(normalized.replace('’', '\'')).map { it.value }.toList()
    }
    fun edits(a: List<String>, b: List<String>): Int {
        var prev = IntArray(b.size + 1) { it }
        for ((i,x) in a.withIndex()) {
            val next = IntArray(b.size + 1); next[0] = i + 1
            for ((j,y) in b.withIndex()) next[j+1] = min(min(prev[j+1]+1,next[j]+1), prev[j]+if(x==y)0 else 1)
            prev = next
        }
        return prev.last()
    }
    val reference = tokens(arg[2]); check(reference.isNotEmpty())
    val bytes = System.`in`.readNBytes(60*32000 + 1)
    check(bytes.size in 640..60*32000 && bytes.size % 2 == 0)
    val input = ShortArray(320)
    var endpoints = 0; var spans = 0; var nativeNs = 0L; var decodedSamples = 0; var maxNativeNs = 0L
    val output = StringBuilder()
    val loadedAt = System.nanoTime()
    checkNotNull(OfflineSileroDetector.open(root, DictationCanaryModels.vad) { true }).use { detector ->
        checkNotNull(OfflineWhisperSession.open(root, DictationCanaryModels.asr) { true }).use { decoder ->
            val setup = System.nanoTime()-loadedAt
            val graph = BoundedOfflineUtterance(detector, { _,_ -> error("unexpected plain decode") }, { pcm,n ->
                spans++; decodedSamples += n
                val start=System.nanoTime(); val result=decoder.probeLexicalReview(pcm,n)
                val elapsed=System.nanoTime()-start; nativeNs+=elapsed;maxNativeNs=maxOf(maxNativeNs,elapsed)
                result
            }, retainLeadingAudio=true)
            fun consume() {
                graph.acceptPcm16(input,input.size) { _,_,probe ->
                    endpoints++; output.append(probe.reviewText).append(' ')
                }
            }
            val start=System.nanoTime()
            repeat(35){consume()};check(spans==0 && endpoints==0)
            for(offset in bytes.indices step 640) {
                input.fill(0)
                for(k in 0 until minOf(320,(bytes.size-offset)/2)) {
                    val i=offset+2*k
                    input[k]=((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)).toShort()
                }
                consume()
            }
            input.fill(0);repeat(50){consume()}
            val elapsed=System.nanoTime()-start
            val hypothesis=tokens(output.toString())
            println("METRIC ref=${reference.size} hyp=${hypothesis.size} errors=${edits(reference,hypothesis)} endpoints=$endpoints spans=$spans decoded_samples=$decodedSamples input_samples=${bytes.size/2} native_ms=${nativeNs/1e6} max_decode_ms=${maxNativeNs/1e6} host_ms=${elapsed/1e6} setup_ms=${setup/1e6}")
            graph.reset(); output.clear()
        }
    }
    bytes.fill(0)
}

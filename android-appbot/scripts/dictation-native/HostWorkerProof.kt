package kr.kivilab.appbot.ui
import java.nio.file.Path
import java.nio.file.Files

fun main(arg: Array<String>) {
    val root = Path.of(arg[0])
    fun model(hex: String) = OfflineWhisperSession.Model(Files.size(root.resolve(hex + ".model")), hex)
    val asrSpec = model("be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21")
    val vadSpec = model("2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987")
    val bytes = System.`in`.readNBytes(576001)
    check(bytes.size in 640..576000 && bytes.size % 2 == 0)
    val input = ShortArray(320)
    var saved = 0
    var hangul = false
    checkNotNull(OfflineSileroDetector.open(root, vadSpec) { true }).use { detector ->
        checkNotNull(OfflineWhisperSession.open(root, asrSpec) { true }).use { decoder ->
            val graph = BoundedOfflineUtterance(detector, decoder::decodeReviewOnly)
            fun consume() {
                val next = graph.acceptPcm16(input, input.size)
                if (next is OfflineDictationPipeline.Observation.Endpoint) {
                    saved++
                    check(next.evidence == OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
                    hangul = hangul || next.text.any { it in '가'..'힣' }
                }
            }
            repeat(35) { consume() }
            check(saved == 0)
            for (offset in bytes.indices step 640) {
                input.fill(0)
                for (k in 0 until minOf(320, (bytes.size - offset) / 2)) {
                    val i = offset + 2*k
                    input[k] = ((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)).toShort()
                }
                consume()
            }
            input.fill(0)
            repeat(50) { consume() }
            check(saved > 0 && hangul)
            graph.reset()
        }
    }
    bytes.fill(0)
    println("PASS: Silero -> bounded RAM PCM -> Whisper -> review-only Korean endpoints ($saved); silence no endpoint")
}

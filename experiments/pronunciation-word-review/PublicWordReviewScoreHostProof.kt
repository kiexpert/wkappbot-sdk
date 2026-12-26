package kr.kivilab.appbot.research
import java.io.DataInputStream
import java.io.FileInputStream
import kotlin.math.abs

fun main(args: Array<String>) {
    DataInputStream(FileInputStream(args.single())).use { i ->
        fun blob() = ByteArray(324 * 8).also(i::readFully)
        fun string() = ByteArray(i.readInt()).also(i::readFully).toString(Charsets.UTF_8)
        val count = i.readInt(); check(count == 96)
        val mu = PublicWordReviewScore.decodeLE(blob()); val sd = PublicWordReviewScore.decodeLE(blob()); val q = PublicWordReviewScore.decodeLE(blob())
        val refs = List(count) { PublicWordReviewScore.Reference(string(), PublicWordReviewScore.decodeLE(blob())) }
        val n = i.readInt(); check(n == 16); val expected = mutableMapOf<String, Double>()
        repeat(n) { expected[string()] = i.readDouble() }
        check(i.read() == -1)
        val got = PublicWordReviewScore.rank(q,mu,sd,refs); check(got.size == 16 && got.all { !it.autoAccept }); check(got.all { abs(it.distance - expected.getValue(it.label)) <= 1e-10 }); check(got.first().distance == 0.0)
        val tie = PublicWordReviewScore.rank(q,mu,sd,listOf(PublicWordReviewScore.Reference("a",q),PublicWordReviewScore.Reference("b",q))); check(tie.size == 2 && tie.all { it.distance == 0.0 && !it.autoAccept })
        check(PublicWordReviewScore.rank(q,mu,sd,emptyList()).isEmpty())
        check(runCatching { PublicWordReviewScore.rank(q,mu,DoubleArray(324),refs) }.isFailure)
        check(runCatching { PublicWordReviewScore.decodeLE(ByteArray(8)) }.isFailure)
        println("Kotlin review scorer: 16/16 distances match independent training-vector fixture; ties, empty, invalid inputs pass; autoAccept=false")
    }
}

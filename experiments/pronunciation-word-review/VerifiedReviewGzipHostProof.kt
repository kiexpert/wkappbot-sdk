package kr.kivilab.appbot.research
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
fun main(args: Array<String>) {
    val input=File(args.single()).readBytes();val pin=VerifiedReviewGzip.Pin(3463680,"1d3f1e8b725f6e878dc8cff69e61c08d6552e847c6b06406d6dfe05131d96d37",7159808,"42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923")
    val output=File.createTempFile("review-gzip-test-", ".sqlite")
    try { VerifiedReviewGzip.materialize(ByteArrayInputStream(input),output,pin);check(output.length()==7159808L) } finally { output.delete() }
    val bad=File.createTempFile("review-gzip-bad-", ".sqlite");val tampered=input.copyOf().also { it[100]=(it[100].toInt() xor 1).toByte() };check(runCatching { VerifiedReviewGzip.materialize(ByteArrayInputStream(tampered),bad,pin) }.isFailure);check(!bad.exists())
    val short=File.createTempFile("review-gzip-short-", ".sqlite");check(runCatching { VerifiedReviewGzip.materialize(ByteArrayInputStream(input.copyOf(100)),short,pin) }.isFailure);check(!short.exists())
    println("Verified gzip materializer 3/3: exact raw bytes/hash, tamper rejected, truncation rejected")
}

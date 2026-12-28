package kr.kivilab.appbot.research

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class VerifiedReviewGzipTest {
    private val asset = File("src/main/assets/dictation-candidates/public-word-review-v1.sqlite.gz")
    private val pin = VerifiedReviewGzip.Pin(3463680,
        "1d3f1e8b725f6e878dc8cff69e61c08d6552e847c6b06406d6dfe05131d96d37",
        7159808, "42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923")

    @Test fun exactBundledGzipMaterializesReadOnlyReviewInput() {
        val output = File.createTempFile("review-gzip-test-", ".sqlite")
        try {
            VerifiedReviewGzip.materialize(asset.inputStream(), output, pin)
            assertEquals(pin.rawBytes.toLong(), output.length())
        } finally { output.delete() }
    }
    @Test fun tamperAndTruncationNeverLeaveUsableFile() {
        val bytes = asset.readBytes()
        val inputs = listOf(bytes.copyOf(100), bytes.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() })
        for (input in inputs) {
            val output = File.createTempFile("review-gzip-bad-", ".sqlite")
            try {
                assertTrue(runCatching { VerifiedReviewGzip.materialize(ByteArrayInputStream(input), output, pin) }.isFailure)
                assertFalse(output.exists())
            } finally { output.delete() }
        }
    }
    @Test fun exactAaptInflatedRuntimeAssetAndRawTamperRejection() {
        val raw = GZIPInputStream(asset.inputStream()).use { it.readBytes() }
        val output = File.createTempFile("review-raw-", ".sqlite")
        try {
            VerifiedReviewGzip.materializeRaw(ByteArrayInputStream(raw), output, pin.rawBytes, pin.rawSha256)
            assertArrayEquals(raw, output.readBytes())
        } finally { output.delete() }
        for (bad in listOf(raw.copyOf(100), raw.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() }, raw + 0.toByte())) {
            val temp = File.createTempFile("review-raw-bad-", ".sqlite")
            try {
                assertTrue(runCatching { VerifiedReviewGzip.materializeRaw(ByteArrayInputStream(bad), temp, pin.rawBytes, pin.rawSha256) }.isFailure)
                assertFalse(temp.exists())
            } finally { temp.delete() }
        }
    }
}

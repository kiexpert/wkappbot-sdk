package kr.kivilab.appbot.research

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Bounded, exact, lossless materialization for explicit public review only. */
object VerifiedReviewGzip {
    data class Pin(val compressedBytes: Int, val compressedSha256: String, val rawBytes: Int, val rawSha256: String)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun validHash(x: String) = x.length == 64 && x.all { it in '0'..'9' || it in 'a'..'f' }
    fun materialize(input: InputStream, output: File, pin: Pin) {
        require(pin.compressedBytes in 1..8_000_000 && pin.rawBytes in 1..16_000_000)
        require(validHash(pin.compressedSha256) && validHash(pin.rawSha256))
        require(output.isFile && output.length() == 0L) // caller-created unique empty temp only
        try {
            val buffer = ByteArray(16 * 1024)
            val bytes = ByteArrayOutputStream(pin.compressedBytes)
            input.use { source ->
                while (true) {
                    val n = source.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    check(bytes.size() + n <= pin.compressedBytes)
                    bytes.write(buffer, 0, n)
                }
            }
            val compressed = bytes.toByteArray()
            check(compressed.size == pin.compressedBytes && sha(compressed) == pin.compressedSha256)
            GZIPInputStream(ByteArrayInputStream(compressed)).use { uncompressed ->
                materializeRaw(uncompressed, output, pin.rawBytes, pin.rawSha256)
            }
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    /** AAPT2 inflates .gz assets at packaging; the APK stream is raw, not gzip. */
    fun materializeRaw(input: InputStream, output: File, rawBytes: Int, rawSha256: String) {
        require(rawBytes in 1..16_000_000 && validHash(rawSha256))
        require(output.isFile && output.length() == 0L)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var total = 0
            input.use { source ->
                output.outputStream().use { sink ->
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        total += n
                        check(total <= rawBytes)
                        digest.update(buffer, 0, n)
                        sink.write(buffer, 0, n)
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            check(total == rawBytes && output.length() == rawBytes.toLong() && hex == rawSha256)
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }
}

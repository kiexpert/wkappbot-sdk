package kr.kivilab.appbot.bell

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.Reader
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Opaque on purpose: never auto-log a response (even ciphertext is private). */
internal class BellReply(val httpStatus: Int, val body: String, val retryAfterSeconds: Int? = null)
internal class BellCall(val method: String, val path: String, val json: String? = null)
internal fun interface BellTransport { @Throws(IOException::class) fun request(call: BellCall): BellReply }

internal class BellTransportException(val code: String, val retryAfterSeconds: Int? = null) : IOException(code)

/**
 * WkSig v1 transport for an owner-provisioned endpoint. This preview has no UI,
 * background worker, automatic ACK, or implied permission to send.
 */
internal class WkSigBellClient(private val transport: BellTransport) {
    fun recipients(): BellReply = transport.request(BellCall("GET", "/v1/recipients"))

    /** Only an ID assigned by WkSig is allowed; never a URL to fetch. */
    fun receive(cursor: Long? = null, wakeTargetId: String? = null): BellReply {
        require(cursor == null || cursor >= 0)
        val query = listOfNotNull(cursor?.let { "cursor=$it" }, wakeTargetId?.let { "wake=${id(it)}" })
        val suffix = if (query.isEmpty()) "" else query.joinToString("&", prefix = "?")
        return transport.request(BellCall("GET", "/v1/inbox$suffix"))
    }

    /**
     * Accepts an already encrypted envelope. The caller must use the shared WkSig
     * cryptographic codec; a charset check does not establish encryption.
     */
    fun send(pairingId: String, requestId: String, kind: String, ciphertextEnvelope: String): BellReply {
        id(pairingId)
        require(requestId.matches(Regex("[A-Za-z0-9_.:-]{1,96}")))
        require(kind.matches(Regex("[a-z0-9][a-z0-9_.:-]{0,47}")))
        require(ciphertextEnvelope.matches(Regex("[A-Za-z0-9_-]{1,16384}")))
        // Every interpolated value has an ASCII allowlist above, so quotes/slashes cannot alter the JSON.
        val body = """{"version":1,"requestId":"$requestId","to":{"pairingId":"$pairingId"},"kind":"$kind","message":{"d":"$ciphertextEnvelope"}}"""
        return transport.request(BellCall("POST", "/v1/events", body))
    }

    /** Call only after the intended AI accepted the envelope; fetch and OS display never call this. */
    fun acknowledge(eventId: String): BellReply =
        transport.request(BellCall("POST", "/v1/events/${id(eventId)}/ack", "{}"))

    fun status(eventId: String): BellReply = transport.request(BellCall("GET", "/v1/events/${id(eventId)}"))

    private fun id(s: String): String {
        require(s.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        return s
    }
}

/**
 * Transport uses the explicitly provisioned origin, normal TLS verification, a
 * bounded response, per-request credentials, and no redirection. Invoke off the UI thread.
 * A hint or response can never supply a new origin or bearer.
 */
internal class WkSigBellHttpsTransport(
    origin: String,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val credential: () -> String,
) : BellTransport {
    private val endpoint = runCatching { URI(origin) }.getOrElse { throw IllegalArgumentException("Expected an approved HTTPS origin") }.also {
        require(it.scheme.equals("https", true) && !it.host.isNullOrBlank() &&
            it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null &&
            it.rawPath in listOf("", "/") && it.port in listOf(-1, 443)) { "Expected an approved HTTPS origin" }
    }

    override fun request(call: BellCall): BellReply {
        require(call.method in setOf("GET", "POST") && call.path.startsWith("/v1/") &&
            call.path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_/=?&" })
        require((call.method == "POST") == (call.json != null))
        val conn = connect(call.path, call.method, readTimeout = 10000)
        try {
            conn.setRequestProperty("Accept", "application/json")
            call.json?.let {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val body = it.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { stream -> stream.write(body) }
            }
            val status = conn.responseCode
            if (status in 300..399) throw BellTransportException("unexpected_redirect")
            if (conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { it > RESPONSE_LIMIT } == true)
                throw BellTransportException("response_too_large")
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val payload = stream?.use { source ->
                val result = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = source.read(buf)
                    if (n < 0) break
                    if (result.size() + n > RESPONSE_LIMIT) throw BellTransportException("response_too_large")
                    result.write(buf, 0, n)
                }
                result.toString("UTF-8")
            }.orEmpty()
            return BellReply(status, payload, conn.getHeaderField("Retry-After")?.toIntOrNull()?.takeIf { it >= 0 })
        } catch (e: BellTransportException) {
            throw e
        } catch (_: IOException) {
            // Network exceptions may contain the URL or request values; don't expose their text.
            throw BellTransportException("transport_unavailable")
        } finally {
            conn.disconnect()
        }
    }

    /** Hints only. The callback owns no delivery/ack authority. The same trusted origin and bearer apply. */
    fun stream(consume: (Reader) -> Unit) {
        val conn = connect("/v1/stream", "GET", readTimeout = 35_000)
        try {
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.setRequestProperty("Cache-Control", "no-cache")
            when (conn.responseCode) {
                200 -> Unit
                401, 403 -> throw BellTransportException("pairing_required")
                429, 503 -> throw BellTransportException("stream_unavailable",
                    conn.getHeaderField("Retry-After")?.toIntOrNull()?.takeIf { it > 0 })
                in 300..399 -> throw BellTransportException("unexpected_redirect")
                else -> throw BellTransportException("stream_unavailable")
            }
            if (conn.getHeaderField("Content-Type")?.substringBefore(';')?.trim()
                    ?.equals("text/event-stream", ignoreCase = true) != true)
                throw BellTransportException("invalid_stream_type")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use(consume)
        } catch (e: BellTransportException) {
            throw e
        } catch (_: IOException) {
            throw BellTransportException("stream_unavailable")
        } finally {
            conn.disconnect()
        }
    }

    private fun connect(path: String, method: String, readTimeout: Int): HttpsURLConnection {
        val grant = credential()
        if (!grant.matches(Regex("[A-Za-z0-9._~+/=-]{1,2048}"))) throw BellTransportException("pairing_required")
        val url = URI("https", null, endpoint.host, endpoint.port,
            path.substringBefore('?'), path.substringAfter('?', "").ifEmpty { null }, null).toURL()
        val conn = try { open(url) } catch (_: IOException) { throw BellTransportException("transport_unavailable") }
        return conn.apply {
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = method
            connectTimeout = 8000
            this.readTimeout = readTimeout
            setRequestProperty("Authorization", "Bearer $grant")
        }
    }

    private companion object { const val RESPONSE_LIMIT = 2 * 1024 * 1024 }
}

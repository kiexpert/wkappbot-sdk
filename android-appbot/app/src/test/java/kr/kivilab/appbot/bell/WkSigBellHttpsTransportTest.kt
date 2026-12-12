package kr.kivilab.appbot.bell

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test

class WkSigBellHttpsTransportTest {
    private class HttpsFixture(url: URL, private val code: Int) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        var headers = emptyMap<String, String>()
        var bytes = "{}".toByteArray()
        var disconnected = false
        override fun getResponseCode() = code
        override fun getHeaderField(name: String?) = headers[name]
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getErrorStream() = ByteArrayInputStream(bytes)
        override fun getOutputStream() = sent
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    @Test fun authorizesOnlyTheProvisionedHttpsOriginAndKeepsTheApiWireShape() {
        lateinit var conn: HttpsFixture
        val client = WkSigBellClient(WkSigBellHttpsTransport("https://bell.example.invalid", {
            HttpsFixture(it, 202).also { f -> conn = f }
        }) { "synthetic.bearer" })
        assertEquals(202, client.send("pair-a", "req-2", "task.completed", "YWJj").httpStatus)
        assertEquals("https://bell.example.invalid/v1/events", conn.url.toString())
        assertEquals("Bearer synthetic.bearer", conn.getRequestProperty("Authorization"))
        assertEquals("application/json; charset=utf-8", conn.getRequestProperty("Content-Type"))
        assertEquals("POST", conn.requestMethod)
        assertTrue(conn.sent.toString("UTF-8").contains("\"d\":\"YWJj\""))
        assertTrue(conn.disconnected)
    }

    @Test fun redirectNeverOpensAnUnapprovedHost() {
        var opens = 0
        lateinit var conn: HttpsFixture
        val client = WkSigBellClient(WkSigBellHttpsTransport("https://bell.example.invalid", {
            opens++
            HttpsFixture(it, 302).also { f ->
                f.headers = mapOf("Location" to "https://unapproved.example.invalid")
                conn = f
            }
        }) { "synthetic" })
        assertEquals("unexpected_redirect", assertThrows(BellTransportException::class.java) {
            client.recipients()
        }.code)
        assertEquals(1, opens)
        assertFalse(conn.instanceFollowRedirects)
        assertTrue(conn.disconnected)
    }

    @Test fun forbidsOversizedResponsesEvenWithoutContentLength() {
        val t = WkSigBellHttpsTransport("https://bell.example.invalid", {
            HttpsFixture(it, 200).apply { bytes = ByteArray(2 * 1024 * 1024 + 1) }
        }) { "synthetic" }
        assertEquals("response_too_large", assertThrows(BellTransportException::class.java) {
            WkSigBellClient(t).receive()
        }.code)
    }

    @Test fun authenticatedErrorKeepsStatusButNetworkErrorsAreSanitized() {
        val limited = WkSigBellClient(WkSigBellHttpsTransport("https://bell.example.invalid", {
            HttpsFixture(it, 429).apply {
                headers = mapOf("Retry-After" to "19")
                bytes = """{"error":"rate_limited"}""".toByteArray()
            }
        }) { "synthetic" }).receive()
        assertEquals(429, limited.httpStatus)
        assertEquals(19, limited.retryAfterSeconds)
        val broken = WkSigBellClient(WkSigBellHttpsTransport("https://bell.example.invalid", {
            throw IOException("internal network detail")
        }) { "synthetic" })
        val e = assertThrows(BellTransportException::class.java) { broken.receive() }
        assertEquals("transport_unavailable", e.message)
        assertNull(e.cause)
    }
    @Test fun connectsStreamOnlyAtAuthenticatedFixedPathAndRejectsWrongTypeOrRedirect() {
        val calls = mutableListOf<HttpsFixture>()
        var status = 200
        var mime = "text/event-stream; charset=utf-8"
        val transport = WkSigBellHttpsTransport("https://bell.example.invalid", { url ->
            HttpsFixture(url, status).apply {
                calls += this
                headers = mapOf("Content-Type" to mime, "Retry-After" to "41")
                bytes = ": keepalive\n\n".toByteArray()
            }
        }) { "synthetic.bearer" }
        transport.stream { assertNull(WkSigBellSseHints(it).next()) }
        with(calls.single()) {
            assertEquals("https://bell.example.invalid/v1/stream", url.toString())
            assertEquals("Bearer synthetic.bearer", getRequestProperty("Authorization"))
            assertEquals("text/event-stream", getRequestProperty("Accept"))
            assertFalse(instanceFollowRedirects)
            assertTrue(disconnected)
        }
        mime = "application/json"
        assertEquals("invalid_stream_type", assertThrows(BellTransportException::class.java) {
            transport.stream { fail() }
        }.code)
        status = 302
        assertEquals("unexpected_redirect", assertThrows(BellTransportException::class.java) {
            transport.stream { fail() }
        }.code)
        status = 429
        assertEquals(41, assertThrows(BellTransportException::class.java) {
            transport.stream { fail() }
        }.retryAfterSeconds)
        assertTrue(calls.all { it.disconnected && it.url.host == "bell.example.invalid" })
    }

}

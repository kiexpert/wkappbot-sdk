package kr.kivilab.appbot.bell

import org.junit.Assert.*
import org.junit.Test

class WkSigBellClientTest {
    private val observed = mutableListOf<BellCall>()
    private val client = WkSigBellClient { call ->
        observed += call
        BellReply(if (call.path == "/v1/events") 202 else 200, "{}")
    }

    @Test fun listsRecipientsAndFetchDoesNotAcknowledge() {
        client.recipients()
        client.receive(0, "phone-sse")
        assertEquals(listOf("GET /v1/recipients", "GET /v1/inbox?cursor=0&wake=phone-sse"),
            observed.map { "${it.method} ${it.path}" })
    }

    @Test fun sendCarriesCiphertextAndExplicitRetryKeyWithoutSenderClaims() {
        val cipher = "Zm9vYmFyLWV4YW1wbGUtY2lwaGVydGV4dA"
        assertEquals(202, client.send("pairing-2", "req-1", "task.completed", cipher).httpStatus)
        client.send("pairing-2", "req-1", "task.completed", cipher)
        assertEquals(2, observed.size)
        val expected = """{"version":1,"requestId":"req-1","to":{"pairingId":"pairing-2"},"kind":"task.completed","message":{"d":"$cipher"}}"""
        assertTrue(observed.all { it.method == "POST" && it.path == "/v1/events" && it.json == expected })
    }

    @Test fun statusAndAckAreDifferentRequests() {
        client.status("event-1")
        client.acknowledge("event-1")
        assertEquals(listOf("GET /v1/events/event-1", "POST /v1/events/event-1/ack"),
            observed.map { "${it.method} ${it.path}" })
    }

    @Test fun rejectsBadFieldsBeforeTransport() {
        assertThrows(IllegalArgumentException::class.java) { client.receive(-1) }
        assertThrows(IllegalArgumentException::class.java) { client.receive(wakeTargetId = "https://example.invalid") }
        assertThrows(IllegalArgumentException::class.java) { client.status("../bad") }
        assertThrows(IllegalArgumentException::class.java) { client.acknowledge("event/other") }
        assertThrows(IllegalArgumentException::class.java) { client.send("other", "a\"b", "task.completed", "abc") }
        assertThrows(IllegalArgumentException::class.java) { client.send("other", "a", "bad kind", "abc") }
        assertThrows(IllegalArgumentException::class.java) { client.send("other", "a", "task.completed", "abc+") }
        assertThrows(IllegalArgumentException::class.java) { client.send("other", "a", "task.completed", "a".repeat(16385)) }
        assertTrue(observed.isEmpty())
    }

    @Test fun httpsOriginRejectsUrlsAndCredentialsFromHint() {
        for (url in listOf("http://example.invalid", "https://u@example.invalid",
            "https://example.invalid/v1", "https://example.invalid#token",
            "https://example.invalid?token=bad", "https://example.invalid:444", "https://")) {
            assertThrows(IllegalArgumentException::class.java) { WkSigBellHttpsTransport(url) { "fixture" } }
        }
    }

    @Test fun invalidBearerFailsWithoutOpeningConnection() {
        val t = WkSigBellHttpsTransport("https://example.invalid") { "bad\r\nHeader" }
        val e = assertThrows(BellTransportException::class.java) { t.request(BellCall("GET", "/v1/recipients")) }
        assertEquals("pairing_required", e.code)
    }

    @Test fun rateLimitAndErrorDoNotCauseAutomaticRetries() {
        var calls = 0
        val limited = WkSigBellClient { calls++; BellReply(429, """{"error":"rate_limited"}""", 12) }
        val r = limited.receive()
        assertEquals(429, r.httpStatus)
        assertEquals(12, r.retryAfterSeconds)
        assertEquals(1, calls)
    }
}

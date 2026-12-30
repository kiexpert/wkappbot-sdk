package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The request bytes are the ones gh sends over `http_unix_socket`. */
class ExecGhGatewayTest {
    private val token = "gho_" + "r".repeat(36)

    private fun exchange(raw: String, answer: (ExecGhGateway.Request) -> ExecGhGateway.Response =
        { ExecGhGateway.Response(200, "OK", listOf("Content-Type" to "application/json", "Transfer-Encoding" to "chunked"), "{}".byteInputStream()) })
        : Pair<List<ExecGhGateway.Request>, Pair<String, ByteArray>> {
        val seen = ArrayList<ExecGhGateway.Request>()
        var body = ByteArray(0)
        val out = ByteArrayOutputStream()
        ExecGhGateway.exchange(raw.replace("\n", "\r\n").byteInputStream(), out, token) { r ->
            seen.add(r); body = r.body?.readBytes() ?: ByteArray(0); answer(r)
        }
        return seen to (out.toString("ISO-8859-1") to body)
    }

    private fun values(r: ExecGhGateway.Request, name: String) = r.headers.filter { it.first.equals(name, true) }.map { it.second }

    @Test fun theSignInReplacesThePlaceholderForGithubsHostsOnly() {
        val (seen, got) = exchange("PATCH /repos/o/r HTTP/1.1\nHost: api.github.com\nContent-Length: 12\nAuthorization: token placeholder\nConnection: close\n\n{\"name\":\"x\"}")
        val r = seen.single()
        assertEquals(listOf("PATCH", "api.github.com", "/repos/o/r"), listOf(r.method, r.host, r.path))
        assertEquals(listOf("token $token"), values(r, "Authorization"))
        assertEquals("{\"name\":\"x\"}", String(got.second))
        assertTrue(got.first, got.first.startsWith("HTTP/1.1 200 OK\r\n") && got.first.endsWith("Connection: close\r\n\r\n{}"))
        assertFalse(got.first, "chunked" in got.first || token in got.first)
        for (host in listOf("objects.githubusercontent.com", "api.github.com.example.org", "github.com"))
            assertEquals(host, emptyList<String>(), values(exchange("GET /x HTTP/1.1\nHost: $host\nAuthorization: token placeholder\n\n").first.single(), "Authorization"))
    }

    @Test fun aChunkedBodyArrivesWholeAndARefusedRequestIsNeverSent() {
        val (_, got) = exchange("POST /graphql HTTP/1.1\nHost: api.github.com\nTransfer-Encoding: chunked\n\n3\nabc\n2\nde\n0\n\n")
        assertEquals("abcde", String(got.second))
        for (raw in listOf("GET http://evil/x HTTP/1.1\nHost: api.github.com\n\n", "GET /x HTTP/1.1\nHost: user@api.github.com\n\n",
            "GET /x HTTP/1.1\nHost: api.github.com:8080\n\n", "CONNECT /x HTTP/1.1\nHost: api.github.com\n\n", "GET /x HTTP/1.1\n\n")) {
            val (seen, answer) = exchange(raw)
            assertTrue(raw, seen.isEmpty() && answer.first.startsWith("HTTP/1.1 400"))
        }
        val failed = exchange("GET /x HTTP/1.1\nHost: api.github.com\n\n") { throw IOException("secret detail") }.second.first
        assertTrue(failed, failed.startsWith("HTTP/1.1 502") && "secret detail" !in failed)
    }

    @Test fun ghNeverHoldsTheSignInAndOnlyItsOwnProcessIsAnswered() {
        fun source(name: String) = java.io.File("src/main/java/kr/kivilab/appbot/$name").readText()
        val launch = source("ShellTool.kt")
        assertTrue("ghEnvironment(base, ghToken?.let { ExecGhAuth.PLACEHOLDER })" in launch)
        assertTrue("socket?.expect(ShellProcess.pidOf(" in launch)
        assertTrue("peer.pid != child" in source("ExecGhSocket.kt"))
    }
}

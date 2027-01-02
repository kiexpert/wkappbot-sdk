package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The request bytes are the ones gh sends over `http_unix_socket`. */
class ExecGhGatewayTest {
    private val token = "gho_" + "r".repeat(36)

    private fun exchange(raw: String, readOnly: Boolean = false, answer: (ExecGhGateway.Request) -> ExecGhGateway.Response =
        { ExecGhGateway.Response(200, "OK", listOf("Content-Type" to "application/json", "Transfer-Encoding" to "chunked"), "{}".byteInputStream()) })
        : Pair<List<ExecGhGateway.Request>, Pair<String, ByteArray>> {
        val seen = ArrayList<ExecGhGateway.Request>()
        var body = ByteArray(0)
        val out = ByteArrayOutputStream()
        ExecGhGateway.exchange(raw.replace("\n", "\r\n").byteInputStream(), out, token, readOnly) { r ->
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
        for (host in listOf("objects.githubusercontent.com", "api.github.com.example.org", "github.com")) {
            val sent = exchange("GET /x HTTP/1.1\nHost: $host\nAuthorization: token placeholder\n\n", readOnly = true).first.single()
            assertEquals(host, emptyList<String>(), values(sent, "Authorization"))
        }
    }

    /** `gh event listen` reads a stream that stays open: what has arrived goes to gh before the body ends. */
    @Test fun anOpenEventStreamIsPassedOnAsItArrives() {
        val out = ByteArrayOutputStream()
        var seenBeforeTheNextRead = false
        val body = object : java.io.InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (reads++ > 0) { seenBeforeTheNextRead = "data: 1\n\n" in out.toString("ISO-8859-1"); return -1 }
                val first = "data: 1\n\n".toByteArray()
                first.copyInto(b, off)
                return first.size
            }
        }
        val raw = "GET /event-subscriptions/1/events HTTP/1.1\r\nHost: api.github.com\r\nAccept: text/event-stream\r\n\r\n"
        ExecGhGateway.exchange(raw.byteInputStream(), out, token, false) {
            ExecGhGateway.Response(200, "OK", listOf("Content-Type" to "text/event-stream"), body)
        }
        assertTrue(seenBeforeTheNextRead)
    }

    @Test fun aRedirectIsSignedAtTheApiAndUnsignedAtTheSecondHost() {
        val first = exchange("GET /repos/o/r/actions/runs/1/logs HTTP/1.1\nHost: api.github.com\n\n", readOnly = true) {
            ExecGhGateway.Response(302, "Found", listOf("Location" to "https://store.example.net/log?sig=1"), null)
        }
        assertEquals(listOf("token $token"), values(first.first.single(), "Authorization"))
        assertTrue(first.second.first, "Location: https://store.example.net/log?sig=1" in first.second.first)
        val second = exchange("GET /log?sig=1 HTTP/1.1\nHost: store.example.net\nAuthorization: token placeholder\n\n", readOnly = true)
        assertEquals(emptyList<String>(), values(second.first.single(), "Authorization"))
    }

    @Test fun aMethodOverrideIsDroppedAndAMutationIsReadByItsNameAlone() {
        val sent = exchange("POST /repos/o/r/issues HTTP/1.1\nHost: api.github.com\nX-HTTP-Method-Override: DELETE\n" +
            "X-Method-Override: DELETE\nx-http-method: DELETE\nContent-Length: 2\n\n{}").first.single()
        assertTrue(sent.headers.toString(), sent.headers.none { "method" in it.first.lowercase() })
        fun graphql(body: String, path: String = "/graphql") =
            exchange("POST $path HTTP/1.1\nHost: api.github.com\nContent-Length: ${body.length}\n\n$body")
        for (body in listOf("{\"query\":\"mutation{deleteRef #x\\n(input:{refId:1}){clientMutationId}}\"}",
            "{\"query\":\"mutation{updateRefs #x\\n(input:{}){clientMutationId}}\"}"))
            assertTrue(body, graphql(body).first.isEmpty())
        assertTrue(graphql("{\"query\":\"mutation{deleteRef(input:{}){id}}\"}", "//graphql").first.isEmpty())
        // Two keys of one name: whatever goes out holds one of them, the one that was judged.
        val twice = graphql("{\"query\":\"mutation{deleteRef(input:{}){id}}\",\"query\":\"query{viewer{login}}\"}")
        assertTrue(twice.first.isEmpty() || String(twice.second.second).split("\"query\":").size == 2)
    }

    @Test fun theRealMethodAndPathAreJudgedAtTheSocket() {
        fun json(method: String, path: String, body: String) =
            "$method $path HTTP/1.1\nHost: api.github.com\nContent-Length: ${body.length}\n\n$body"
        for (raw in listOf("DELETE /repos/o/r HTTP/1.1\nHost: api.github.com\n\n",
            json("PATCH", "/repos/o/r/git/refs/heads/main", "{\"sha\":\"a\",\"force\":true}"),
            json("PATCH", "/repos/o/r/git/refs/heads%2Fmain", "{\"force\":\"true\"}"),
            json("POST", "/graphql", "{\"query\":\"mutation{deleteRef(input:{refId:1}){id}}\"}"),
            json("POST", "/graphql", "not json"))) {
            val (seen, answer) = exchange(raw)
            assertTrue(raw, seen.isEmpty() && answer.first.startsWith("HTTP/1.1 403"))
        }
        for (raw in listOf(json("POST", "/graphql", "{\"query\":\"mutation{createPullRequest(input:{}){clientMutationId}}\"}"),
            json("PATCH", "/repos/o/r/git/refs/heads/x", "{\"sha\":\"a\",\"force\":false}"),
            json("PUT", "/repos/o/r/pulls/1/merge", "{}"))) {
            val (seen, got) = exchange(raw)
            assertEquals(raw, 1, seen.size)
            val sent = String(got.second)
            // A judged body goes out written again from what was judged; its keys may come in another order.
            assertEquals(raw, org.json.JSONObject(raw.substringAfter("\n\n")).toString().length, sent.length)
            for (key in org.json.JSONObject(sent).keys()) assertEquals(raw, org.json.JSONObject(raw.substringAfter("\n\n"))[key], org.json.JSONObject(sent)[key])
        }
    }

    @Test fun aReadingCommandSignsReadsOnly() {
        fun sent(method: String, path: String, body: String = ""): Boolean {
            val (seen, answer) = exchange("$method $path HTTP/1.1\nHost: api.github.com\nContent-Length: ${body.length}\n\n$body", readOnly = true)
            if (seen.isEmpty()) assertTrue(answer.first, answer.first.startsWith("HTTP/1.1 403"))
            return seen.isNotEmpty()
        }
        assertTrue(sent("GET", "/user"))
        assertTrue(sent("HEAD", "/repos/o/r"))
        assertTrue(sent("POST", "/graphql", "{\"query\":\"query{viewer{login}}\"}"))
        assertFalse(sent("POST", "/graphql", "{\"query\":\"mutation{createIssue(input:{}){clientMutationId}}\"}"))
        assertFalse(sent("POST", "/graphql"))
        assertFalse(sent("POST", "/repos/o/r/issues", "{}"))
        assertFalse(sent("PUT", "/repos/o/r/pulls/1/merge", "{}"))
        assertFalse(sent("PATCH", "/repos/o/r", "{}"))
    }

    @Test fun aQueryOnAJudgedPathAndDotSegmentsAreNotSent() {
        fun sent(method: String, path: String, body: String = "") =
            exchange("$method $path HTTP/1.1\nHost: api.github.com\nContent-Length: ${body.length}\n\n$body").first.isNotEmpty()
        assertFalse(sent("PATCH", "/repos/o/r/git/refs/heads/x?force=true&sha=a"))
        assertFalse(sent("PATCH", "/repos/o/r/git/refs/heads/x?force=true", "{\"sha\":\"a\"}"))
        assertFalse(sent("POST", "/graphql?query=x", "{\"query\":\"query{viewer{login}}\"}"))
        for (path in listOf("/repos/o/r/./git/refs/heads/x", "/repos/o/r/x/../git/refs/heads/x", "/repos/o/r/x/%2e%2E/git",
            "/repos/o/r/%2E/x", "/repos/o/r/x%2F..%2Fy", "/..")) assertFalse(path, sent("GET", path))
        assertTrue(sent("GET", "/repos/o/r/git/refs/heads?per_page=5"))
        assertTrue(sent("GET", "/repos/o/r/compare/a...b"))
    }

    @Test fun neitherTheEnvironmentNorTheConfigHoldsTheSignIn() {
        val env = ExecGhAuth.ghEnvironment(mapOf("PATH" to "/x"), ExecGhAuth.PLACEHOLDER)
        assertFalse(env.values.any { it == token })
        val root = java.nio.file.Files.createTempDirectory("gh").toFile().also { java.io.File(it, "config").mkdirs() }
        ExecGhHome.point(root, "/tmp/gh.sock")
        val config = java.io.File(root, "config/config.yml").readText()
        assertEquals("version: \"1\"\nhttp_unix_socket: \"/tmp/gh.sock\"\n", config)
        assertNotNull(ExecGhAuth.argsRefusal(listOf("auth", "token")))
    }

    @Test fun aChunkedBodyArrivesWholeAndARefusedRequestIsNeverSent() {
        val (_, got) = exchange("POST /repos/o/r/releases HTTP/1.1\nHost: api.github.com\nTransfer-Encoding: chunked\n\n3\nabc\n2\nde\n0\n\n")
        assertEquals("abcde", String(got.second))
        for (raw in listOf("GET http://evil/x HTTP/1.1\nHost: api.github.com\n\n", "GET /x HTTP/1.1\nHost: user@api.github.com\n\n",
            "GET /x HTTP/1.1\nHost: api.github.com:8080\n\n", "CONNECT /x HTTP/1.1\nHost: api.github.com\n\n", "GET /x HTTP/1.1\n\n")) {
            val (seen, answer) = exchange(raw)
            assertTrue(raw, seen.isEmpty() && answer.first.startsWith("HTTP/1.1 400"))
        }
        val failed = exchange("GET /x HTTP/1.1\nHost: api.github.com\n\n", answer = {
            throw java.net.ConnectException("Failed to connect to api.github.com/192.0.2.1:443 for https://h/x?sig=signed-part")
        }).second.first
        // The reason is told (class, host, address); a URL in it, which may carry a signed query, and the sign-in are not.
        assertTrue(failed, failed.startsWith("HTTP/1.1 502") && "ConnectException" in failed && "192.0.2.1:443" in failed)
        assertFalse(failed, "signed-part" in failed || token in failed)
    }

    @Test fun anAnswerBodyThatBreaksIsAnsweredWithABadGatewayNotASocketError() {
        val out = ByteArrayOutputStream()
        val broken = object : java.io.InputStream() {
            var calls = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (calls++ == 0) { val first = "{\"a\":".toByteArray(); first.copyInto(b, off); return first.size }
                throw IOException("connection reset by peer")
            }
        }
        val raw = "GET /repos/o/r HTTP/1.1\r\nHost: api.github.com\r\n\r\n"
        ExecGhGateway.exchange(raw.byteInputStream(), out, token, true) {
            ExecGhGateway.Response(200, "OK", listOf("Content-Type" to "application/json"), broken)
        }
        val answer = out.toString("ISO-8859-1")
        assertTrue(answer, answer.startsWith("HTTP/1.1 502 Bad Gateway\r\n"))
        assertTrue(answer, "AppBot could not reach api.github.com" in answer && "connection reset by peer" in answer)
        assertFalse(answer, "HTTP/1.1 200" in answer || token in answer || "{\"a\":" in answer.substringAfter("\r\n\r\n"))
    }

    @Test fun aGetIsSentAgainOnceOnAConnectionFailureButAWriteIsNot() {
        val seen = ArrayList<String>()
        val out = ByteArrayOutputStream()
        val raw = "GET /user HTTP/1.1\r\nHost: api.github.com\r\n\r\n"
        ExecGhGateway.exchange(raw.byteInputStream(), out, token, true) {
            seen += it.method
            if (seen.size == 1) throw java.net.ConnectException("Failed to connect")
            ExecGhGateway.Response(200, "OK", listOf("Content-Type" to "application/json"), "{\"login\":\"x\"}".byteInputStream())
        }
        assertEquals(listOf("GET", "GET"), seen)
        assertTrue(out.toString("ISO-8859-1").startsWith("HTTP/1.1 200 OK\r\n"))
        val posts = ArrayList<String>()
        val out2 = ByteArrayOutputStream()
        val write = "POST /repos/o/r/issues HTTP/1.1\r\nHost: api.github.com\r\nContent-Length: 2\r\n\r\n{}"
        ExecGhGateway.exchange(write.byteInputStream(), out2, token, false) {
            posts += it.method
            throw java.net.ConnectException("Failed to connect")
        }
        assertEquals(listOf("POST"), posts)
        assertTrue(out2.toString("ISO-8859-1").startsWith("HTTP/1.1 502 Bad Gateway\r\n"))
    }

    @Test fun ghNeverHoldsTheSignInAndOnlyItsOwnProcessIsAnswered() {
        fun source(name: String) = java.io.File("src/main/java/kr/kivilab/appbot/$name").readText()
        val launch = source("ShellTool.kt")
        assertTrue("ghEnvironment(base, ghToken?.let { ExecGhAuth.PLACEHOLDER })" in launch)
        assertTrue("socket?.expect(ShellProcess.pidOf(" in launch)
        assertTrue("peer.pid != child" in source("ExecGhSocket.kt"))
    }
}

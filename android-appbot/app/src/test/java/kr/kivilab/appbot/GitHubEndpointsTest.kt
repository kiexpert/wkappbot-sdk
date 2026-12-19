package kr.kivilab.appbot

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class GitHubEndpointsTest {
    @Test fun aReleaseBuildNeverFollowsAnOverride() {
        val e = GitHubEndpoints.resolve(debuggable = false, override = "http://127.0.0.1:8099")
        println("release endpoints with an override present = $e")
        assertEquals(GitHubEndpoints.DEFAULT, e)
        assertEquals("https://github.com", e.web); assertEquals("https://api.github.com", e.api)
    }

    @Test fun aDebugBuildAcceptsOnlyABareLoopbackOrigin() {
        assertEquals(GitHubEndpoints("http://127.0.0.1:8099", "http://127.0.0.1:8099"), GitHubEndpoints.resolve(true, "http://127.0.0.1:8099/\n"))
        assertEquals("http://localhost:9001/login/device", GitHubEndpoints.resolve(true, "http://localhost:9001").verifyUrl)
        for (bad in listOf("https://evil.example", "http://evil.example:80", "http://127.0.0.1.evil.example:80", "http://127.0.0.1", "http://127.0.0.1:80/x", "file:///x", "", "http://user@127.0.0.1:80"))
            assertEquals("must fall back for '$bad'", GitHubEndpoints.DEFAULT, GitHubEndpoints.resolve(true, bad))
        assertEquals(GitHubEndpoints.DEFAULT, GitHubEndpoints.resolve(true, null))
    }

    /** The real OkHttp request path against a fake GitHub on loopback: device code, one pending poll, the grant, then the installation and repository lists. */
    @Test fun theFullDeviceFlowRunsAgainstAFakeGitHub() {
        val polls = AtomicInteger(); val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        fun reply(ex: com.sun.net.httpserver.HttpExchange, body: String) {
            seen += ex.requestURI.path; val b = body.toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.createContext("/login/device/code") { reply(it, """{"device_code":"${"d".repeat(40)}","user_code":"ABCD-1234","verification_uri":"$base/login/device","expires_in":900,"interval":5}""") }
        server.createContext("/login/oauth/access_token") {
            if (polls.getAndIncrement() == 0) reply(it, """{"error":"authorization_pending"}""")
            else reply(it, """{"access_token":"ghu_${"a".repeat(36)}","expires_in":28800,"token_type":"bearer","scope":""}""")
        }
        server.createContext("/user/installations/22/repositories") {
            reply(it, """{"total_count":1,"repositories":[{"id":33,"full_name":"owner/repo-33","default_branch":"main","archived":false,"disabled":false,"permissions":{"push":true}}]}""")
        }
        server.createContext("/user/installations") {
            reply(it, """{"total_count":1,"installations":[{"id":22,"app_id":11,"repository_selection":"selected","suspended_at":null,"permissions":{"contents":"write","metadata":"read"}}]}""")
        }
        server.start()
        try {
            val endpoints = GitHubEndpoints.resolve(true, base)
            val api = GitHubOwnerAuth(requireNotNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33")), endpoints)
            val challenge = api.start()
            assertEquals("ABCD-1234", challenge.code)
            assertEquals(GitHubOwnerAuth.Poll.Pending, api.poll(challenge))
            val granted = api.poll(challenge) as GitHubOwnerAuth.Poll.Granted
            assertEquals(listOf(GitHubOwnerAuth.Repo(33, "owner/repo-33")), api.repositories(granted.session))
            println("fake GitHub device flow over loopback: ${seen.distinct()}")
            assertTrue(seen.containsAll(listOf("/login/device/code", "/login/oauth/access_token", "/user/installations", "/user/installations/22/repositories")))
        } finally { server.stop(0) }
    }

    @Test fun aVerificationAddressOutsideTheConfiguredEndpointIsRefused() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/login/device/code") {
            val b = """{"device_code":"${"d".repeat(40)}","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""".toByteArray()
            it.sendResponseHeaders(200, b.size.toLong()); it.responseBody.use { o -> o.write(b) }
        }
        server.start()
        try {
            val api = GitHubOwnerAuth(requireNotNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33")),
                GitHubEndpoints.resolve(true, "http://127.0.0.1:${server.address.port}"))
            assertTrue(runCatching { api.start() }.isFailure)
        } finally { server.stop(0) }
    }
}

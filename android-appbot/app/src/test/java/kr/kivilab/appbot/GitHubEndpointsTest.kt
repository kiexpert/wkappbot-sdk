package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicInteger


/** A one-request-per-connection loopback HTTP server: routes by request path, answers 200 JSON. No dependencies. */
private class FakeHttp(private val routes: (String) -> String?) {
    private val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    private val loop = thread(isDaemon = true) {
        while (!socket.isClosed) {
            val c = runCatching { socket.accept() }.getOrNull() ?: break
            runCatching {
                c.use {
                    val r = it.getInputStream().bufferedReader()
                    val path = (r.readLine() ?: "").split(' ').getOrElse(1) { "" }.substringBefore('?')
                    while (true) { val h = r.readLine() ?: break; if (h.isEmpty()) break }
                    val body = routes(path)
                    val out = (body ?: "{}").toByteArray()
                    it.getOutputStream().write(("HTTP/1.1 ${if (body == null) 404 else 200} X\r\nContent-Type: application/json\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n").toByteArray() + out)
                }
            }
        }
    }
    fun stop() { runCatching { socket.close() } }
}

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
        val polls = java.util.concurrent.atomic.AtomicInteger(); val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        lateinit var base: String
        val server = FakeHttp { path ->
            seen += path
            when (path) {
                "/login/device/code" -> """{"device_code":"${"d".repeat(40)}","user_code":"ABCD-1234","verification_uri":"$base/login/device","expires_in":900,"interval":5}"""
                "/login/oauth/access_token" -> if (polls.getAndIncrement() == 0) """{"error":"authorization_pending"}"""
                    else """{"access_token":"ghu_${"a".repeat(36)}","expires_in":28800,"token_type":"bearer","scope":""}"""
                "/user/installations/22/repositories" -> """{"total_count":1,"repositories":[{"id":33,"full_name":"owner/repo-33","default_branch":"main","archived":false,"disabled":false,"permissions":{"push":true}}]}"""
                "/user/installations" -> """{"total_count":1,"installations":[{"id":22,"app_id":11,"repository_selection":"selected","suspended_at":null,"permissions":{"contents":"write","metadata":"read"}}]}"""
                else -> null
            }
        }
        base = "http://127.0.0.1:${server.port}"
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
        } finally { server.stop() }
    }

    @Test fun aVerificationAddressOutsideTheConfiguredEndpointIsRefused() {
        val server = FakeHttp { """{"device_code":"${"d".repeat(40)}","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""" }
        try {
            val api = GitHubOwnerAuth(requireNotNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33")),
                GitHubEndpoints.resolve(true, "http://127.0.0.1:${server.port}"))
            assertTrue(runCatching { api.start() }.isFailure)
        } finally { server.stop() }
    }
}

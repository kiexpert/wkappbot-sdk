package kr.kivilab.appbot

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** A stand-in for the release host: each path answers what the test queued, the last answer repeating. */
class UpdateMetadataTest {
    private class Reply(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap())
    private val replies = HashMap<String, ArrayDeque<Reply>>()
    private val hits = ArrayList<String>()
    private val server = ServerSocket(0)
    private val serving = thread {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            socket.use {
                val input = it.getInputStream().bufferedReader()
                val path = input.readLine()?.split(" ")?.getOrNull(1) ?: return@use
                while (!input.readLine().isNullOrEmpty()) Unit
                synchronized(hits) { hits.add(path) }
                val queue = replies[path]
                val r = if (queue == null) Reply(404) else if (queue.size > 1) queue.removeFirst() else queue.first()
                val bytes = r.body.toByteArray()
                val head = "HTTP/1.1 ${r.code} X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n" +
                    r.headers.entries.joinToString("") { (k, v) -> "$k: $v\r\n" } + "\r\n"
                it.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
            }
        }
    }
    private val base = "http://127.0.0.1:${server.localPort}"
    private val root = "$base/dl/"
    private val name = "appbot-debug-version.json"
    private fun answer(path: String, vararg r: Reply) { replies[path] = ArrayDeque(r.toList()) }
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun file(code: Int = 1771, apk: String = "apk-1771") =
        """{"versionCode":$code,"versionName":"7.14.0.$code","sha256":"${sha(apk)}","url":"${root}appbot-debug.apk"}"""
    private fun assets() = Reply(200, """{"assets":[{"name":"$name","browser_download_url":"$root$name"}]}""")
    private fun read() = UpdateMetadata.read(root, "$base/api", name) { it.host == "127.0.0.1" }
    private fun failure() = assertThrows(Exception::class.java) { read() }.message.orEmpty()

    @After fun stop() { server.close(); serving.join(2_000) }

    @Test fun aGoodFileNeedsNoApi() {
        answer("/dl/$name", Reply(200, file()))
        assertEquals(1771, read().getLong("versionCode"))
        assertEquals(listOf("/dl/$name"), hits)
    }

    @Test fun anExhaustedApiDoesNotMatterWhenTheFileIsGood() {
        answer("/api", Reply(403, "{}", mapOf("x-ratelimit-remaining" to "0")))
        answer("/dl/$name", Reply(302, headers = mapOf("Location" to "$base/asset")))
        answer("/asset", Reply(200, file()))
        assertEquals(1771, read().getLong("versionCode"))
        assertFalse("/api" in hits)
    }

    @Test fun aMissingFileIsAskedForThroughTheApi() {
        answer("/dl/$name", Reply(404), Reply(200, file()))
        answer("/api", assets())
        assertEquals(1771, read().getLong("versionCode"))
        assertEquals(listOf("/dl/$name", "/api", "/dl/$name"), hits)
    }

    @Test fun anUnreadableFileIsAskedForThroughTheApi() {
        answer("/dl/$name", Reply(200, """{"versionCode":1771}"""), Reply(200, file()))
        answer("/api", assets())
        assertEquals(1771, read().getLong("versionCode"))
        assertTrue("/api" in hits)
    }

    @Test fun aRedirectToAnotherHostIsNotFollowed() {
        answer("/dl/$name", Reply(302, headers = mapOf("Location" to "http://localhost:${server.localPort}/asset")))
        answer("/asset", Reply(200, file()))
        answer("/api", assets())
        assertTrue(failure().isNotEmpty())
        assertFalse("/asset" in hits)
    }

    @Test fun aRateLimitSaysWhenToRetry() {
        answer("/api", Reply(403, "{}", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "1798502400")))
        assertTrue(failure(), failure().startsWith("rate limited, retry after 2026-12-29T00:00:00Z"))
        answer("/api", Reply(429, "{}", mapOf("Retry-After" to "90")))
        assertTrue(failure(), failure().startsWith("rate limited, retry after "))
        answer("/api", Reply(403, "{}"))
        assertTrue(failure(), failure().endsWith("HTTP 403"))
    }

    @Test fun onlyGithubHostsOverHttps() {
        for (ok in listOf("https://github.com/a", "https://objects.githubusercontent.com/a", "https://release-assets.githubusercontent.com/a"))
            assertTrue(ok, UpdateMetadata.githubOnly(URL(ok)))
        for (no in listOf("http://github.com/a", "https://github.com.example.com/a", "https://raw.githubusercontent.com/a"))
            assertFalse(no, UpdateMetadata.githubOnly(URL(no)))
    }

    @Test fun aWrongChecksumIsRefused() {
        answer("/dl/$name", Reply(200, file(apk = "apk-1771")))
        answer("/dl/appbot-debug.apk", Reply(200, "tampered"))
        val published = read().getString("sha256")
        assertThrows(IllegalStateException::class.java) { UpdateMetadata.checkDigest(sha("tampered"), published) }
    }

    @Test fun aHalfPublishedReleaseEndsInRetry() {
        // the APK of the next build is already up, the version file still names the one before
        answer("/dl/$name", Reply(200, file(code = 1771, apk = "apk-1771")))
        answer("/dl/appbot-debug.apk", Reply(200, "apk-1772"))
        val published = read().getString("sha256")
        val got = sha(URL("${root}appbot-debug.apk").readText())
        val e = assertThrows(IllegalStateException::class.java) { UpdateMetadata.checkDigest(got, published) }
        assertTrue(e.message!!.contains("published_build_not_visible_yet_retry"))
        UpdateMetadata.checkDigest(published, published)
    }
}

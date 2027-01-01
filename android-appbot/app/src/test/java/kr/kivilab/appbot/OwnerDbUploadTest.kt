package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerDbUpload.End
import kr.kivilab.appbot.OwnerDbUpload.Reply
import okhttp3.RequestBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Base64

/** The send against a small stand-in for GitHub's Git database calls. */
class OwnerDbUploadTest {
    private val repo = "owner/papers"
    private val file = File.createTempFile("owner-db-upload", ".db").also { f -> f.writeBytes(ByteArray(100_001) { (it * 31).toByte() }) }
    @After fun tearDown() { file.delete() }

    private val tree = "b".repeat(40)
    private val commit = "c".repeat(40)
    private val old = "d".repeat(40)
    private val closed = """{"full_name":"$repo","private":true,"visibility":"private","default_branch":"main"}"""

    private inner class Hub(val about: Reply, val head: String? = null, val fail: (String) -> Int? = { null }) : OwnerDbUpload.Api {
        val calls = mutableListOf<String>()
        val bodies = mutableMapOf<String, JSONObject>()
        override fun call(method: String, route: String, body: RequestBody?): Reply {
            val name = "$method ${route.removePrefix("/repos/$repo")}"
            calls += name
            if (body != null) {
                val sent = Buffer().also(body::writeTo)
                assertEquals(body.contentLength(), sent.size)
                bodies[name] = JSONObject(sent.readUtf8())
            }
            fail(name)?.let { return Reply(it, JSONObject()) }
            fun sha(value: String) = Reply(201, JSONObject().put("sha", value))
            fun ref(status: Int, value: String) = Reply(status, JSONObject("""{"ref":"$REF","object":{"sha":"$value"}}"""))
            return when (name) {
                "GET " -> about
                "GET /git/ref/heads/hush-phone-db" -> head?.let { ref(200, it) } ?: Reply(404, null)
                "POST /git/blobs" -> sha(OwnerDbUpload.blobSha(file))
                "POST /git/trees" -> sha(tree)
                "POST /git/commits" -> sha(commit)
                "POST /git/refs" -> ref(201, commit)
                "PATCH /git/refs/heads/hush-phone-db" -> ref(200, commit)
                else -> error("unexpected call $name")
            }
        }
    }
    private fun hub(about: String = closed, head: String? = null, fail: (String) -> Int? = { null }) =
        Hub(Reply(200, JSONObject(about)), head, fail)

    @Test fun theFirstSendMakesTheBranchWithOnlyThisFile() {
        val hub = hub()
        assertEquals(End.SENT, OwnerDbUpload.send(repo, file, hub))
        assertEquals("GET ", hub.calls.first()) // the repository is asked before anything is sent
        val blob = hub.bodies.getValue("POST /git/blobs")
        assertEquals("base64", blob.getString("encoding"))
        assertArrayEquals(file.readBytes(), Base64.getDecoder().decode(blob.getString("content")))
        val entries = hub.bodies.getValue("POST /git/trees")
        assertFalse(entries.has("base_tree"))
        assertEquals(1, entries.getJSONArray("tree").length())
        assertEquals(".tmp/hush-phone/dictation-rank15-local-v1.db", entries.getJSONArray("tree").getJSONObject(0).getString("path"))
        assertEquals(0, hub.bodies.getValue("POST /git/commits").getJSONArray("parents").length())
        assertEquals(REF, hub.bodies.getValue("POST /git/refs").getString("ref"))
    }

    @Test fun aLaterSendFollowsTheBranchWithoutForce() {
        val hub = hub(head = old)
        assertEquals(End.SENT, OwnerDbUpload.send(repo, file, hub))
        assertEquals(old, hub.bodies.getValue("POST /git/commits").getJSONArray("parents").getString(0))
        assertFalse(hub.bodies.getValue("PATCH /git/refs/heads/hush-phone-db").getBoolean("force"))
        assertFalse(hub.calls.any { it == "POST /git/refs" })
    }

    private fun assertNothingSent(expected: End, hub: Hub) {
        assertEquals(expected, OwnerDbUpload.send(repo, file, hub))
        assertEquals(listOf("GET "), hub.calls)
    }

    @Test fun aPublicRepositoryIsRefused() {
        assertNothingSent(End.NOT_PRIVATE, hub(closed.replace("true", "false").replace("\"private\",\"default", "\"public\",\"default")))
        assertNothingSent(End.NOT_PRIVATE, hub(closed.replace("\"visibility\":\"private\"", "\"visibility\":\"internal\"")))
    }

    @Test fun anUnknownVisibilityIsRefused() {
        assertNothingSent(End.VISIBILITY_UNKNOWN, hub("""{"full_name":"$repo","default_branch":"main"}"""))
        assertNothingSent(End.VISIBILITY_UNKNOWN, hub("""{"full_name":"$repo","private":true,"default_branch":"main"}"""))
        assertNothingSent(End.VISIBILITY_UNKNOWN, hub("""{"full_name":"$repo","private":"true","visibility":"private","default_branch":"main"}"""))
        assertNothingSent(End.VISIBILITY_UNKNOWN, hub(closed.replace(repo, "owner/other")))
        assertNothingSent(End.VISIBILITY_UNKNOWN, Hub(Reply(200, null)))
        for (status in listOf(301, 403, 404, 500)) assertNothingSent(End.VISIBILITY_UNKNOWN, Hub(Reply(status, JSONObject(closed))))
        assertEquals(End.VISIBILITY_UNKNOWN, OwnerDbUpload.send(repo, file) { _, _, _ -> throw IOException() })
    }

    @Test fun theMainBranchIsNeverTheTarget() {
        assertNothingSent(End.REFUSED, hub(closed.replace("\"main\"", "\"hush-phone-db\"")))
        val hub = hub(head = old)
        OwnerDbUpload.send(repo, file, hub)
        assertFalse(hub.calls.any { "heads/main" in it })
    }

    @Test fun anExpiredSignInIsNamed() {
        assertNothingSent(End.SIGN_IN, Hub(Reply(401, JSONObject())))
        assertEquals(End.SIGN_IN, OwnerDbUpload.send(repo, file, hub { if (it == "POST /git/blobs") 401 else null }))
        assertEquals(End.SIGN_IN, OwnerDbUpload.refused(SignInCause.EXPIRED.code))
        assertEquals(End.SIGN_IN, OwnerDbUpload.refused(SignInCause.NOT_SIGNED_IN.code))
        assertEquals(End.NOT_COVERED, OwnerDbUpload.refused(SignInCause.OTHER_REPOSITORY.code))
        assertEquals(End.FAILED, OwnerDbUpload.refused(""))
    }

    @Test fun aFailureOnTheWayIsNeverASuccess() {
        assertEquals(End.REFUSED, OwnerDbUpload.send(repo, file, hub { if (it == "POST /git/refs") 422 else null }))
        assertEquals(End.REFUSED, OwnerDbUpload.send(repo, file, hub(fail = { if (it == "GET /git/ref/heads/hush-phone-db") 403 else null })))
        assertEquals(End.FAILED, OwnerDbUpload.send(repo, file, hub { if (it == "POST /git/trees") 502 else null }))
        // Another blob name than this file's means the bytes did not arrive whole.
        val good = hub()
        assertEquals(End.FAILED, OwnerDbUpload.send(repo, file) { method, route, body ->
            if (route.endsWith("/blobs")) Reply(201, JSONObject().put("sha", "e".repeat(40))) else good.call(method, route, body)
        })
        assertFalse(good.calls.any { it == "POST /git/refs" })
    }

    @Test fun aFileOverTheLimitIsNotSent() {
        RandomAccessFile(file, "rw").use { it.setLength(OwnerDbUpload.MAX_BYTES + 1) }
        val hub = hub()
        assertEquals(End.TOO_LARGE, OwnerDbUpload.send(repo, file, hub))
        assertTrue(hub.calls.isEmpty())
    }

    @Test fun theBlobNameIsGits() {
        val hello = File.createTempFile("owner-db-blob", ".txt")
        try {
            hello.writeText("hello\n")
            assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", OwnerDbUpload.blobSha(hello)) // git hash-object
        } finally { hello.delete() }
    }

    private companion object { const val REF = "refs/heads/hush-phone-db" }
}

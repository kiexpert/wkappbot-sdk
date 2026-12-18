package kr.kivilab.appbot

import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GitHubActionsArtifactDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val api = "https://api.github.com/repos/octocat/Hello-World/actions/artifacts/11/zip"
    private val blob = "https://sampleartifact.blob.core.windows.net/results/example?sig=short-lived"
    private fun argv(vararg values: String) = listOf("git", "actions", "download-artifact") + values
    private fun query() = GitHubActionsArtifactDownload.Query.parse(argv("octocat/Hello-World", "11", "--file-name", "result.zip"))!!
    private fun reply(request: Request, code: Int, location: String? = null, body: ResponseBody? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
            .apply { if (location != null) header("Location", location); if (body != null) body(body) }.build()
    private fun bytes(data: ByteArray, declared: Long = data.size.toLong()): ResponseBody = object : ResponseBody() {
        private val source = Buffer().write(data)
        override fun contentLength() = declared
        override fun contentType(): MediaType? = null
        override fun source(): BufferedSource = source
    }
    private fun archive(empty: Boolean = false): ByteArray = ByteArrayOutputStream().also { dst ->
        ZipOutputStream(dst).use { zip ->
            if (!empty) {
                zip.putNextEntry(ZipEntry("test.txt"))
                zip.write("synthetic artifact".toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
    private fun assertEmpty() = assertEquals(emptyList<String>(), folder.root.list()?.toList())
    private fun failure(result: GitHubActionsArtifactDownload.Result, expected: String, stage: String) {
        val error = result as GitHubActionsArtifactDownload.Result.Error
        assertEquals(expected, error.code)
        assertEquals(stage, error.stage)
        assertEmpty()
    }

    @Test fun typedSchemaAndArgvAcceptOnlyExactResourceIdentity() {
        val base = """{"repo_full_name":"octocat/Hello-World","artifact_id":11,"file_name":null}"""
        val request = GitHubActionsArtifactDownload.argv(JSONObject(base))!!
        assertEquals(argv("octocat/Hello-World", "11"), request)
        assertEquals("artifact-11.zip", GitHubActionsArtifactDownload.Query.parse(request)!!.fileName)
        assertEquals("github_download_workflow_artifact", GitHubActionsArtifactDownload.schema().getString("name"))
        for (args in listOf(
            argv("https://example.org/repo", "11"), argv("abc/..", "11"), argv("a/b", "0"),
            argv("a/b", "9223372036854775808"), argv("a/b", "11", "--file-name", "../out.zip"),
            argv("a/b", "11", "--file-name", "out.zip/"), argv("a/b", "11", "--file-name", "out.apk")
        )) assertNull(args.toString(), GitHubActionsArtifactDownload.Query.parse(args))
        for (args in listOf(JSONObject(base).put("artifact_id", "11"), JSONObject(base).put("token", "secret"),
            JSONObject(base).put("artifact_id", 11.5))) assertNull(GitHubActionsArtifactDownload.argv(args))
    }

    @Test fun exactGetKeepsBearerOnlyAtGitHubAndStreamsZip() {
        val expected = archive()
        var requests = 0
        val credential = "ghu_" + "X".repeat(30)
        val r = GitHubActionsArtifactDownload.call(query(), folder.root, credential) { req ->
            assertEquals("GET", req.method)
            when (++requests) {
                1 -> {
                    assertEquals(api, req.url.toString())
                    assertEquals("Bearer $credential", req.header("Authorization"))
                    reply(req, 302, blob)
                }
                2 -> {
                    assertEquals(blob, req.url.toString())
                    assertNull(req.header("Authorization"))
                    assertNull(req.header("Cookie"))
                    assertNull(req.header("X-GitHub-Api-Version"))
                    reply(req, 200, body = bytes(expected, -1))
                }
                else -> throw AssertionError("unexpected request")
            }
        } as GitHubActionsArtifactDownload.Result.Archive
        assertEquals(2, requests)
        assertEquals(expected.size.toLong(), r.sizeBytes)
        assertEquals("result.zip", r.fileName)
        assertArrayEquals(expected, r.file.readBytes())
        assertTrue(r.file.parentFile == folder.root)
    }

    @Test fun allowlistRejectsMalformedCredentialedAndForeignRedirects() {
        assertEquals(blob, GitHubActionsArtifactDownload.storageRedirect(blob))
        val receiver = "https://results-receiver.actions.githubusercontent.com/download?sig=x"
        assertEquals(receiver, GitHubActionsArtifactDownload.storageRedirect(receiver))
        for (url in listOf("http://sampleartifact.blob.core.windows.net/x",
            "https://sampleartifact.blob.core.windows.net:444/x",
            "https://@sampleartifact.blob.core.windows.net/x",
            "https://user:pw@sampleartifact.blob.core.windows.net/x",
            "https://sampleartifact.blob.core.windows.net/x#fragment",
            "https://sampleartifact.blob.core.windows.net.evil.example/x",
            "https://actions.githubusercontent.com.attacker.example/x",
            "https://evil.actions.githubusercontent.com/x",
            "https://127.0.0.1/x", "https://[::1]/x", "/relative", "https://api.github.com/repos/a/b")) {
            assertNull(url, GitHubActionsArtifactDownload.storageRedirect(url))
            var requests = 0
            failure(GitHubActionsArtifactDownload.call(query(), folder.root) {
                ++requests
                reply(it, 302, url)
            }, "github_artifact_redirect_refused", "api")
            assertEquals(1, requests)
        }
    }

    @Test fun reportsExpiredAndAuthenticationWithoutReadingErrorBodies() {
        val matrix = mapOf(401 to "github_artifact_access_denied", 403 to "github_artifact_access_denied",
            404 to "github_artifact_not_found_or_private", 410 to "github_artifact_expired", 429 to "github_rate_limited",
            307 to "github_artifact_redirect_refused")
        for ((status, expected) in matrix) {
            val result = GitHubActionsArtifactDownload.call(query(), folder.root) {
                reply(it, status, blob, bytes(ByteArray(20)))
            } as GitHubActionsArtifactDownload.Result.Error
            failure(result, expected, "api")
            assertEquals(status, result.status)
        }
    }

    @Test fun storageRedirectIsNeverFollowedAndFailureLeavesNoStagedFile() {
        var calls = 0
        val r = GitHubActionsArtifactDownload.call(query(), folder.root) {
            if (++calls == 1) reply(it, 302, blob) else reply(it, 302, "https://example.org/unexpected")
        }
        failure(r, "github_artifact_redirect_refused", "download")
        assertEquals(2, calls)
    }

    @Test fun lengthBoundsApplyToDeclaredAndStreamingPayloads() {
        for (declared in listOf(-1L, 4096L)) {
            var calls = 0
            val r = GitHubActionsArtifactDownload.call(query(), folder.root, maxBytes = 512L) {
                if (++calls == 1) reply(it, 302, blob) else reply(it, 200, body = bytes(ByteArray(4096), declared))
            }
            failure(r, "github_artifact_too_large", "download")
        }
    }

    @Test fun invalidZipAndLengthMismatchNeverLeaveFiles() {
        val zip = archive()
        for (supplied in listOf(bytes("<html>Not an archive</html>".toByteArray()), bytes(zip.copyOf(zip.size - 1)),
            bytes(zip, zip.size + 1L))) {
            var calls = 0
            val r = GitHubActionsArtifactDownload.call(query(), folder.root) {
                if (++calls == 1) reply(it, 302, blob) else reply(it, 200, body = supplied)
            }
            failure(r, "github_artifact_invalid_zip", "download")
        }
    }

    @Test fun emptyZipIsValidAndInterruptedTransferDoesNotExposeErrorText() {
        val empty = archive(empty = true)
        var calls = 0
        val valid = GitHubActionsArtifactDownload.call(query(), folder.root) {
            if (++calls == 1) reply(it, 302, blob) else reply(it, 200, body = bytes(empty))
        } as GitHubActionsArtifactDownload.Result.Archive
        assertTrue(valid.file.delete())
        calls = 0
        val error = GitHubActionsArtifactDownload.call(query(), folder.root) {
            if (++calls == 1) reply(it, 302, blob) else throw IOException("private signed query")
        }
        failure(error, "github_artifact_io_error", "download")
    }
}

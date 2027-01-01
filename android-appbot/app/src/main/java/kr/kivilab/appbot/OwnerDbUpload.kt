package kr.kivilab.appbot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sends the owner's whisper token database to a private repository they picked, as one commit on [BRANCH]. That branch
 * holds only this file and shares no history with main. GitHub must say the repository is private first. The only
 * caller is the owner's button (see ui/Rank15ExportControls.kt): no tool verb names it.
 */
internal object OwnerDbUpload {
    const val BRANCH = "hush-phone-db"
    const val PATH = ".tmp/hush-phone/dictation-rank15-local-v1.db"
    /** This app's own limit: the file travels as base64 inside one JSON request. */
    const val MAX_BYTES = 32L * 1024 * 1024
    private const val MAX_REPLY = 1_048_576L

    enum class End { SENT, SIGN_IN, NOT_COVERED, NOT_PRIVATE, VISIBILITY_UNKNOWN, TOO_LARGE, REFUSED, FAILED }

    class Reply(val status: Int, val body: JSONObject?)
    fun interface Api { fun call(method: String, route: String, body: RequestBody?): Reply }

    private class Stop(val end: End) : Exception()

    fun send(repo: String, file: File, api: Api): End = try {
        if (file.length() > MAX_BYTES) throw Stop(End.TOO_LARGE)
        requirePrivate(repo, api)
        val base = "/repos/$repo/git"
        val ref = "refs/heads/$BRANCH"
        val head = head(api.call("GET", "$base/ref/heads/$BRANCH", null), ref)
        val blob = sha(api.call("POST", "$base/blobs", BlobBody(file)), 201)
        // GitHub names a blob by its contents, so an equal name proves that every byte arrived.
        if (blob != blobSha(file)) throw Stop(End.FAILED)
        val tree = sha(api.call("POST", "$base/trees", json(JSONObject().put("tree", JSONArray().put(JSONObject()
            .put("path", PATH).put("mode", "100644").put("type", "blob").put("sha", blob))))), 201)
        val commit = sha(api.call("POST", "$base/commits", json(JSONObject().put("message", "Phone whisper token database")
            .put("tree", tree).put("parents", JSONArray(listOfNotNull(head))))), 201)
        val moved = if (head == null)
            api.call("POST", "$base/refs", json(JSONObject().put("ref", ref).put("sha", commit)))
        else api.call("PATCH", "$base/refs/heads/$BRANCH", json(JSONObject().put("sha", commit).put("force", false)))
        val now = accepted(moved, if (head == null) 201 else 200)
        if (now.optString("ref") == ref && now.optJSONObject("object")?.optString("sha") == commit) End.SENT else End.FAILED
    } catch (stop: Stop) { stop.end }
    catch (_: Exception) { End.FAILED }

    /** Only a plain "private" from GitHub lets the file go; no answer, or half an answer, is a refusal. */
    private fun requirePrivate(repo: String, api: Api) {
        val reply = try { api.call("GET", "/repos/$repo", null) } catch (_: Exception) { throw Stop(End.VISIBILITY_UNKNOWN) }
        if (reply.status == 401) throw Stop(End.SIGN_IN)
        val row = reply.body?.takeIf { reply.status == 200 && it.optString("full_name") == repo } ?: throw Stop(End.VISIBILITY_UNKNOWN)
        val closed = row.opt("private") as? Boolean ?: throw Stop(End.VISIBILITY_UNKNOWN)
        val visibility = row.opt("visibility") as? String ?: throw Stop(End.VISIBILITY_UNKNOWN)
        if (!closed || visibility != "private") throw Stop(End.NOT_PRIVATE)
        // The branch is this file's own; a repository that made it the main one is not touched.
        if (row.optString("default_branch").let { it.isEmpty() || it == BRANCH }) throw Stop(End.REFUSED)
    }

    private fun head(reply: Reply, ref: String): String? {
        if (reply.status == 404) return null
        val row = accepted(reply, 200)
        return row.optJSONObject("object")?.optString("sha")?.takeIf { row.optString("ref") == ref && SHA.matches(it) }
            ?: throw Stop(End.FAILED)
    }

    private fun accepted(reply: Reply, expected: Int): JSONObject = when (reply.status) {
        expected -> reply.body ?: throw Stop(End.FAILED)
        401 -> throw Stop(End.SIGN_IN)
        403, 404, 409, 413, 422 -> throw Stop(End.REFUSED)
        else -> throw Stop(End.FAILED)
    }

    private fun sha(reply: Reply, expected: Int): String =
        accepted(reply, expected).optString("sha").takeIf(SHA::matches) ?: throw Stop(End.FAILED)

    /** What an answer of [OwnerGitWorkspace]'s credential check means here. */
    fun refused(code: String): End = when (code) {
        SignInCause.NOT_SIGNED_IN.code, SignInCause.EXPIRED.code, SignInCause.CONFIG_CHANGED.code,
        "github_app_unavailable", "github_enrollment_unavailable" -> End.SIGN_IN
        SignInCause.OTHER_REPOSITORY.code, "github_installation_not_verified" -> End.NOT_COVERED
        else -> End.FAILED
    }

    private val SHA = Regex("[a-f0-9]{40}")
    private val JSON = "application/json".toMediaType()
    private fun json(value: JSONObject): RequestBody = value.toString().toRequestBody(JSON)

    /** The id Git gives the file's contents. */
    internal fun blobSha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${file.length()}\u0000".toByteArray())
        file.inputStream().use { input ->
            val block = ByteArray(65_536)
            while (true) { val n = input.read(block); if (n < 0) break; digest.update(block, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** The blob request, encoded while it is sent, so the whole file is never in memory. */
    internal class BlobBody(private val file: File) : RequestBody() {
        private val size = file.length()
        override fun contentType() = JSON
        override fun contentLength() = HEAD.length + (size + 2) / 3 * 4 + TAIL.length
        override fun writeTo(sink: BufferedSink) {
            sink.writeUtf8(HEAD)
            file.inputStream().buffered().use { input ->
                val block = ByteArray(BLOCK)
                while (true) {
                    var n = 0
                    while (n < BLOCK) { val r = input.read(block, n, BLOCK - n); if (r < 0) break; n += r }
                    if (n == 0) break
                    sink.write(Base64.getEncoder().encode(if (n == BLOCK) block else block.copyOf(n)))
                    if (n < BLOCK) break
                }
            }
            sink.writeUtf8(TAIL)
        }
        private companion object {
            const val BLOCK = 3 * 16_384 // whole base64 groups, so padding comes only at the end
            const val HEAD = "{\"encoding\":\"base64\",\"content\":\""
            const val TAIL = "\"}"
        }
    }

    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES).build()
    }

    fun http(endpoints: GitHubEndpoints, token: String) = Api { method, route, body ->
        val request = Request.Builder().url(endpoints.api + route).header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            .method(method, body).build()
        client.newCall(request).execute().use { response ->
            val source = response.body?.source()
            val text = if (source == null || source.request(MAX_REPLY + 1)) null else source.readUtf8()
            Reply(response.code, text?.let { runCatching { JSONObject(it) }.getOrNull() })
        }
    }
}

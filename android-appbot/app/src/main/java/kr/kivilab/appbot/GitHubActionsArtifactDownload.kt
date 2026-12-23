package kr.kivilab.appbot

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.util.concurrent.TimeUnit

/** Fetch a ZIP into a caller-owned private staging directory. No extraction or shared file link here. */
internal object GitHubActionsArtifactDownload {
    const val NAME = "github_download_workflow_artifact"
    private val route = listOf("git", "actions", "download-artifact")
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val id = Regex("[1-9][0-9]{0,18}")
    private val zipName = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,115}\\.zip", RegexOption.IGNORE_CASE)
    private val ownerAccess = Regex("ghu_[A-Za-z0-9_]{20,240}")
    // GitHub documents results-receiver and Azure Blob for workflow artifact transfers.
    private val azureBlob = Regex("[a-z0-9]{3,24}\\.blob\\.core\\.windows\\.net")
    internal const val MAX_BYTES = 96L * 1024 * 1024
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(6, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS).build()

    class Query private constructor(val repository: String, val artifactId: Long, val fileName: String) {
        companion object {
            fun parse(argv: List<String>): Query? {
                if (argv.take(3) != route ||
                    (argv.size != 5 && !(argv.size == 7 && argv[5] == "--file-name"))) return null
                val repository = argv[3].takeIf { repo.matches(it) && it.substringAfter('/') !in setOf(".", "..") }
                    ?: return null
                val artifact = argv[4].takeIf(id::matches)?.toLongOrNull() ?: return null
                val name = argv.getOrNull(6) ?: "artifact-$artifact.zip"
                if (!zipName.matches(name)) return null
                return Query(repository, artifact, name)
            }
        }
    }

    sealed interface Result {
        // Caller either completes an authorized file handoff or deletes the staging file.
        class Archive(val file: File, val fileName: String, val sizeBytes: Long) : Result
        class Error(val code: String, val stage: String, val status: Int? = null) : Result
    }

    fun schema() = JSONObject().put("name", NAME)
        .put("description", "Download an exact GitHub.com workflow artifact ZIP.")
        .put("inputSchema", JSONObject().put("type", "object").put("additionalProperties", false)
            .put("required", JSONArray(listOf("repo_full_name", "artifact_id"))).put("properties", JSONObject()
                .put("repo_full_name", JSONObject().put("type", "string"))
                .put("artifact_id", JSONObject().put("type", "integer"))
                .put("file_name", JSONObject().put("type", JSONArray(listOf("string", "null"))))))
        .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))

    fun argv(args: JSONObject): List<String>? {
        if (args.keys().asSequence().any { it !in setOf("repo_full_name", "artifact_id", "file_name") }) return null
        val name = args.opt("repo_full_name") as? String ?: return null
        val artifact = when (val value = args.opt("artifact_id")) {
            is Int, is Long -> value.toString()
            else -> return null
        }
        val argv = route + listOf(name, artifact)
        return (if (args.isNull("file_name")) argv else argv + listOf("--file-name", args.opt("file_name") as? String ?: return null))
            .takeIf { Query.parse(it) != null }
    }

    internal fun storageRedirect(raw: String?): String? {
        if (raw == null || raw.length !in 1..8192 || raw.any { it <= ' ' || it == '\\' }) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || uri.rawUserInfo != null || uri.rawFragment != null) return null
        if (url.host != "results-receiver.actions.githubusercontent.com" && !azureBlob.matches(url.host)) return null
        return url.toString()
    }

    /** Any owner token must come from the existing exact repository enrollment, never from arguments. */
    fun call(
        query: Query,
        privateDirectory: File,
        ownerToken: String? = null,
        maxBytes: Long = MAX_BYTES,
        send: (Request) -> Response = { client.newCall(it).execute() },
    ): Result {
        if (!privateDirectory.isDirectory || maxBytes !in 22..MAX_BYTES) return Result.Error("invalid_staging", "storage")
        if (ownerToken != null && !ownerAccess.matches(ownerToken)) return Result.Error("invalid_owner_credential", "api")
        val api = Request.Builder().url("https://api.github.com/repos/${query.repository}/actions/artifacts/${query.artifactId}/zip")
            .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
        ownerToken?.let { api.header("Authorization", "Bearer $it") }
        var phase = "api"
        var staging: File? = null
        var keep = false
        return try {
            val destination = send(api.build()).withBody { res ->
                if (res.code != 302) return httpError(res.code, phase)
                storageRedirect(res.header("Location")) ?: return Result.Error("github_artifact_redirect_refused", phase)
            }
            phase = "download"
            // Deliberately construct a fresh request: no bearer, cookies, or API headers follow.
            val staged = send(Request.Builder().url(destination).build()).withBody { res ->
                if (res.code != 200) return httpError(res.code, phase)
                val body = res.body ?: return Result.Error("github_artifact_invalid_zip", phase)
                val declared = body.contentLength()
                if (declared > maxBytes) return Result.Error("github_artifact_too_large", phase)
                val archive = File.createTempFile("github-artifact-", ".zip", privateDirectory).also { staging = it }
                var total = 0L
                archive.outputStream().use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(32768)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n.toLong() > maxBytes - total) return Result.Error("github_artifact_too_large", phase)
                        out.write(buffer, 0, n)
                        total += n
                    }
                }
                if ((declared >= 0 && declared != total) || !hasZipStructure(archive))
                    return Result.Error("github_artifact_invalid_zip", phase)
                Result.Archive(archive, query.fileName, total)
            }
            keep = true
            staged
        } catch (_: IOException) {
            Result.Error("github_artifact_io_error", phase)
        } finally {
            if (!keep) staging?.delete()
        }
    }

    private inline fun <T> Response.withBody(block: (Response) -> T): T = body.use { block(this) }

    /** Basic single-disk ZIP envelope checks; does not extract, inflate, CRC-check or execute entries. */
    internal fun hasZipStructure(file: File): Boolean = RandomAccessFile(file, "r").use { zip ->
        val length = zip.length()
        if (length < 22) return@use false
        val first = zip.readInt()
        if (first != 0x504b0304 && first != 0x504b0506) return@use false
        val tail = ByteArray(length.coerceAtMost(65557).toInt())
        val base = length - tail.size
        zip.seek(base)
        zip.readFully(tail)
        fun byte(i: Int) = tail[i].toInt() and 255
        fun u16(i: Int) = byte(i) or (byte(i + 1) shl 8)
        fun u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
        for (i in tail.size - 22 downTo 0) {
            if (u32(i) != 0x06054b50L || u16(i + 20) != tail.size - i - 22) continue
            val entries = u16(i + 10)
            val size = u32(i + 12)
            val offset = u32(i + 16)
            if (u16(i + 4) != 0 || u16(i + 6) != 0 || u16(i + 8) != entries ||
                entries == 65535 || offset + size != base + i) continue
            if (entries == 0) return@use first == 0x504b0506 && offset == 0L && size == 0L
            if (first != 0x504b0304 || size < entries * 46L || offset < 30L) continue
            zip.seek(offset)
            return@use zip.readInt() == 0x504b0102
        }
        false
    }

    private fun httpError(status: Int, stage: String) = Result.Error(when (status) {
        401, 403 -> "github_artifact_access_denied"
        404 -> "github_artifact_not_found_or_private"
        410 -> "github_artifact_expired"
        429 -> "github_rate_limited"
        in 300..399 -> "github_artifact_redirect_refused"
        else -> "github_artifact_http_error"
    }, stage, status)
}

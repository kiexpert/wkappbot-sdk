package kr.kivilab.appbot

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Device-local ZIP output to an already granted folder, not the remote file-reference contract. */
internal object GitHubArtifactSafSave {
    const val USAGE =
        "usage: git actions save-artifact OWNER/REPO ARTIFACT_ID --folder documents|downloads [--file-name NAME.zip]"
    private val verb = listOf("git", "actions", "save-artifact")
    data class Query(val artifact: GitHubActionsArtifactDownload.Query, val folder: String)

    fun owns(argv: List<String>) = argv.take(3) == verb
    fun parse(argv: List<String>): Query? {
        if (!owns(argv) || argv.size !in setOf(7, 9) || argv[5] != "--folder" ||
            argv[6] !in setOf("documents", "downloads") || (argv.size == 9 && argv[7] != "--file-name")) return null
        val download = listOf("git", "actions", "download-artifact", argv[3], argv[4]) + argv.drop(7)
        return Query(GitHubActionsArtifactDownload.Query.parse(download) ?: return null, argv[6])
    }

    /** The adapter must only accept IDs returned by its granted root; no caller-supplied path or URI. */
    interface Folder {
        fun children(): List<Document>
        fun createZip(name: String): String?
        fun openWrite(id: String): OutputStream?
        fun openRead(id: String): InputStream?
        fun delete(id: String): Boolean
    }
    data class Document(val id: String, val name: String)
    private data class Fingerprint(val size: Long, val sha: String)

    /** Keep this process's concurrent saves from racing at the same display name. */
    @Synchronized
    fun save(
        query: Query,
        folder: Folder,
        download: () -> GitHubActionsArtifactDownload.Result,
    ): JSONObject {
        val path = query.artifact.fileName
        val beforeDownload = runCatching { folder.children() }.getOrNull()
            ?: return error("artifact_destination_unreadable")
        if (beforeDownload.any { it.name.equals(path, ignoreCase = true) }) return error("artifact_file_exists")
        val result = runCatching(download).getOrElse { return error("artifact_download_unavailable") }
        if (result is GitHubActionsArtifactDownload.Result.Error) {
            return error(result.code).put("stage", result.stage).also { out ->
                result.status?.let { out.put("http_status", it) }
            }
        }
        val archive = result as GitHubActionsArtifactDownload.Result.Archive
        var cleanupPending: Boolean
        val saved = try {
            saveVerified(folder, query, archive)
        } finally {
            // Do not leave a second copy in app-private staging.
            cleanupPending = !runCatching { !archive.file.exists() || archive.file.delete() }.getOrDefault(false)
        }
        return if (cleanupPending) saved.put("staging_cleanup_pending", true) else saved
    }

    private fun saveVerified(
        folder: Folder, query: Query, archive: GitHubActionsArtifactDownload.Result.Archive,
    ): JSONObject {
        val name = query.artifact.fileName
        val staging = archive.file
        val n = archive.sizeBytes
        var ownId: String? = null
        var ok = false
        var cleanupPending = false
        val result = try {
            if (archive.fileName != name || n !in 22..GitHubActionsArtifactDownload.MAX_BYTES ||
                !staging.isFile || staging.length() != n) {
                error("artifact_staging_invalid")
            } else {
                val expected = staging.inputStream().use { digest(it, n) }
                val before = folder.children()
                if (expected.size != n) throw SaveFailure("artifact_staging_invalid")
                if (before.any { it.name.equals(name, ignoreCase = true) }) throw SaveFailure("artifact_file_exists")
                val id = folder.createZip(name) ?: throw SaveFailure("artifact_create_failed")
                // If a provider unexpectedly returned an existing ID, never write to or delete it.
                if (id.isBlank() || before.any { it.id == id }) throw SaveFailure("artifact_create_not_new")
                ownId = id
                if (!isExact(folder, id, name)) throw SaveFailure("artifact_name_changed")
                val written = (folder.openWrite(id) ?: throw SaveFailure("artifact_write_unavailable")).use { out ->
                    staging.inputStream().use { source -> digest(source, n, out) }
                }
                val saved = (folder.openRead(id) ?: throw SaveFailure("artifact_readback_unavailable"))
                    .use { source -> digest(source, n) }
                if (written != expected || saved != expected || !isExact(folder, id, name))
                    throw SaveFailure("artifact_verification_failed")
                ok = true
                JSONObject().put("ok", true).put("destination", "device-local")
                    .put("folder", query.folder).put("path", name)
                    .put("artifact_id", query.artifact.artifactId).put("mime_type", "application/zip")
                    .put("size", expected.size).put("sha256", expected.sha)
            }
        } catch (e: SaveFailure) {
            error(e.code)
        } catch (_: Exception) {
            error("artifact_saf_io_error")
        } finally {
            if (!ok) ownId?.let { id ->
                cleanupPending = !runCatching { folder.delete(id) }.getOrDefault(false)
            }
        }
        return if (cleanupPending) result.put("cleanup_pending", true) else result
    }

    private fun isExact(folder: Folder, id: String, name: String): Boolean {
        val rows = folder.children()
        return rows.count { it.id == id } == 1 &&
            rows.singleOrNull { it.name.equals(name, ignoreCase = true) } == Document(id, name)
    }

    private class SaveFailure(val code: String) : IOException()
    private fun digest(input: InputStream, limit: Long, output: OutputStream? = null): Fingerprint {
        val buf = ByteArray(64 * 1024)
        val sha = MessageDigest.getInstance("SHA-256")
        var size = 0L
        while (true) {
            val count = input.read(buf)
            if (count < 0) break
            if (count.toLong() > limit - size) throw SaveFailure("artifact_verification_failed")
            sha.update(buf, 0, count)
            output?.write(buf, 0, count)
            size += count
        }
        return Fingerprint(size, sha.digest().joinToString("") { "%02x".format(it) })
    }

    private fun error(code: String) = JSONObject().put("ok", false).put("error", code)
}

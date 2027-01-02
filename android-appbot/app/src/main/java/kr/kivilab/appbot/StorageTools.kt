package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject

/**
 * MCP tools for phone storage and runtime permissions (owner 2026-11-29 parity item 4): folder
 * grants through the Storage Access Framework, list/read/write inside a granted folder, and
 * one-tap runtime permission requests. McpServer only lists TOOLS and forwards to call().
 */
object StorageTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)

    private val LABEL = str("Folder label: documents (default), downloads, or any name you choose")

    /** name, description, input properties. */
    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("saf_grant", "Open the system folder picker once so the owner grants a folder (Documents or Download); the grant persists",
            JSONObject().put("label", LABEL)),
        Triple("saf_revoke", "Revoke a persisted folder grant; the next saf call asks for a new grant",
            JSONObject().put("label", LABEL)),
        Triple("saf_list", "Without label: the saved grants (label, uri, live; live false means call saf_grant again). With label: one folder level of that grant as entries (name, dir, size, modified); needsGrant true means call saf_grant",
            JSONObject().put("label", str("Folder label of a saved grant; omit it to list the saved grants instead")).put("path", str("Slash path below the granted folder; empty = its root"))),
        Triple("saf_stat", "Read-only file metadata from a granted folder: size, last-modified (epoch ms) and the SHA-256 of the whole content, streamed",
            JSONObject().put("label", LABEL).put("path", str("Slash path of the file"))),
        Triple("saf_read", "Read a text file (UTF-8) from a granted folder, up to 256 KiB per call. A binary file (PNG, JPEG, GIF, WebP, PDF, ...) is not decoded: it answers ok:false error:\"binary_file\" with format, mime, bytes and image width/height plus a media_ocr / media_read hint. Pass offset (byte, default 0) and length (bytes, default 262144) and continue at nextOffset while truncated is true to read a whole file",
            JSONObject().put("label", LABEL).put("path", str("Slash path of the file"))
                .put("offset", JSONObject().put("type", "integer").put("description", "Byte offset to start at (default 0); use the previous answer's nextOffset"))
                .put("length", JSONObject().put("type", "integer").put("description", "Bytes to read, 4..262144 (default 262144)"))),
        Triple("saf_write", "Write a text file (UTF-8) into a granted folder, creating folders; replaces existing content",
            JSONObject().put("label", LABEL).put("path", str("Slash path of the file")).put("text", str("File content"))),
        Triple("perm_status", "Show granted, denied or not_required for notifications and media read permissions", JSONObject()),
        Triple("perm_request", "Open the one-tap system dialog for a runtime permission: notifications, media_images, media_video, media_audio",
            JSONObject().put("name", str("notifications, media_images, media_video or media_audio"))),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()

    /** Tools that change stored data or grants. */
    val DESTRUCTIVE: Set<String> = setOf("saf_write", "saf_revoke")

    /** JSON text for a storage tool, or null when the name is not one of them. */
    fun call(ctx: Context, name: String, a: JSONObject): String? {
        val label = a.optString("label").ifBlank { "documents" }.lowercase()
        return when (name) {
            "saf_grant" -> SafStore.launchGrant(ctx, label)
            "saf_revoke" -> SafStore.revoke(ctx, label)
            "saf_list" -> if (a.optString("label").isBlank()) SafStore.grants(ctx) else SafStore.list(ctx, label, a.optString("path"))
            "saf_stat" -> SafStore.stat(ctx, label, a.optString("path"))
            "saf_read" -> SafStore.read(ctx, label, a.optString("path"), a.optLong("offset", 0), a.optInt("length", 256 * 1024))
            "saf_write" -> {
                val path = a.opt("path")
                val text = a.opt("text")
                if (path !is String || path.isBlank() || text !is String)
                    JSONObject().put("ok", false).put("error", "saf_write requires a path and explicit text").toString()
                else SafStore.write(ctx, label, path, text)
            }
            "perm_status" -> DevicePerms.status(ctx)
            "perm_request" -> DevicePerms.launchRequest(ctx, a.optString("name"))
            else -> null
        }
    }
}

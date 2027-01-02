package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import kr.kivilab.appbot.ui.WkhushDecoderContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * Storage Access Framework folder grants. One persisted tree URI per label ("documents",
 * "downloads", or any name the caller picks); the owner picks the folder once in the system
 * picker (SafGrantActivity), the grant survives restarts, and it can be revoked here. Every
 * function returns a JSON string and never throws, so an MCP caller always gets a readable answer.
 */
/** Pure UTF-8 chunk arithmetic for SafStore.read (unit-tested without a device). */
object Utf8Chunk {
    class Cut(val bytes: ByteArray, val skipLead: Int, val length: Int, val more: Boolean)
    private fun isCont(b: Byte) = (b.toInt() and 0xC0) == 0x80
    /** [buf] holds [got] bytes read from a start offset; take at most [want] bytes, never splitting a character at either end. */
    fun cut(buf: ByteArray, got: Int, want: Int, startsAtOffset: Long): Cut {
        var lead = 0
        if (startsAtOffset > 0) while (lead < got && lead < 3 && isCont(buf[lead])) lead++
        var end = minOf(got, lead + want)
        val more = got > end
        if (more) while (end > lead && isCont(buf[end]) ) end-- // buf[end] is the first byte NOT taken: back up until it starts a character
        if (more && end > lead && isCont(buf[end])) end = lead
        return Cut(buf, lead, end - lead, more)
    }
}

object SafStore {
    private const val PREFS = "saf_grants"
    private const val MAX_READ_BYTES = 256 * 1024
    private const val AUTHORITY = "com.android.externalstorage.documents"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun fail(msg: String, needsGrant: Boolean = false): String =
        JSONObject().put("ok", false).put("error", msg).put("needsGrant", needsGrant).toString()

    /** The granted tree URI for a label, only while the system still lists its persisted permission. */
    private fun liveTree(ctx: Context, label: String): Uri? {
        val saved = prefs(ctx).getString(label, null) ?: return null
        val uri = Uri.parse(saved)
        val live = ctx.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (live) uri else null
    }

    private fun noGrant(label: String) = fail("no folder grant for '$label'; call saf_grant and pick the folder once", true)

    /** True while the label's persisted folder grant is live (for tools that open one file themselves, like media_ocr). */
    fun hasGrant(ctx: Context, label: String): Boolean = liveTree(ctx, label) != null

    /** Document URI of the file at path below the granted folder for read-only tools; null when the file is missing or is a folder. */
    fun fileUri(ctx: Context, label: String, path: String): Uri? {
        val tree = liveTree(ctx, label) ?: return null
        val doc = resolve(ctx, tree, path) ?: return null
        if (isDir(doc)) return null
        return DocumentsContract.buildDocumentUriUsingTree(tree, doc.id)
    }

    /** Hint for the picker: open straight at Documents or Download on the primary volume. */
    fun pickerHint(label: String): Uri =
        DocumentsContract.buildDocumentUri(AUTHORITY, if (label == "downloads") "primary:Download" else "primary:Documents")

    /** Called by SafGrantActivity with the folder the owner picked: persist read and write access. */
    fun saveGrant(ctx: Context, label: String, tree: Uri): String = try {
        ctx.contentResolver.takePersistableUriPermission(
            tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs(ctx).edit().putString(label, tree.toString()).apply()
        JSONObject().put("ok", true).put("label", label).put("uri", tree.toString()).toString()
    } catch (e: Exception) {
        fail("could not persist the grant: ${e.message}")
    }

    /** Release the persisted permission and forget the label: the next saf call needs a fresh grant. */
    fun revoke(ctx: Context, label: String): String {
        val saved = prefs(ctx).getString(label, null) ?: return JSONObject().put("ok", true).put("revoked", false).toString()
        try {
            ctx.contentResolver.releasePersistableUriPermission(
                Uri.parse(saved), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: Exception) {
        }
        prefs(ctx).edit().remove(label).apply()
        return JSONObject().put("ok", true).put("revoked", true).put("label", label).toString()
    }

    /** All saved labels and whether the system still honours each one. */
    fun grants(ctx: Context): String {
        val arr = JSONArray()
        for ((label, v) in prefs(ctx).all) {
            arr.put(JSONObject().put("label", label).put("uri", v.toString()).put("live", liveTree(ctx, label) != null))
        }
        return JSONObject().put("ok", true).put("grants", arr).toString()
    }

    private class Doc(val id: String, val mime: String, val size: Long, val modified: Long = -1)

    private fun children(ctx: Context, tree: Uri, parentId: String): Map<String, Doc> {
        val out = LinkedHashMap<String, Doc>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) out[c.getString(1)] = Doc(c.getString(0), c.getString(2) ?: "", if (c.isNull(3)) -1 else c.getLong(3),
                if (c.isNull(4)) -1 else c.getLong(4))
        }
        return out
    }

    private fun isDir(d: Doc) = d.mime == DocumentsContract.Document.MIME_TYPE_DIR

    private fun segments(path: String) = path.split('/').filter { it.isNotBlank() }

    /** Document id at a slash path below the tree root; null when a segment is missing. */
    private fun resolve(ctx: Context, tree: Uri, path: String): Doc? {
        var cur = Doc(DocumentsContract.getTreeDocumentId(tree), DocumentsContract.Document.MIME_TYPE_DIR, -1)
        for (seg in segments(path)) {
            if (!isDir(cur)) return null
            cur = children(ctx, tree, cur.id)[seg] ?: return null
        }
        return cur
    }

    /** List the folder at path (empty path = the granted root). */
    fun list(ctx: Context, label: String, path: String): String { return try {
        val tree = liveTree(ctx, label) ?: return noGrant(label)
        val doc = resolve(ctx, tree, path) ?: return fail("not found: $path")
        if (!isDir(doc)) return fail("not a folder: $path")
        val arr = JSONArray()
        for ((name, d) in children(ctx, tree, doc.id)) {
            arr.put(JSONObject().put("name", name).put("dir", isDir(d)).put("size", d.size).put("modified", d.modified))
        }
        JSONObject().put("ok", true).put("label", label).put("path", path).put("entries", arr).toString()
    } catch (e: Exception) {
        fail("list failed: ${e.message}")
    }
    }

    /** Read-only metadata of one file: size, last-modified (epoch ms) and a streamed SHA-256 of the whole content. */
    fun stat(ctx: Context, label: String, path: String): String { return try {
        val tree = liveTree(ctx, label) ?: return noGrant(label)
        val doc = resolve(ctx, tree, path) ?: return fail("not found: $path")
        if (isDir(doc)) return fail("is a folder: $path")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc.id)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var total = 0L
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n); total += n }
        } ?: return fail("cannot open: $path")
        JSONObject().put("ok", true).put("path", path).put("size", total).put("modified", doc.modified)
            .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }).toString()
    } catch (e: Exception) {
        fail("stat failed: ${e.message}")
    }
    }

    /**
     * Opens one granted file as a stream for a bounded host copy (the `.wkdec` import path).
     * The folder part of [path] must be a granted folder (`source_missing`); a missing file is
     * `package_invalid` (`package.wkdec`) or `release_invalid` (any other name, e.g.
     * `release.json`) so the SAF source returns the same fixed codes as the workspace source.
     * Other refusals: `no_grant`, `not_a_file`, `file_too_large`, `io_error`. Read-only.
     */
    internal fun openGranted(ctx: Context, label: String, path: String, maxBytes: Long): InputStream {
        val c = WkhushDecoderContract
        return try {
            val tree = liveTree(ctx, label) ?: c.refuse("no_grant")
            val slash = path.lastIndexOf('/')
            val folder = if (slash < 0) "" else path.substring(0, slash)
            val name = path.substring(slash + 1)
            val dir = resolve(ctx, tree, folder) ?: c.refuse("source_missing")
            if (!isDir(dir)) c.refuse("source_missing")
            val doc = children(ctx, tree, dir.id)[name]
                ?: c.refuse(if (name == c.INCOMING_PACKAGE) "package_invalid" else "release_invalid")
            if (isDir(doc)) c.refuse("not_a_file")
            if (doc.size > maxBytes) c.refuse("file_too_large")
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc.id)
            ctx.contentResolver.openInputStream(uri) ?: c.refuse("io_error")
        } catch (e: WkhushDecoderContract.Refusal) {
            throw e
        } catch (_: Exception) {
            c.refuse("io_error")
        }
    }

    /**
     * Read a text file (UTF-8) at path, one chunk of at most [MAX_READ_BYTES] bytes starting at byte [offset] (default 0).
     * A chunk never ends or starts inside a multi-byte character: the end is trimmed back to a character boundary and a start that lands
     * inside one skips forward, so `nextOffset` always continues exactly where the text ended and the chunks join into the whole file.
     * Answers size (when the provider knows it), offset (actual start), nextOffset, truncated (more bytes follow) and text.
     * A binary file (PNG, JPEG, GIF, WebP, PDF, ...) is never decoded as UTF-8: the answer is BinarySniff.answer(...)
     * (ok:false, error binary_file, format/mime/bytes, dimensions when known, media_ocr / media_read hint).
     */
    fun read(ctx: Context, label: String, path: String, offset: Long = 0, length: Int = MAX_READ_BYTES): String { return try {
        val tree = liveTree(ctx, label) ?: return noGrant(label)
        val doc = resolve(ctx, tree, path) ?: return fail("not found: $path")
        if (isDir(doc)) return fail("is a folder: $path")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc.id)
        val want = length.coerceIn(4, MAX_READ_BYTES) // at least one whole UTF-8 character (4 bytes), so every page makes progress
        val from = offset.coerceAtLeast(0)
        // ONE stream per call: the leading bytes are sniffed first (a binary file answers with what it is and how to read it,
        // never a garbled UTF-8 decode) and the same open stream then supplies the requested text page.
        var binary: BinarySniff.Info? = null
        val chunk = ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val headSize = if (from == 0L) maxOf(want + 4, BinarySniff.SAMPLE_BYTES) else BinarySniff.SAMPLE_BYTES
            val head = ByteArray(headSize)
            var got = 0
            while (got < head.size) { val n = ins.read(head, got, head.size - got); if (n < 0) break; got += n }
            binary = BinarySniff.detect(head, got)
            if (binary != null) return@use null
            if (from == 0L) return@use Utf8Chunk.cut(head, got, want, startsAtOffset = 0)
            var skipped = got.toLong()
            while (skipped < from) {
                val n = ins.skip(from - skipped)
                if (n > 0) skipped += n else if (ins.read() < 0) break else skipped++
            }
            val buf = ByteArray(want + 4) // up to 3 extra bytes to finish a character, one to see whether more follows
            var have = 0
            if (from < got) { // the requested start is inside the head already read: reuse those bytes before reading on
                val at = from.toInt()
                have = minOf(got - at, buf.size)
                System.arraycopy(head, at, buf, 0, have)
            }
            while (have < buf.size) { val n = ins.read(buf, have, buf.size - have); if (n < 0) break; have += n }
            Utf8Chunk.cut(buf, have, want, startsAtOffset = from)
        }
        binary?.let { return BinarySniff.answer(path, it, doc.size) }
        chunk ?: return fail("cannot open: $path")
        val start = from + chunk.skipLead
        val next = start + chunk.length
        JSONObject().put("ok", true).put("path", path).put("offset", start).put("nextOffset", next).put("truncated", chunk.more)
            .also { if (doc.size >= 0) it.put("size", doc.size) }
            .put("text", String(chunk.bytes, chunk.skipLead, chunk.length, Charsets.UTF_8)).toString()
    } catch (e: Exception) {
        fail("read failed: ${e.message}")
    }
    }

    /** Write text (UTF-8) to path, creating missing folders and the file, replacing existing content. */
    fun write(ctx: Context, label: String, path: String, text: String): String { return try {
        val tree = liveTree(ctx, label) ?: return noGrant(label)
        val segs = segments(path)
        if (segs.isEmpty()) return fail("path is empty")
        var parent = Doc(DocumentsContract.getTreeDocumentId(tree), DocumentsContract.Document.MIME_TYPE_DIR, -1)
        for (dir in segs.dropLast(1)) {
            val next = children(ctx, tree, parent.id)[dir]
            parent = if (next != null) next else {
                val made = DocumentsContract.createDocument(ctx.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, parent.id), DocumentsContract.Document.MIME_TYPE_DIR, dir)
                    ?: return fail("cannot create folder: $dir")
                Doc(DocumentsContract.getDocumentId(made), DocumentsContract.Document.MIME_TYPE_DIR, -1)
            }
            if (!isDir(parent)) return fail("not a folder: $dir")
        }
        val name = segs.last()
        val existing = children(ctx, tree, parent.id)[name]
        val target = if (existing != null) {
            DocumentsContract.buildDocumentUriUsingTree(tree, existing.id)
        } else {
            DocumentsContract.createDocument(ctx.contentResolver,
                DocumentsContract.buildDocumentUriUsingTree(tree, parent.id), "application/octet-stream", name)
                ?: return fail("cannot create file: $name")
        }
        val data = text.toByteArray(Charsets.UTF_8)
        ctx.contentResolver.openOutputStream(target, "wt")?.use { it.write(data) } ?: return fail("cannot open for write: $path")
        // SAF providers can accept/close a stream without preserving the requested bytes.
        // Treat a failed read-back as unconfirmed, not as a successful write.
        val verified = try {
            ctx.contentResolver.openInputStream(target)?.use { input ->
                val buf = ByteArray(8192)
                var offset = 0
                while (offset < data.size) {
                    val count = input.read(buf, 0, minOf(buf.size, data.size - offset))
                    if (count <= 0 || (0 until count).any { buf[it] != data[offset + it] }) return@use false
                    offset += count
                }
                input.read() == -1
            } == true
        } catch (_: Exception) { false }
        if (!verified) return fail("write was requested but its bytes could not be verified: $path")
        JSONObject().put("ok", true).put("path", path).put("bytes", data.size).put("verified", true).toString()
    } catch (e: Exception) {
        fail("write failed: ${e.message}")
    }
    }

    private const val GRANT_CHANNEL_ID = "appbot_saf_grant"
    private const val GRANT_NOTIF_ID = 8766

    /** Android 10+ can silently drop a startActivity() from a background process (no exception,
     *  no picker either -- exactly the owner's report). A full-screen-intent notification is the
     *  one officially documented way back to the foreground that does not depend on which exact
     *  background-activity-start exemption this process happens to hold at the moment. */
    private fun notifyGrantNeeded(ctx: Context, label: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(GRANT_CHANNEL_ID, "WKAppBot folder access", NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(ctx, label.hashCode(),
            Intent(ctx, SafGrantActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("label", label),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, GRANT_CHANNEL_ID)
            .setContentTitle("WKAppBot needs a folder")
            .setContentText("Tap to pick the '$label' folder for the connected AI")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { nm.notify(GRANT_NOTIF_ID, n) } catch (_: Exception) {}
    }

    /** The grant arrived: drop the reminder, whose heads-up otherwise stays over the screen and takes the owner's taps. */
    fun clearGrantNotice(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.cancel(GRANT_NOTIF_ID)
    }

    /** Start the system folder picker for a label: tries a direct foreground start first, and
     *  always also arms the notification fallback, since a direct start that does not throw is
     *  not proof the picker actually became visible. `launched` reflects only the direct attempt. */
    fun launchGrant(ctx: Context, label: String): String {
        val launched = try {
            ctx.startActivity(Intent(ctx, SafGrantActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("label", label))
            true
        } catch (_: Exception) {
            false
        }
        notifyGrantNeeded(ctx, label)
        return JSONObject().put("ok", true).put("launched", launched).put("label", label)
            .put("note", "pick the folder in the system picker and tap Use this folder, then Allow -- " +
                "if it did not open, tap the 'WKAppBot needs a folder' notification").toString()
    }
}

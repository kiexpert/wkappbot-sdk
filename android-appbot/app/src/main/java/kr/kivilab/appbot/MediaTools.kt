package kr.kivilab.appbot

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Read-only MediaStore tools (owner 2026-12-08 parity item 3): list the owner's photo/video
 * library and read back one image, downscaled for an AI to look at. Gated on the same runtime
 * permissions perm_request already manages (media_images / media_video) -- never bypasses them.
 */
object MediaTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun num(desc: String) = JSONObject().put("type", "integer").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("media_list", "List the photo/video library (MediaStore), newest first; paged", JSONObject()
            .put("type", str("images, videos or all (default all)"))
            .put("album", str("Filter by album (bucket) display name"))
            .put("offset", num("Rows to skip (default 0)"))
            .put("limit", num("Rows to return, max 200 (default 50)"))),
        Triple("media_read", "Read one photo as base64, downscaled to at most maxPx on its longest side. Images only -- a video id is refused.", JSONObject()
            .put("id", str("A media id from media_list"))
            .put("maxPx", num("Longest side in pixels, default 1024, max 2048"))),
        Triple("media_ocr", "Read the text in one image — or a batch of MediaStore photos by ids — on the phone with the bundled ML Kit recogniser (the same on-device engine as a11y_ocr). Input: a MediaStore photo id, a batch of media_list photo ids, or an image file (.png/.jpg/.jpeg/.webp) by path; the image is downsampled for memory, never uploaded and never stored; the recognised text goes only to the caller. Returns text, blocks (text, box in the recognised bitmap's pixels, confidence when reported), width, height, elapsedMs and source; with ids, results[] holds one such answer per id.", JSONObject()
            .put("id", JSONObject().put("type", JSONArray().put("string").put("integer")).put("description", "A media_list photo id, number or string (needs the media_images permission)"))
            .put("ids", JSONObject().put("type", "array").put("items", JSONObject().put("type", JSONArray().put("integer").put("string"))).put("description", "Batch: media_list photo ids OCR'd in one local call (e.g. 10-20 worksheet pages); answers results[] with one entry per id"))
            .put("path", str("Image file path ending in .png, .jpg, .jpeg or .webp: absolute, relative to the workspace, or inside the granted folder when label is given"))
            .put("label", str("SAF folder label from saf_grant; with label, path is read inside that granted folder (like saf_read)"))
            .put("lang", str("korean (default; reads Korean and Latin) or latin"))),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()

    /** keeps needsPermission and triggers perm_request's dialog once (launched true/false). */
    internal fun needsPermission(ctx: Context, names: List<String>): String = PermAutoRequest.attach(
        JSONObject().put("ok", false).put("needsPermission", JSONArray(names))
            .put("error", "call perm_request for: ${names.joinToString(", ")}"), names) { name ->
        JSONObject(DevicePerms.launchRequest(ctx, name)).optBoolean("launched")
    }.toString()

    internal fun granted(ctx: Context, name: String): Boolean {
        val p = DevicePerms.resolve(name) ?: return true // not required on this Android version
        return ctx.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun call(ctx: Context, name: String, a: JSONObject): String? = when (name) {
        "media_list" -> list(ctx, a.optString("type").ifBlank { "all" }, a.optString("album"),
            a.optInt("offset", 0).coerceAtLeast(0), a.optInt("limit", 50).coerceIn(1, 200))
        "media_read" -> read(ctx, a.optString("id"), a.optInt("maxPx", 1024).coerceIn(64, 2048))
        "media_ocr" -> MediaOcr.run(ctx, a)
        else -> null
    }

    private fun list(ctx: Context, type: String, album: String, offset: Int, limit: Int): String {
        val wantImages = type != "videos"
        val wantVideos = type != "images"
        val hasImages = wantImages && granted(ctx, "media_images")
        val hasVideos = wantVideos && granted(ctx, "media_video")
        if (!hasImages && !hasVideos) {
            return needsPermission(ctx, listOfNotNull(
                "media_images".takeIf { wantImages }, "media_video".takeIf { wantVideos }))
        }
        val types = listOfNotNull(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.takeIf { hasImages },
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.takeIf { hasVideos })
        val where = StringBuilder("(" + types.joinToString(" OR ") { "${MediaStore.Files.FileColumns.MEDIA_TYPE}=?" } + ")")
        val args = types.map { it.toString() }.toMutableList()
        if (album.isNotBlank()) {
            where.append(" AND ${MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME}=?")
            args.add(album)
        }
        val cols = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME, MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.SIZE, MediaStore.Files.FileColumns.MEDIA_TYPE)
        // From API 30 the media provider refuses LIMIT in the sort order ("Invalid token LIMIT"): paging goes in the query
        // arguments there. Older versions have no such arguments and take it in the string.
        val order = "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
        val uri = MediaStore.Files.getContentUri("external")
        val out = JSONArray()
        try {
            val rows = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ctx.contentResolver.query(uri, cols, Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where.toString())
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toTypedArray())
                    putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, order)
                    putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                    putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
                }, null)
            } else {
                ctx.contentResolver.query(uri, cols, where.toString(), args.toTypedArray(), "$order LIMIT $limit OFFSET $offset")
            }
            rows?.use { c ->
                    while (c.moveToNext()) {
                        val mt = c.getInt(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE))
                        out.put(JSONObject()
                            .put("id", c.getLong(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)))
                            .put("name", c.getString(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)) ?: "")
                            .put("bucket", c.getString(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)) ?: "")
                            .put("dateAddedEpochSec", c.getLong(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)))
                            .put("size", c.getLong(c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)))
                            .put("mediaType", if (mt == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) "video" else "image"))
                    }
                }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "media_list failed: ${e.message}").toString()
        }
        return JSONObject().put("ok", true).put("type", type).put("album", album).put("offset", offset).put("limit", limit)
            .put("entries", out).toString()
    }

    private fun read(ctx: Context, id: String, maxPx: Int): String {
        val rowId = id.trim().toLongOrNull() ?: return JSONObject().put("ok", false).put("error", "id must be a media_list id").toString()
        if (rowId <= 0L) return JSONObject().put("ok", false).put("error", "id must be a media_list id").toString()
        if (!granted(ctx, "media_images")) return needsPermission(ctx, listOf("media_images"))
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId)
        return try {
            val orientation = try {
                ctx.contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
            // Decode bounds first so a large original is never fully loaded at full resolution.
            // decodeStream returns null when inJustDecodeBounds is set (bounds only), so the open must be checked on its own:
            // testing the decoder's null here made every valid id answer "image not found or not readable".
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsIn = ctx.contentResolver.openInputStream(uri)
                ?: return JSONObject().put("ok", false).put("error", "image not found or not readable: $id").toString()
            boundsIn.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                return JSONObject().put("ok", false).put("error", "image not found or not readable: $id").toString()
            val sample = MediaOcrCore.sampleSize(bounds.outWidth, bounds.outHeight, maxPx)
            val decoded = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return JSONObject().put("ok", false).put("error", "decode failed: $id").toString()
            val rotated = if (orientation == ExifInterface.ORIENTATION_NORMAL) decoded else {
                val deg = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (deg == 0f) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height,
                    Matrix().apply { postRotate(deg) }, true).also { decoded.recycle() }
            }
            val longest = maxOf(rotated.width, rotated.height)
            val final = if (longest <= maxPx) rotated else {
                val scale = maxPx.toFloat() / longest
                Bitmap.createScaledBitmap(rotated, (rotated.width * scale).toInt().coerceAtLeast(1),
                    (rotated.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== rotated) rotated.recycle() }
            }
            val w = final.width
            val h = final.height
            val out = ByteArrayOutputStream()
            final.compress(Bitmap.CompressFormat.JPEG, 85, out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            final.recycle()
            JSONObject().put("ok", true).put("id", id).put("mime", "image/jpeg")
                .put("width", w).put("height", h).put("base64", b64).toString()
        } catch (e: OutOfMemoryError) {
            JSONObject().put("ok", false).put("error", "out_of_memory: the image is too large to decode on this device").toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "media_read failed: ${e.message}").toString()
        }
    }
}

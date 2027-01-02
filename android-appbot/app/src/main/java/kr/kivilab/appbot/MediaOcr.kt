package kr.kivilab.appbot

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * media_ocr: reads the text of one image — or a batch of MediaStore photos by `ids` — with the same bundled on-device ML Kit recogniser as
 * a11y_ocr ([OnDeviceOcr]). An image is a MediaStore photo (`id`/`ids`, needs media_images) or a .png/.jpg/.jpeg/.webp file: an absolute path,
 * a path relative to the workspace (workDir), or `label` + `path` inside a SAF-granted folder. Nothing is uploaded, nothing is stored and no
 * screen is captured or switched: the recognised text is returned only to the client that called the tool. The bitmap is downsampled on decode
 * (OOM guard) and capped at [OcrLayout.MAX_EDGE] before recognition.
 */
object MediaOcr {
    fun run(ctx: Context, a: JSONObject): String {
        val started = SystemClock.elapsedRealtime()
        fun fail(msg: String) = JSONObject().put("ok", false).put("error", msg).toString()
        val lang = OnDeviceOcr.normalizeLang(a.optString("lang", "korean"))
            ?: return fail("lang must be korean (reads Korean and Latin) or latin.")
        val idsRaw = if (a.has("ids") && !a.isNull("ids")) a.opt("ids") else null
        val idRaw = if (a.has("id") && !a.isNull("id")) a.opt("id") else null
        val path = (a.opt("path") as? String)?.trim().orEmpty()
        val label = (a.opt("label") as? String)?.trim().orEmpty()

        if (idsRaw != null) {
            if (idRaw != null || path.isNotEmpty() || label.isNotEmpty()) return fail("pass ids, or id/path, not both")
            val arr = idsRaw as? JSONArray ?: return fail("ids must be an array of media_list photo ids")
            if (arr.length() == 0) return fail("ids is empty: pass at least one media_list photo id")
            if (!MediaTools.granted(ctx, "media_images")) return MediaTools.needsPermission(listOf("media_images"))
            val results = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) results.add(idResult(ctx, arr.opt(i), lang, started))
            return MediaOcrCore.batchJson(results, lang, SystemClock.elapsedRealtime() - started).toString()
        }
        if (idRaw != null && (path.isNotEmpty() || label.isNotEmpty())) return fail("pass either id or path, not both")
        if (idRaw == null && path.isEmpty()) return fail("pass ids (media_list photo ids), id (one media_list photo id) or path (an image file: .png, .jpg, .jpeg, .webp)")

        if (idRaw != null) {
            if (!MediaTools.granted(ctx, "media_images")) return MediaTools.needsPermission(listOf("media_images"))
            return idResult(ctx, idRaw, lang, started).toString()
        }

        MediaOcrCore.pathProblem(path)?.let { return fail(it) }
        val open: () -> InputStream?
        val source: String
        if (label.isNotEmpty()) {
            if (!SafStore.hasGrant(ctx, label))
                return JSONObject().put("ok", false).put("needsGrant", true)
                    .put("error", "no folder grant for '$label'; call saf_grant and pick the folder once").toString()
            val uri = SafStore.fileUri(ctx, label, path)
                ?: return fail("file not found in the granted folder '$label': $path")
            open = { ctx.contentResolver.openInputStream(uri) }
            source = "saf:$label:$path"
        } else {
            val file = if (path.startsWith("/")) java.io.File(path) else java.io.File(ExecTool.workDir(ctx), path)
            if (!file.isFile || !file.canRead()) return fail("image file not found: $path")
            open = { java.io.FileInputStream(file) }
            source = if (path.startsWith("/")) "file:$path" else "workspace:$path"
        }
        return ocrOpen(open, source, lang, started, "image not readable or not an image").toString()
    }

    /** One MediaStore photo from its id; a bad id becomes `{ok:false,...}` so one bad entry does not fail a batch. */
    private fun idResult(ctx: Context, raw: Any?, lang: String, started: Long): JSONObject {
        val rowId = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
        if (rowId == null || rowId <= 0L)
            return JSONObject().put("ok", false).put("id", raw?.toString() ?: "").put("error", "id must be a media_list photo id")
        val uri: Uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId)
        return ocrOpen({ ctx.contentResolver.openInputStream(uri) }, "media_store:$rowId", lang, started,
            "image not found or not readable: media_store:$rowId").put("id", rowId)
    }

    /** Decodes [open] downsampled, recognises its text on device and returns the media_ocr answer; never throws. */
    private fun ocrOpen(open: () -> InputStream?, source: String, lang: String, started: Long, unreadable: String): JSONObject {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            decoded = decode(open)
                ?: return JSONObject().put("ok", false).put("error", "$unreadable: $source")
            val bitmap = OnDeviceOcr.scaled(decoded)
            scaled = bitmap
            val text = try {
                OnDeviceOcr.recognize(bitmap, lang)
            } catch (e: java.util.concurrent.TimeoutException) {
                return JSONObject().put("ok", false).put("error", "The on-device recogniser did not answer within ${OnDeviceOcr.WAIT_SECONDS} s.")
            } catch (e: Exception) {
                return JSONObject().put("ok", false).put("error", "ocr_failed: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
            }
            val lines = OnDeviceOcr.lines(text)
            return MediaOcrCore.json(lines, lang, bitmap.width, bitmap.height, SystemClock.elapsedRealtime() - started, source)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "media_ocr failed: ${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            if (scaled != null && scaled !== decoded) scaled.recycle()
            decoded?.recycle()
        }
    }

    /**
     * Decodes the image behind [open] downsampled so its longest side stays below 2 × [OcrLayout.MAX_EDGE], with the EXIF rotation applied
     * (the same orientation handling as media_read). Null when the bytes are not a readable image.
     * Like media_read, the bounds-only pass must not test the decoder's return value: decodeStream answers null (not a failure) when
     * inJustDecodeBounds is set, so only the stream open and the decoded bounds are checked.
     */
    private fun decode(open: () -> InputStream?): Bitmap? {
        val orientation = try {
            open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsIn = open() ?: return null
        boundsIn.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = MediaOcrCore.sampleSize(bounds.outWidth, bounds.outHeight)
        val decoded = open()?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val deg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg == 0f) return decoded
        return try {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(deg) }, true)
                .also { decoded.recycle() }
        } catch (e: Exception) {
            decoded.recycle()
            null
        }
    }
}

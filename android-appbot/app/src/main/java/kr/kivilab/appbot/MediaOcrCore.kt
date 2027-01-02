package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The answer of media_ocr, free of Android and ML Kit types so it can be unit-tested on the JVM: the recognised lines of one image in reading order,
 * with their box in pixels of the recognised bitmap and the confidence when the recogniser reports one, plus the file guards that do not need a device.
 */
object MediaOcrCore {
    /** The recogniser behind the blocks. Stated in every answer: the text came from pixels by a model, not from a node tree. */
    const val VIA = "mlkit-text-recognition (bundled model, on-device, offline; the image is never sent, the text goes only to the caller)"
    const val MAX_BLOCKS = 300
    val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

    /** Why [path] is not an image file media_ocr reads, or null when its extension is png, jpg, jpeg or webp (case-insensitive). */
    fun pathProblem(path: String): String? {
        val p = path.trim()
        return when {
            p.isEmpty() -> "path is empty"
            p.contains("://") -> "only a local file path is accepted; URLs are refused"
            p.substringAfterLast('/').substringAfterLast('.', "").lowercase() !in IMAGE_EXTENSIONS ->
                "not an image file: path must end in .png, .jpg, .jpeg or .webp"
            else -> null
        }
    }

    /**
     * Largest power-of-two inSampleSize whose decoded longest side is still at least [maxEdge] (so a large original is never decoded at full
     * resolution, and the bitmap handed to the recogniser is then capped at [maxEdge] by OnDeviceOcr.scaled).
     */
    fun sampleSize(width: Int, height: Int, maxEdge: Int = OcrLayout.MAX_EDGE): Int {
        if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    fun json(lines: List<OcrLayout.Line>, lang: String, width: Int, height: Int, elapsedMs: Long, source: String): JSONObject {
        val ordered = OcrLayout.reading(lines.filter { it.text.isNotBlank() })
        val shown = ordered.take(MAX_BLOCKS)
        val blocks = JSONArray()
        for (l in shown) {
            val b = JSONObject().put("text", l.text).put("box", JSONArray(listOf(l.left, l.top, l.right, l.bottom)))
            l.confidence?.takeIf { it.isFinite() }?.let { b.put("confidence", Math.round(it * 1000.0) / 1000.0) }
            blocks.put(b)
        }
        val out = JSONObject().put("ok", true).put("via", VIA).put("lang", lang).put("source", source)
            .put("width", width).put("height", height).put("elapsedMs", elapsedMs)
            .put("count", ordered.size).put("truncated", ordered.size > shown.size)
            .put("text", shown.joinToString("\n") { it.text })
            .put("blocks", blocks)
        if (shown.isEmpty()) out.put("reason", "no_text_found: the recogniser read no text in this image (a blank image, art without letters, or text too small).")
        return out
    }

    /** The answer of a `ids: [...]` batch: one per-id answer each (a failed id is ok:false with its error), total time and counts. */
    fun batchJson(results: List<JSONObject>, lang: String, elapsedMs: Long): JSONObject {
        val succeeded = results.count { it.optBoolean("ok") }
        return JSONObject().put("ok", true).put("batch", true).put("lang", lang)
            .put("count", results.size).put("succeeded", succeeded).put("elapsedMs", elapsedMs)
            .put("results", JSONArray(results))
    }
}

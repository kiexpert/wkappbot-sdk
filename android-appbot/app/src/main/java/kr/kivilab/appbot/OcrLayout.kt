package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The answer of a11y_ocr (and the shared line shape of media_ocr), free of Android and ML Kit types so it can be unit-tested on the JVM: recognised lines are mapped from the (possibly scaled and
 * cropped) bitmap back to screen pixels, ordered the way a person reads (top to bottom, left to right) and reported with the recogniser that produced them.
 */
object OcrLayout {
    /** The recogniser behind the lines. Stated in every answer: the text came from pixels by a model, not from the app's accessibility tree. */
    const val VIA = "mlkit-text-recognition (bundled model, on-device, offline; the screenshot is never sent, the text goes only to the caller)"
    const val MAX_LINES = 300
    /** Longest edge handed to the recogniser: sharper than a11y_screenshot's 1280 (small text), bounded so a big image does not exhaust memory. */
    const val MAX_EDGE = 2400

    class Line(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int, val confidence: Float? = null) {
        val centerX get() = (left + right) / 2
        val centerY get() = (top + bottom) / 2
    }

    /** A line found in a bitmap that was divided by [scale] on its way in and cut from the screen at ([offX],[offY]): back to screen pixels. */
    fun toScreen(l: Line, scale: Float, offX: Int, offY: Int): Line {
        fun f(v: Int, off: Int) = Math.round(v / scale) + off
        return Line(l.text, f(l.left, offX), f(l.top, offY), f(l.right, offX), f(l.bottom, offY))
    }

    /** Reading order: lines whose tops lie within half a line height of each other count as one row, rows go top to bottom, a row goes left to right. */
    fun reading(lines: List<Line>): List<Line> {
        val byTop = lines.sortedBy { it.top }
        val rows = ArrayList<MutableList<Line>>()
        for (l in byTop) {
            val row = rows.lastOrNull()
            val first = row?.first()
            if (row != null && first != null && Math.abs(l.top - first.top) * 2 <= maxOf(1, minOf(l.bottom - l.top, first.bottom - first.top))) row.add(l)
            else rows.add(arrayListOf(l))
        }
        return rows.flatMap { r -> r.sortedBy { it.left } }
    }

    fun json(lines: List<Line>, lang: String, width: Int, height: Int): JSONObject {
        val ordered = reading(lines.filter { it.text.isNotBlank() })
        val shown = ordered.take(MAX_LINES)
        val out = JSONObject().put("ok", true).put("via", VIA).put("lang", lang).put("width", width).put("height", height)
            .put("count", ordered.size).put("truncated", ordered.size > shown.size)
            .put("lines", JSONArray(shown.map { JSONObject().put("text", it.text).put("x", it.centerX).put("y", it.centerY)
                .put("box", JSONArray(listOf(it.left, it.top, it.right, it.bottom))) }))
        if (shown.isEmpty()) out.put("reason", "no_text_found: the recogniser read no text in this image (a blank or secure window, art without letters, or text too small); look at a11y_screenshot yourself.")
        return out
    }
}

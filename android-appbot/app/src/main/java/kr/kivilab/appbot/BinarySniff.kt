package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Recognises an unmistakably binary file from its leading bytes, before SafStore.read decodes
 * them as UTF-8 text, and builds the structured answer returned in place of a garbled dump.
 *
 * A file is binary when its head starts with a known binary signature (PNG, JPEG, GIF, WebP,
 * PDF, ZIP, GZIP, ELF, ISO-BMFF) or when a NUL byte appears in the first 8 KiB (the same rule
 * git uses; UTF-8 text, including Hangul and emoji, contains no NUL byte). Anything else --
 * code, Markdown, JSON, CSV, logs -- returns null and stays on the unchanged UTF-8 text path.
 */
object BinarySniff {
    /** Bytes inspected for magic numbers and image dimensions. */
    const val SAMPLE_BYTES = 64 * 1024
    private const val NUL_WINDOW = 8 * 1024

    /** [width]/[height] are -1 when the format has none (or the head did not hold them). */
    class Info(val format: String, val mime: String, val width: Int = -1, val height: Int = -1)

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun be16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun be32(b: ByteArray, i: Int) = (u8(b, i) shl 24) or (u8(b, i + 1) shl 16) or (u8(b, i + 2) shl 8) or u8(b, i + 3)
    private fun le16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    private fun le24(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8) or (u8(b, i + 2) shl 16)
    private fun le32(b: ByteArray, i: Int) = le24(b, i) or (u8(b, i + 3) shl 24)

    private fun bytesAt(b: ByteArray, n: Int, at: Int, vararg sig: Int): Boolean {
        if (n < at + sig.size) return false
        for (k in sig.indices) if (u8(b, at + k) != sig[k]) return false
        return true
    }

    private fun ascii(b: ByteArray, n: Int, at: Int, s: String): Boolean {
        if (n < at + s.length) return false
        for (k in s.indices) if (u8(b, at + k) != s[k].code) return false
        return true
    }

    /** The binary format of the first [length] bytes of [bytes], or null for text. */
    fun detect(bytes: ByteArray, length: Int = bytes.size): Info? {
        val n = minOf(length, bytes.size)
        if (n <= 0) return null
        if (bytesAt(bytes, n, 0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            var w = -1; var h = -1
            if (n >= 24 && ascii(bytes, n, 12, "IHDR")) { w = be32(bytes, 16); h = be32(bytes, 20) }
            return Info("png", "image/png", w, h)
        }
        if (bytesAt(bytes, n, 0, 0xFF, 0xD8, 0xFF)) {
            val (w, h) = jpegSize(bytes, n)
            return Info("jpeg", "image/jpeg", w, h)
        }
        if (ascii(bytes, n, 0, "GIF87a") || ascii(bytes, n, 0, "GIF89a"))
            return if (n >= 10) Info("gif", "image/gif", le16(bytes, 6), le16(bytes, 8)) else Info("gif", "image/gif")
        if (ascii(bytes, n, 0, "RIFF") && ascii(bytes, n, 8, "WEBP")) {
            val (w, h) = webpSize(bytes, n)
            return Info("webp", "image/webp", w, h)
        }
        if (ascii(bytes, n, 0, "%PDF-")) return Info("pdf", "application/pdf")
        if (bytesAt(bytes, n, 0, 0x50, 0x4B, 0x03, 0x04) || bytesAt(bytes, n, 0, 0x50, 0x4B, 0x05, 0x06) ||
            bytesAt(bytes, n, 0, 0x50, 0x4B, 0x07, 0x08)) return Info("zip", "application/zip")
        if (bytesAt(bytes, n, 0, 0x1F, 0x8B)) return Info("gzip", "application/gzip")
        if (bytesAt(bytes, n, 0, 0x7F, 0x45, 0x4C, 0x46)) return Info("elf", "application/x-elf")
        // ISO-BMFF (MP4/MOV/M4A/HEIC/AVIF): a leading 4-byte box size (high bytes 0 for the small ftyp box) and "ftyp".
        if (n >= 12 && u8(bytes, 0) == 0 && u8(bytes, 1) == 0 && u8(bytes, 2) == 0 && ascii(bytes, n, 4, "ftyp"))
            return isoBmff(bytes, n)
        // Unknown binary: a NUL byte in the first 8 KiB is the marker git also uses; UTF-8 text never has one.
        val w = minOf(n, NUL_WINDOW)
        for (i in 0 until w) if (bytes[i].toInt() == 0) return Info("binary", "application/octet-stream")
        return null
    }

    /** Brand at bytes 8..11 of the ftyp box picks the specific image/audio MIME before the MP4 default. */
    private fun isoBmff(b: ByteArray, n: Int): Info = when {
        ascii(b, n, 8, "heic") || ascii(b, n, 8, "heix") || ascii(b, n, 8, "hevc") || ascii(b, n, 8, "hevx") -> Info("heic", "image/heic")
        ascii(b, n, 8, "mif1") || ascii(b, n, 8, "msf1") -> Info("heif", "image/heif")
        ascii(b, n, 8, "avif") || ascii(b, n, 8, "avis") -> Info("avif", "image/avif")
        ascii(b, n, 8, "M4A ") || ascii(b, n, 8, "M4B ") -> Info("m4a", "audio/mp4")
        else -> Info("mp4", "video/mp4")
    }

    /** JPEG width/height from the first Start-Of-Frame segment in the inspected head; -1 when absent or malformed. */
    private fun jpegSize(b: ByteArray, n: Int): Pair<Int, Int> {
        var i = 2
        while (i + 1 < n) {
            if (u8(b, i) != 0xFF) { i++; continue }
            val m = u8(b, i + 1)
            if (m == 0xFF) { i++; continue }
            if (m == 0xD8 || m == 0x01 || m in 0xD0..0xD7) { i += 2; continue }
            if (m == 0xD9 || m == 0xDA) break
            if (i + 4 > n) break
            val len = be16(b, i + 2)
            if (len < 2) break
            when (m) {
                0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF ->
                    // SOF length covers length(2) + precision(1) + height(2) + width(2) + components >= 1
                    return if (len >= 7 && i + 9 <= n) Pair(be16(b, i + 7), be16(b, i + 5)) else Pair(-1, -1)
            }
            i += 2 + len
        }
        return Pair(-1, -1)
    }

    /** WebP width/height from a valid VP8X / VP8 (lossy) / VP8L (lossless) chunk header; -1 when absent or malformed. */
    private fun webpSize(b: ByteArray, n: Int): Pair<Int, Int> {
        if (n < 16) return Pair(-1, -1)
        if (ascii(b, n, 12, "VP8X") && n >= 30) return Pair(le24(b, 24) + 1, le24(b, 27) + 1)
        // Lossy: frame tag (3) + keyframe start code 9D 01 2A, then 14-bit width and height (little endian)
        if (ascii(b, n, 12, "VP8 ") && n >= 30 && bytesAt(b, n, 23, 0x9D, 0x01, 0x2A))
            return Pair(le16(b, 26) and 0x3FFF, le16(b, 28) and 0x3FFF)
        // Lossless: signature 0x2F, then 14-bit (width-1) and 14-bit (height-1)
        if (ascii(b, n, 12, "VP8L") && n >= 25 && u8(b, 20) == 0x2F) {
            val v = le32(b, 21)
            return Pair((v and 0x3FFF) + 1, ((v ushr 14) and 0x3FFF) + 1)
        }
        return Pair(-1, -1)
    }

    /** Reading guidance for this format: OCR/photo tools only where they can actually open it. */
    fun hint(info: Info): String = when (info.format) {
        "png", "jpeg", "webp" -> "This is a binary image file, not UTF-8 text, so saf_read / file read does not return its bytes. " +
            "To read text in the image use media_ocr {path, label} (on-device OCR); to see a MediaStore photo use media_read {id} from media_list."
        "gif", "heic", "heif", "avif" -> "This is a binary image file, not UTF-8 text, so saf_read / file read does not return its bytes. " +
            "To see a MediaStore photo use media_read {id} from media_list."
        else -> "This is a binary file (${info.format}), not UTF-8 text, so saf_read / file read does not return its bytes."
    }

    /** The structured answer replacing a garbled decode: ok:false, error binary_file, format/mime/bytes, dimensions when known, and the reading hint. */
    fun answer(path: String, info: Info, bytes: Long = -1): String {
        val o = JSONObject().put("ok", false).put("error", "binary_file").put("path", path)
            .put("format", info.format).put("mime", info.mime)
        if (bytes >= 0) o.put("bytes", bytes)
        if (info.width > 0 && info.height > 0) o.put("width", info.width).put("height", info.height)
        return o.put("hint", hint(info)).toString()
    }
}

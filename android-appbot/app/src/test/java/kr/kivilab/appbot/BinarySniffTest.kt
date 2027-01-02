package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BinarySniffTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun png(w: Int, h: Int) = bytes(
        0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
        0x49, 0x48, 0x44, 0x52, w ushr 24, w ushr 16, w ushr 8, w,
        h ushr 24, h ushr 16, h ushr 8, h, 0x08, 0x06, 0x00, 0x00, 0x00)

    private val jpeg = bytes(
        0xFF, 0xD8,
        0xFF, 0xE0, 0x00, 0x10, 'J'.code, 'F'.code, 'I'.code, 'F'.code, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0,
        0xFF, 0xC0, 0x00, 0x11, 0x08, 0x09, 0x60, 0x04, 0x38, 0x03, 0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01)

    @Test fun pngMagicIsBinaryWithItsSizeAndDimensions() {
        val i = BinarySniff.detect(png(1080, 2400))
        assertNotNull(i)
        assertEquals("png", i!!.format); assertEquals("image/png", i.mime)
        assertEquals(1080, i.width); assertEquals(2400, i.height)
    }

    @Test fun jpegMagicIsBinaryWithTheStartOfFrameDimensions() {
        val i = BinarySniff.detect(jpeg)
        assertNotNull(i)
        assertEquals("jpeg", i!!.format); assertEquals("image/jpeg", i.mime)
        assertEquals(1080, i.width); assertEquals(2400, i.height)
    }

    @Test fun gifWebpAndPdfAreBinary() {
        val gif = bytes('G'.code, 'I'.code, 'F'.code, '8'.code, '9'.code, 'a'.code, 0x40, 0x01, 0xC8, 0x00, 0, 0)
        val g = BinarySniff.detect(gif)!!
        assertEquals("gif", g.format); assertEquals(320, g.width); assertEquals(200, g.height)
        // RIFF....WEBP VP8X (canvas 800x600)
        val webp = bytes('R'.code, 'I'.code, 'F'.code, 'F'.code, 0x40, 0, 0, 0, 'W'.code, 'E'.code, 'B'.code, 'P'.code,
            'V'.code, 'P'.code, '8'.code, 'X'.code, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0x1F, 0x03, 0x00, 0x57, 0x02, 0x00)
        val w = BinarySniff.detect(webp)!!
        assertEquals("webp", w.format); assertEquals("image/webp", w.mime); assertEquals(800, w.width); assertEquals(600, w.height)
        // Lossy VP8 without the 9D 01 2A keyframe start code reports no dimensions (still webp).
        val badVp8 = bytes('R'.code, 'I'.code, 'F'.code, 'F'.code, 0x40, 0, 0, 0, 'W'.code, 'E'.code, 'B'.code, 'P'.code,
            'V'.code, 'P'.code, '8'.code, ' '.code, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals("webp", BinarySniff.detect(badVp8)!!.format)
        assertEquals(-1, BinarySniff.detect(badVp8)!!.width)
        val pdf = "%PDF-1.7\n%âãÏÓ\n1 0 obj\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals("pdf", BinarySniff.detect(pdf)!!.format)
    }

    @Test fun isoBmffBrandPicksTheSpecificMime() {
        fun box(brand: String) = (byteArrayOf(0, 0, 0, 0x18) + "ftyp".toByteArray() + brand.toByteArray() + ByteArray(16))
        val heic = BinarySniff.detect(box("heic"))!!
        assertEquals("heic", heic.format); assertEquals("image/heic", heic.mime)
        assertEquals("image/avif", BinarySniff.detect(box("avif"))!!.mime)
        assertEquals("audio/mp4", BinarySniff.detect(box("M4A "))!!.mime)
        val mp4 = BinarySniff.detect(box("isom"))!!
        assertEquals("mp4", mp4.format); assertEquals("video/mp4", mp4.mime)
    }

    @Test fun anUnknownBinaryIsRecognisedByAsingleNulByteInTheHead() {
        val blob = ByteArray(4096) { 'a'.code.toByte() }
        blob[3000] = 0
        val b = BinarySniff.detect(blob)
        assertNotNull(b)
        assertEquals("binary", b!!.format); assertEquals("application/octet-stream", b.mime)
        // A text file longer than 8 KiB with no NUL in the window is still text.
        val longText = "가나다 abc 한글 😀\n".repeat(2000).toByteArray(Charsets.UTF_8)
        assertNull(BinarySniff.detect(longText))
    }

    @Test fun utf8TextCodeJsonCsvLogsKoreanAndEmojiStayText() {
        val texts = listOf(
            "fn main() {\n    println!(\"hello\");\n}\n",
            "# 제목\n- 한글 항목 😀🚀\n```kotlin\nval x = 1\n```\n",
            "{\"name\":\"김기일\",\"emoji\":\"😀\",\"ok\":true}\n",
            "id,name,note\n1,가나다,한글 메모\n2,abc,\"quoted, comma\"\n",
            "[2027-01-02 21:00:00] INFO 서버 시작 status=ok\n")
        for (t in texts) {
            val b = t.toByteArray(Charsets.UTF_8)
            assertNull("text wrongly flagged: ${t.take(20)}", BinarySniff.detect(b))
            assertNull("text wrongly flagged at sample cap", BinarySniff.detect(b.copyOf(minOf(b.size, BinarySniff.SAMPLE_BYTES))))
        }
    }

    @Test fun answerIsStructuredAndCarriesTheReadingHint() {
        val j = JSONObject(BinarySniff.answer("wkappbot.hq/photo.png", BinarySniff.Info("png", "image/png", 1080, 2400), 372345))
        assertFalse(j.getBoolean("ok"))
        assertEquals("binary_file", j.getString("error"))
        assertEquals("wkappbot.hq/photo.png", j.getString("path"))
        assertEquals("png", j.getString("format")); assertEquals("image/png", j.getString("mime"))
        assertEquals(372345L, j.getLong("bytes"))
        assertEquals(1080, j.getInt("width")); assertEquals(2400, j.getInt("height"))
        assertTrue(j.getString("hint").contains("media_ocr")); assertTrue(j.getString("hint").contains("media_read"))
        // Non-image formats do not point at OCR, and unknown bytes are omitted when the provider size is -1.
        val noDims = JSONObject(BinarySniff.answer("doc.pdf", BinarySniff.Info("pdf", "application/pdf"), -1))
        assertFalse(noDims.has("width")); assertFalse(noDims.has("bytes"))
        assertFalse(noDims.getString("hint").contains("media_ocr"))
        assertTrue(noDims.getString("hint").contains("not UTF-8 text"))
    }
}

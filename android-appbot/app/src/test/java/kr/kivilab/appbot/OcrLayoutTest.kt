package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class OcrLayoutTest {
    private fun line(t: String, l: Int, top: Int, r: Int, b: Int) = OcrLayout.Line(t, l, top, r, b)

    @Test fun linesAreMappedFromTheScaledCropBackToScreenPixels() {
        // a window cropped at (100,200) and shrunk to half before recognition: a box at (10,20)-(50,40) in the bitmap is (120,240)-(200,280) on screen
        val s = OcrLayout.toScreen(line("hi", 10, 20, 50, 40), 0.5f, 100, 200)
        assertEquals(listOf(120, 240, 200, 280), listOf(s.left, s.top, s.right, s.bottom))
        assertEquals(160, s.centerX); assertEquals(260, s.centerY)
    }

    @Test fun readingOrderIsRowsTopToBottomThenLeftToRight() {
        val got = OcrLayout.reading(listOf(line("c", 300, 110, 340, 150), line("a", 10, 100, 60, 140), line("z", 10, 400, 60, 440), line("b", 100, 104, 150, 144)))
        assertEquals(listOf("a", "b", "c", "z"), got.map { it.text })
    }

    @Test fun theAnswerNamesTheRecogniserAndGivesTapCoordinates() {
        val j = OcrLayout.json(listOf(line("drawn, not a node", 40, 220, 840, 320)), "korean", 1080, 2400)
        assertTrue(j.getBoolean("ok")); assertTrue(j.getString("via").startsWith("mlkit-text-recognition")); assertTrue("on-device" in j.getString("via"))
        val l = j.getJSONArray("lines").getJSONObject(0)
        assertEquals("drawn, not a node", l.getString("text")); assertEquals(440, l.getInt("x")); assertEquals(270, l.getInt("y"))
        assertFalse(j.has("reason")); assertEquals(1, j.getInt("count"))
    }

    @Test fun anImageWithNoTextSaysWhyAndBlankLinesAreDropped() {
        val j = OcrLayout.json(listOf(line("  ", 0, 0, 10, 10)), "latin", 100, 100)
        assertEquals(0, j.getInt("count")); assertTrue(j.getString("reason").startsWith("no_text_found:"))
    }

    @Test fun veryLongPagesAreCappedAndSaySo() {
        val many = (0 until 400).map { line("t$it", 0, it * 10, 50, it * 10 + 8) }
        val j = OcrLayout.json(many, "latin", 100, 4000)
        assertEquals(400, j.getInt("count")); assertTrue(j.getBoolean("truncated")); assertEquals(OcrLayout.MAX_LINES, j.getJSONArray("lines").length())
    }
}

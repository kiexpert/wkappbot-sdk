package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class MediaOcrCoreTest {
    private fun line(t: String, l: Int, top: Int, r: Int, b: Int, c: Float? = null) = OcrLayout.Line(t, l, top, r, b, c)

    @Test fun theAnswerCarriesTextBlocksBoxesSizeTimeAndSource() {
        val j = MediaOcrCore.json(
            listOf(line("second", 10, 220, 180, 280, 0.8754f), line("first", 10, 100, 150, 160, null)),
            "korean", 1080, 1920, 812L, "media_store:42")
        assertTrue(j.getBoolean("ok"))
        assertEquals("korean", j.getString("lang"))
        assertEquals("media_store:42", j.getString("source"))
        assertEquals(1080, j.getInt("width")); assertEquals(1920, j.getInt("height"))
        assertEquals(812L, j.getLong("elapsedMs"))
        assertEquals(2, j.getInt("count")); assertFalse(j.getBoolean("truncated"))
        // reading order: top to bottom, so "first" comes before "second"
        assertEquals("first\nsecond", j.getString("text"))
        val blocks = j.getJSONArray("blocks")
        assertEquals("first", blocks.getJSONObject(0).getString("text"))
        assertEquals(listOf(10, 100, 150, 160), (0..3).map { blocks.getJSONObject(0).getJSONArray("box").getInt(it) })
        assertFalse("no confidence when the recogniser reports none", blocks.getJSONObject(0).has("confidence"))
        assertEquals(0.875, blocks.getJSONObject(1).getDouble("confidence"), 0.0001)
        assertTrue(j.getString("via").startsWith("mlkit-text-recognition"))
        assertFalse(j.has("reason"))
    }

    @Test fun theNoTextAnswerSaysWhyAndIsStillOk() {
        val j = MediaOcrCore.json(listOf(line("  ", 0, 0, 10, 10)), "latin", 100, 100, 5L, "file:/x.png")
        assertTrue(j.getBoolean("ok"))
        assertEquals("", j.getString("text"))
        assertEquals(0, j.getJSONArray("blocks").length())
        assertTrue(j.getString("reason").startsWith("no_text_found:"))
    }

    @Test fun veryLongPagesAreCappedAndSaySo() {
        val many = (0 until 400).map { line("t$it", 0, it * 10, 50, it * 10 + 8) }
        val j = MediaOcrCore.json(many, "latin", 100, 4000, 1L, "saf:documents:a.png")
        assertEquals(400, j.getInt("count")); assertTrue(j.getBoolean("truncated"))
        assertEquals(MediaOcrCore.MAX_BLOCKS, j.getJSONArray("blocks").length())
    }

    @Test fun onlyImageExtensionsAreAcceptedForAPath() {
        assertNull(MediaOcrCore.pathProblem("a/b/photo.PNG"))
        assertNull(MediaOcrCore.pathProblem("x.jpg")); assertNull(MediaOcrCore.pathProblem("x.jpeg")); assertNull(MediaOcrCore.pathProblem("x.webp"))
        assertTrue(MediaOcrCore.pathProblem("x.txt")!!.contains(".png"))
        assertTrue(MediaOcrCore.pathProblem("x")!!.contains(".png"))
        assertTrue(MediaOcrCore.pathProblem("")!!.contains("empty"))
        assertTrue(MediaOcrCore.pathProblem("https://example.com/a.png")!!.contains("URL"))
    }

    @Test fun largeOriginalsAreSampledDownByPow2BeforeDecode() {
        assertEquals(1, MediaOcrCore.sampleSize(1000, 800))
        assertEquals(1, MediaOcrCore.sampleSize(2400, 1800))
        assertEquals(2, MediaOcrCore.sampleSize(4800, 3600))
        assertEquals(2, MediaOcrCore.sampleSize(5000, 3000))
        assertEquals(4, MediaOcrCore.sampleSize(9600, 2400))
        assertEquals(1, MediaOcrCore.sampleSize(0, 0))
    }

    @Test fun aBatchAnswerKeepsEveryIdAndCountsTheFailures() {
        val one = MediaOcrCore.json(listOf(line("page one", 0, 0, 90, 20)), "korean", 800, 600, 120L, "media_store:1").put("id", 1)
        val bad = org.json.JSONObject().put("ok", false).put("id", "x").put("error", "id must be a media_list photo id")
        val j = MediaOcrCore.batchJson(listOf(one, bad), "korean", 450L)
        assertTrue(j.getBoolean("ok")); assertTrue(j.getBoolean("batch"))
        assertEquals(2, j.getInt("count")); assertEquals(1, j.getInt("succeeded")); assertEquals(450L, j.getLong("elapsedMs"))
        val r = j.getJSONArray("results")
        assertEquals("page one", r.getJSONObject(0).getString("text")); assertEquals(1, r.getJSONObject(0).getInt("id"))
        assertFalse(r.getJSONObject(1).getBoolean("ok")); assertEquals("x", r.getJSONObject(1).getString("id"))
    }

    @Test fun aNonFiniteConfidenceIsOmitted() {
        val j = MediaOcrCore.json(listOf(line("x", 0, 0, 10, 10, Float.NaN)), "latin", 10, 10, 1L, "file:/x.png")
        assertFalse(j.getJSONArray("blocks").getJSONObject(0).has("confidence"))
    }
}

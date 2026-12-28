package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class Utf8ChunkTest {
    private val text = "가나다 abc 한글 😀 end\n".repeat(500)
    private val all = text.toByteArray(Charsets.UTF_8)

    /** Reads [all] the way SafStore.read does: skip to the offset, read want+4 bytes, cut. */
    private fun page(off: Long, want: Int): Triple<String, Long, Boolean> {
        val from = off.toInt()
        val buf = all.copyOfRange(from, minOf(all.size, from + want + 4))
        val c = Utf8Chunk.cut(buf, buf.size, want, off)
        return Triple(String(c.bytes, c.skipLead, c.length, Charsets.UTF_8), off + c.skipLead + c.length, c.more)
    }

    @Test fun anyChunkSizeJoinsBackIntoTheWholeFileWithoutSplittingACharacter() {
        for (want in listOf(4, 5, 7, 100, 1001, 4096)) {
            val sb = StringBuilder(); var off = 0L; var n = 0
            while (true) {
                val (t, next, more) = page(off, want)
                assertFalse("no replacement character for want=$want at $off", t.contains('�'))
                sb.append(t); off = next; n++
                if (!more) break
                assertTrue("progress for want=$want", n < all.size + 5)
            }
            assertEquals("want=$want", text, sb.toString())
        }
    }

    @Test fun anOffsetInsideACharacterSkipsForwardToTheNextOne() {
        val off = all.indexOfFirst { it == 0xEA.toByte() } + 1L // the middle of the first Hangul syllable's 3 bytes
        val buf = all.copyOfRange(off.toInt(), minOf(all.size, off.toInt() + 20))
        val c = Utf8Chunk.cut(buf, buf.size, 16, off)
        assertEquals(2, c.skipLead)
        assertFalse(String(c.bytes, c.skipLead, c.length, Charsets.UTF_8).contains('�'))
    }

    @Test fun aShortFileIsOneChunkAndNotTruncated() {
        val b = "hello".toByteArray()
        val c = Utf8Chunk.cut(b, b.size, 262144, 0)
        assertFalse(c.more); assertEquals(5, c.length); assertEquals(0, c.skipLead)
    }
}

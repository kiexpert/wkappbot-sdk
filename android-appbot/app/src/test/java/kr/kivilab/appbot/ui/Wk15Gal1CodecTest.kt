package kr.kivilab.appbot.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Strict `WK15GAL1` gallery container reader (fail-closed on every malformed byte). */
class Wk15Gal1CodecTest {
    private fun refusal(code: String, bytes: ByteArray) {
        try {
            Wk15Gal1Codec.decode(bytes)
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals(code, e.code)
            return
        }
        throw AssertionError("expected refusal $code")
    }

    private fun golden(): ByteArray = WkhushDecoderFixtures.gallery(listOf(
        WkhushDecoderFixtures.Ref("가", intArrayOf(7, 300, 12345, 2222), 10),
        WkhushDecoderFixtures.Ref("나", intArrayOf(1, 2, 3), null),
        WkhushDecoderFixtures.Ref("가", intArrayOf(5), 31),
    ))

    @Test fun decodesLabelsRefsAndOrtho() {
        val g = Wk15Gal1Codec.decode(golden())
        assertEquals(listOf("가", "나"), g.labels)
        assertEquals(3, g.nRefs)
        assertArrayEquals(intArrayOf(7, 300, 12345, 2222), g.refs[0].codes)
        assertEquals(0, g.refs[0].labelId)
        assertEquals(10, g.refs[0].ortho)
        assertEquals(1, g.refs[1].labelId)
        assertEquals(WkhushDecoderContract.GALLERY_ORTHO_NONE, g.refs[1].ortho)
        assertEquals(0, g.refs[2].labelId)
        assertEquals(31, g.refs[2].ortho)
        // Header is the fixed little-endian WK15GAL1 layout.
        assertEquals("WK15GAL1", String(golden(), 0, 8, Charsets.US_ASCII))
        assertEquals(1, golden()[8].toInt())
        assertEquals(2, golden()[12].toInt())
        assertEquals(3, golden()[16].toInt())
    }

    @Test fun refusesMalformedContainers() {
        val good = golden()
        refusal("gallery_invalid", ByteArray(0))
        refusal("gallery_invalid", good.copyOf(20))
        val badMagic = good.copyOf().also { it[0] = 'X'.code.toByte() }
        refusal("gallery_invalid", badMagic)
        val badVersion = good.copyOf().also { it[8] = 2 }
        refusal("gallery_invalid", badVersion)
        val badFlags = good.copyOf().also { it[20] = 1 }
        refusal("gallery_invalid", badFlags)
        val zeroRefs = good.copyOf().also { it[16] = 0 }
        refusal("gallery_invalid", zeroRefs)
        val hugeLabels = good.copyOf().also { it[12] = 0xFF.toByte(); it[13] = 0xFF.toByte() }
        refusal("gallery_invalid", hugeLabels)
        refusal("gallery_truncated", good.copyOf(good.size - 1))
        refusal("gallery_trailing_bytes", good + byteArrayOf(0))
    }

    @Test fun refusesDuplicateOrNonSyllableLabelsAndBadRefs() {
        // A label must be exactly one Hangul syllable.
        val latin = WkhushDecoderFixtures.gallery(listOf(WkhushDecoderFixtures.Ref("A", intArrayOf(1))))
        refusal("label_invalid", latin)
        val two = WkhushDecoderFixtures.gallery(listOf(WkhushDecoderFixtures.Ref("가나", intArrayOf(1))))
        refusal("label_invalid", two)
        val twoLabels = WkhushDecoderFixtures.gallery(listOf(
            WkhushDecoderFixtures.Ref("가", intArrayOf(1)), WkhushDecoderFixtures.Ref("나", intArrayOf(2))))
        val dup = twoLabels.copyOf()
        val na = "나".toByteArray(Charsets.UTF_8)
        val ga = "가".toByteArray(Charsets.UTF_8)
        for (i in dup.indices) if (i + na.size <= dup.size && na.indices.all { dup[i + it] == na[it] }) {
            for (k in ga.indices) dup[i + k] = ga[k]
        }
        refusal("label_duplicate", dup)
        // A code with bit 15 set is not a base15 gallery code.
        val highCode = WkhushDecoderFixtures.gallery(listOf(WkhushDecoderFixtures.Ref("가", intArrayOf(1))))
        val base = WkhushDecoderContract.GALLERY_HEADER_BYTES + 2 + 3
        highCode[base + 9] = 0x00; highCode[base + 10] = 0x80.toByte()
        refusal("gallery_invalid", highCode)
        // ortho word must be 0..31 or 0xFFFF.
        val badOrtho = WkhushDecoderFixtures.gallery(listOf(WkhushDecoderFixtures.Ref("가", intArrayOf(1))))
        badOrtho[base + 6] = 0x20
        refusal("gallery_invalid", badOrtho)
    }
}

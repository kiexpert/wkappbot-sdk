package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class CompactAcousticDisplayCodecTest {
    @Test fun losslessAndLegacyCompatible() {
        val alphabet = "·▁▂▃▄⠁⠃⠇⡇"
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        fun check(g: String) {
            val raw = ByteArray(g.length) { i -> val n = alphabet.indexOf(g[i]); (if (n <= 4) n else n + 12).toByte() }
            val old = b64.encodeToString(raw)
            val new = CompactAcousticDisplayCodec.encode(g)!!
            assertEquals(g, CompactAcousticDisplayCodec.decode(old))
            assertEquals(g, CompactAcousticDisplayCodec.decode(new))
            assertTrue(new.length <= old.length)
            assertEquals(g.length in 4..181, new.length < old.length)
        }
        fun walk(s: String, left: Int) { if (left == 0) { check(s); return }; for (ch in alphabet) walk(s + ch, left - 1) }
        for (n in 1..5) walk("", n)
        check(alphabet.repeat(21).take(181)); check(alphabet.repeat(21).take(182))
    }

    @Test fun malformed() {
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        fun packet(vararg n: Int) = b64.encodeToString(ByteArray(n.size) { n[it].toByte() })
        for (s in listOf("", "A", "AQ==", "AR", "BQ", packet(0xf1), packet(0xf1,0x01),
            packet(0xf1,0x01,0x2f), packet(0xf1,0x01,0x9f), packet(0xf1,0x0f,0x01), packet(0xf1,0xf1,0x01))) {
            assertNull(CompactAcousticDisplayCodec.decode(s))
        }
        assertNull(CompactAcousticDisplayCodec.encode("ㅏ"))
        assertNull(CompactAcousticDisplayCodec.encode("▁X"))
    }
}

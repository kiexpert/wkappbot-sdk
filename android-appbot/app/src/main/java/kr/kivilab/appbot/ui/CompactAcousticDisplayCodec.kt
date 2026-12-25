package kr.kivilab.appbot.ui

/** Lossless volatile acoustic UI bins, never speech, phonemes or evidence. Legacy decode remains valid. */
internal object CompactAcousticDisplayCodec {
    private const val GLYPHS = "·▁▂▃▄⠁⠃⠇⡇"
    private const val MARKER = 0xf1
    private const val ODD = 0xf
    private const val MAX_COMPACT = 181
    private val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    private val decoder = java.util.Base64.getUrlDecoder()

    fun encode(glyphs: String): String? {
        if (glyphs.isEmpty()) return null
        val compact = glyphs.length in 4..MAX_COMPACT
        val out = ByteArray(if (compact) 1 + (glyphs.length + 1) / 2 else glyphs.length)
        if (compact) out[0] = MARKER.toByte()
        for ((i, glyph) in glyphs.withIndex()) {
            val value = GLYPHS.indexOf(glyph)
            if (value < 0) return null
            if (!compact) out[i] = (if (value <= 4) value else value + 12).toByte()
            else if (i % 2 == 0) out[1 + i / 2] = ((value shl 4) or ODD).toByte()
            else {
                val j = 1 + i / 2
                out[j] = ((out[j].toInt() and 0xf0) or value).toByte()
            }
        }
        return encoder.encodeToString(out)
    }

    fun decode(code: String): String? {
        if (code.isEmpty()) return null
        val bytes = try { decoder.decode(code) } catch (_: IllegalArgumentException) { return null }
        if (bytes.isEmpty() || encoder.encodeToString(bytes) != code) return null
        if ((bytes[0].toInt() and 255) != MARKER) return buildString(bytes.size) {
            for (b in bytes) {
                val v = b.toInt() and 255
                val idx = when (v) { in 0..4 -> v; in 17..20 -> v - 12; else -> return null }
                append(GLYPHS[idx])
            }
        }
        if (bytes.size !in 3..(1 + (MAX_COMPACT + 1) / 2)) return null
        val result = buildString((bytes.size - 1) * 2) {
            for (i in 1 until bytes.size) {
                val v = bytes[i].toInt() and 255
                val high = v ushr 4
                val low = v and 15
                if (high > 8 || (low > 8 && (low != ODD || i != bytes.lastIndex))) return null
                append(GLYPHS[high])
                if (low != ODD) append(GLYPHS[low])
            }
        }
        return result.takeIf { it.length in 4..MAX_COMPACT }
    }
}

package kr.kivilab.appbot.ui

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Strict reader for the `WK15GAL1` syllable gallery container (format version 1, little-endian,
 * no padding):
 *
 * ```
 * offset  size  field
 * 0       8     magic "WK15GAL1"
 * 8       4     format_version = 1
 * 12      4     n_labels
 * 16      4     n_refs
 * 20      4     flags = 0
 * 24      ...   labels: n_labels x (u16 byte_len, utf-8 bytes)
 * ...     ...   refs:   n_refs x (u32 label_id, u16 n_codes, u16 ortho, u8 reserved = 0,
 *                                 n_codes x u16 base15 code)
 * ```
 *
 * `ortho` is the 5-bit `"cc h vv"` word (0..31) or 0xFFFF when the reference has no ortho token.
 * `code` is the 15-bit base15 word (bits 14..0). Every malformed input is refused with a fixed
 * code (`gallery_invalid`, `gallery_truncated`, `gallery_trailing_bytes`, `label_invalid`,
 * `label_duplicate`); nothing is trusted from the header counts without bounds checks.
 */
internal class Wk15Gallery(
    val labels: List<String>,
    val refs: List<Ref>,
) {
    class Ref(val labelId: Int, val codes: IntArray, val ortho: Int)

    val nLabels: Int get() = labels.size
    val nRefs: Int get() = refs.size
}

internal object Wk15Gal1Codec {
    private val MAGIC = WkhushDecoderContract.GALLERY_MAGIC.toByteArray(Charsets.US_ASCII)

    fun decode(data: ByteArray): Wk15Gallery {
        val c = WkhushDecoderContract
        if (data.size < c.GALLERY_HEADER_BYTES) c.refuse("gallery_invalid")
        for (i in MAGIC.indices) if (data[i] != MAGIC[i]) c.refuse("gallery_invalid")
        val version = u32(data, 8)
        val nLabels = u32(data, 12)
        val nRefs = u32(data, 16)
        val flags = u32(data, 20)
        if (version != c.GALLERY_FORMAT_VERSION.toLong() || flags != 0L) c.refuse("gallery_invalid")
        if (nLabels > c.GALLERY_MAX_LABELS || nRefs < 1 || nRefs > c.GALLERY_MAX_REFS) c.refuse("gallery_invalid")
        var pos = c.GALLERY_HEADER_BYTES

        val labels = ArrayList<String>(nLabels.toInt())
        val seen = HashSet<String>()
        repeat(nLabels.toInt()) {
            if (pos + 2 > data.size) c.refuse("gallery_truncated")
            val len = u16(data, pos).toInt()
            pos += 2
            if (len < 1 || len > c.GALLERY_MAX_LABEL_BYTES) {
                c.refuse(if (pos + len > data.size) "gallery_truncated" else "label_invalid")
            }
            if (pos + len > data.size) c.refuse("gallery_truncated")
            val label = decodeUtf8(data, pos, len) ?: c.refuse("label_invalid")
            pos += len
            if (!c.isHangulSyllable(label)) c.refuse("label_invalid")
            if (!seen.add(label)) c.refuse("label_duplicate")
            labels.add(label)
        }

        val refs = ArrayList<Wk15Gallery.Ref>(nRefs.toInt())
        repeat(nRefs.toInt()) {
            if (pos + 9 > data.size) c.refuse("gallery_truncated")
            val labelId = u32(data, pos)
            val nCodes = u16(data, pos + 4).toInt()
            val ortho = u16(data, pos + 6).toInt()
            val reserved = data[pos + 8].toInt() and 0xFF
            pos += 9
            if (reserved != 0 || labelId >= nLabels) c.refuse("gallery_invalid")
            if (nCodes < 1 || nCodes > c.GALLERY_MAX_CODES) c.refuse("gallery_invalid")
            if (ortho != c.GALLERY_ORTHO_NONE && ortho > 31) c.refuse("gallery_invalid")
            val need = nCodes * 2
            if (pos + need > data.size) c.refuse("gallery_truncated")
            val codes = IntArray(nCodes) { k ->
                val v = u16(data, pos + k * 2).toInt()
                if (v > 0x7FFF) c.refuse("gallery_invalid")
                v
            }
            pos += need
            refs.add(Wk15Gallery.Ref(labelId.toInt(), codes, ortho))
        }
        if (pos != data.size) c.refuse("gallery_trailing_bytes")
        return Wk15Gallery(labels, refs)
    }

    private fun u16(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFF) or
            ((data[at + 1].toLong() and 0xFF) shl 8) or
            ((data[at + 2].toLong() and 0xFF) shl 16) or
            ((data[at + 3].toLong() and 0xFF) shl 24)

    private fun decodeUtf8(data: ByteArray, offset: Int, length: Int): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(data, offset, length)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

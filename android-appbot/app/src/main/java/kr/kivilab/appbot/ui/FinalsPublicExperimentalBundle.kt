package kr.kivilab.appbot.ui

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Optional content-addressed synthetic finals references only. No recognition,
 * accepted answers, training mutation or production live integration. */
internal class FinalsPublicExperimentalBundle private constructor(
    private val features: ByteArray,
    private val featureOffsets: IntArray,
    private val pcm: ByteArray,
    private val base: ByteArray,
    private val links: ByteArray,
) {
    enum class Mode(val wire: String) { NORMAL("normal"), WHISPER_VARIANT("whisper_variant") }
    enum class Rate(val wire: String) { NORMAL("1"), FAST("1.5"), VERY_FAST("3") }
    data class Reference(
        val spelling: Char, val mode: Mode, val rate: Rate, val sourceBatch: String,
        val basePcmSha256: ByteArray, val pcmSha256: ByteArray, val samples: Int,
        val rank15Bytes: ByteArray, val rank15Sha256: ByteArray,
        val onsetPacked: ByteArray, val onsetSha256: ByteArray,
        val featureId: ByteArray,
    ) {
        val autoAccept: Boolean get() = false
        val humanConfirmed: Boolean get() = false
        val experimental: Boolean get() = true
        /** Original native little-endian rank15 observations, not invented labels. */
        fun rank15(): IntArray = IntArray(rank15Bytes.size / 2) { i ->
            (rank15Bytes[2*i].toInt() and 255) or ((rank15Bytes[2*i+1].toInt() and 255) shl 8)
        }
    }
    val labelCount get() = LABELS
    val referenceCount get() = LINKS
    val featureCount get() = FEATURES
    val pcmCount get() = PCMS

    /** Exact pre-aligned syllable reference retrieval only. Never identifies a speaker
     * or chooses an answer. Returned bytes are copies; the bank remains read-only. */
    fun referenceFor(spelling: Char, mode: Mode, rate: Rate): Reference? {
        val value = spelling.code - 0xac00
        if (value !in 0 until 11172 || value % 28 == 0) return null
        val final = value % 28
        val label = value / 28 * 27 + final - 1
        val offset = (label * 6 + mode.ordinal * 3 + rate.ordinal) * 4
        val bi = u16(links, offset)
        val pi = u16(links, offset + 2) * PCM_RECORD_BYTES
        val samples = u32(pcm, pi + 32)
        val f = featureOffsets[u16(pcm, pi + 36)]
        val length = u16(features, f)
        val rank = features.copyOfRange(f + 2, f + 2 + length)
        val onset = features.copyOfRange(f + 2 + length, f + 2 + length + 96)
        val batch = when (final) { in 1..9 -> "1-9"; in 10..18 -> "10-18"; else -> "19-27" }
        return Reference(spelling, mode, rate, batch, base.copyOfRange(bi*32, bi*32+32),
            pcm.copyOfRange(pi, pi+32), samples, rank, sha(rank), onset, sha(onset),
            featureDigest(features, f, length))
    }

    companion object {
        const val ASSET_PATH = "dictation-finals-experimental/finals-public-experimental-compact-v1.zip"
        const val PACKAGE_SHA256 = "4a2dea6a77c1e87488fce3a80addc1aa102da2198ae36a5c52659fbc6144ea5f"
        const val LOGICAL_ROWS_SHA256 = "ea1f2cce655b03f144aad0b9e32feebe2b3c074d6445c816e4f92e9a8b56d8aa"
        private const val PACKAGE_BYTES = 2455303
        private const val LABELS = 10773
        private const val LINKS = 64638
        private const val FEATURES = 23750
        private const val PCMS = 23758
        private const val BASES = 7920
        private const val PCM_RECORD_BYTES = 38
        private val DOMAIN = "WKFinalFeatureV1\u0000".toByteArray(Charsets.US_ASCII)
        private data class Member(val name: String, val bytes: Int, val hash: String)
        private val members = listOf(
            Member("manifest.json", 2563, "c90af5ee6ddc45fbf8c03cad12323d93472dbd95a09bd37b9497cd8fd94f36ee"),
            Member("features.bin", 3826474, "ec8c0e81ba143b78df3acd447580934f72984407797337162880d2cba355890c"),
            Member("pcm.bin", 902804, "c3c5da313ea4b1acf02c4622ce03ff73502b51308c18fc87081756b497edc0b2"),
            Member("base.bin", 253440, "17597f4e87b32a24cae40a763339248fb16a26644dedc017add21d21c3b66141"),
            Member("links.bin", 258552, "21f21ecbd0932464b736328268cd695cb9730b2c0d7160fb2a150b22d601e0c7"),
        )
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun matches(bytes: ByteArray, hash: String): Boolean = MessageDigest.isEqual(
            sha(bytes), hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 255) shl 8) or (b[at+1].toInt() and 255)
        private fun u32(b: ByteArray, at: Int): Int = ((b[at].toInt() and 255) shl 24) or
            ((b[at+1].toInt() and 255) shl 16) or ((b[at+2].toInt() and 255) shl 8) or (b[at+3].toInt() and 255)
        private fun ordered(a: ByteArray, ai: Int, b: ByteArray, bi: Int): Boolean {
            for (i in 0 until 32) {
                val x = a[ai+i].toInt() and 255; val y = b[bi+i].toInt() and 255
                if (x != y) return x < y
            }
            return false
        }
        private fun featureDigest(b: ByteArray, at: Int, length: Int): ByteArray =
            MessageDigest.getInstance("SHA-256").run {
                update(DOMAIN); update(byteArrayOf(0, 0, (length ushr 8).toByte(), length.toByte()))
                update(b, at + 2, length + 96); digest()
            }
        private fun readExact(input: InputStream, size: Int): ByteArray? {
            val b = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val n = input.read(b, offset, size - offset)
                if (n <= 0) return null
                offset += n
            }
            return b.takeIf { input.read() == -1 }
        }

        /** Worker-only. Bounds compressed input and every expanded member; no file
         * extraction, dynamic code, path access or untrusted JSON interpretation. */
        fun load(input: InputStream): FinalsPublicExperimentalBundle? {
            return try {
            val raw = input.use { readExact(it, PACKAGE_BYTES) } ?: return null
            if (!matches(raw, PACKAGE_SHA256)) return null
            val payload = ArrayList<ByteArray>(members.size)
            ZipInputStream(ByteArrayInputStream(raw)).use { zip ->
                for (member in members) {
                    val entry = zip.nextEntry ?: return null
                    if (entry.isDirectory || entry.name != member.name) return null
                    val bytes = readExact(zip, member.bytes) ?: return null
                    if (!matches(bytes, member.hash)) return null
                    payload.add(bytes); zip.closeEntry()
                }
                if (zip.nextEntry != null) return null
            }
            // Manifest is whole-package and independently SHA-pinned. Exact lengths,
            // sorted stable object IDs and complete grid are also verified below.
            parse(payload[1], payload[2], payload[3], payload[4])
            } catch (_: Exception) { null }
        }

        private fun parse(features: ByteArray, pcm: ByteArray, base: ByteArray, links: ByteArray): FinalsPublicExperimentalBundle? {
            if (pcm.size != PCMS*PCM_RECORD_BYTES || base.size != BASES*32 || links.size != LINKS*4) return null
            val offsets = IntArray(FEATURES)
            var at = 0
            var previous: ByteArray? = null
            repeat(FEATURES) { i ->
                if (at + 2 > features.size) return null
                val length = u16(features, at)
                if (length !in 2..256 || length % 2 != 0 || at + 2 + length + 96 > features.size) return null
                val id = featureDigest(features, at, length)
                if (previous?.let { !ordered(it, 0, id, 0) } == true) return null
                previous = id; offsets[i] = at; at += 2 + length + 96
            }
            if (at != features.size) return null
            val usedF = BooleanArray(FEATURES)
            repeat(PCMS) { i ->
                val p = i * PCM_RECORD_BYTES
                if (i > 0 && !ordered(pcm, p-PCM_RECORD_BYTES, pcm, p)) return null
                if (u32(pcm, p+32) !in 512..288000) return null
                val f = u16(pcm, p+36)
                if (f >= FEATURES) return null
                usedF[f] = true
            }
            if (usedF.any { !it }) return null
            for (i in 1 until BASES) if (!ordered(base, (i-1)*32, base, i*32)) return null
            val usedB = BooleanArray(BASES); val usedP = BooleanArray(PCMS)
            repeat(LINKS) { i ->
                val b = u16(links, i*4); val p = u16(links, i*4+2)
                if (b >= BASES || p >= PCMS) return null
                usedB[b] = true; usedP[p] = true
            }
            if (usedB.any { !it } || usedP.any { !it }) return null
            return FinalsPublicExperimentalBundle(features, offsets, pcm, base, links)
        }
    }
}

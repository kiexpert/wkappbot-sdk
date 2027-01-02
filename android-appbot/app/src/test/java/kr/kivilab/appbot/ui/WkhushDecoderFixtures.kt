package kr.kivilab.appbot.ui

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Test-only builders for golden synthetic `WK15GAL1` galleries and `.wkdec` packages.
 * The gallery codes and labels here are synthetic fixtures, not real speech data; the package's
 * decoder file is opaque placeholder bytes (the on-device decode is the host adapter under test).
 */
internal object WkhushDecoderFixtures {
    class Ref(val label: String, val codes: IntArray, val ortho: Int? = null)

    fun gallery(refs: List<Ref>): ByteArray {
        val labels = ArrayList<String>()
        val ids = HashMap<String, Int>()
        for (r in refs) if (r.label !in ids) { ids[r.label] = labels.size; labels.add(r.label) }
        val out = ByteArrayOutputStream()
        out.write("WK15GAL1".toByteArray(Charsets.US_ASCII))
        putU32(out, 1)
        putU32(out, labels.size.toLong())
        putU32(out, refs.size.toLong())
        putU32(out, 0)
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            putU16(out, bytes.size)
            out.write(bytes)
        }
        for (r in refs) {
            putU32(out, ids.getValue(r.label).toLong())
            putU16(out, r.codes.size)
            putU16(out, r.ortho ?: WkhushDecoderContract.GALLERY_ORTHO_NONE)
            out.write(0)
            for (code in r.codes) putU16(out, code and 0x7FFF)
        }
        return out.toByteArray()
    }

    /** Builds the closed manifest object for the given gallery/decoder/smoke/config. */
    fun manifestMap(
        version: Int,
        galleryBytes: ByteArray,
        smokeTokens: IntArray,
        smokeExpect: String,
        smokeOrtho: List<String?>? = null,
        config: Map<String, Any?> = emptyMap(),
        decoderBytes: ByteArray = DEFAULT_DECODER,
    ): LinkedHashMap<String, Any?> {
        val gallery = Wk15Gal1Codec.decode(galleryBytes)
        @Suppress("UNCHECKED_CAST")
        fun deep(v: Any?): Any? = when (v) {
            is Int -> v.toLong()
            is Map<*, *> -> (v as Map<String, Any?>).mapValues { deep(it.value) }
            is List<*> -> v.map { deep(it) }
            else -> v
        }
        return linkedMapOf(
            "schema" to WkhushDecoderContract.HOTSWAP_SCHEMA,
            "abi" to WkhushDecoderContract.ABI_SCHEMA,
            "version" to version.toLong(),
            "min_host_api" to 1L,
            "files" to linkedMapOf<String, Any?>(
                WkhushDecoderContract.FILE_DECODER to linkedMapOf<String, Any?>(
                    "sha256" to WkdecPackageReader.sha256Hex(decoderBytes),
                    "bytes" to decoderBytes.size.toLong(),
                ),
                WkhushDecoderContract.FILE_GALLERY to linkedMapOf<String, Any?>(
                    "sha256" to WkdecPackageReader.sha256Hex(galleryBytes),
                    "bytes" to galleryBytes.size.toLong(),
                ),
            ),
            "labels" to gallery.nLabels.toLong(),
            "refs" to gallery.nRefs.toLong(),
            "config" to deep(config),
            "smoke" to linkedMapOf<String, Any?>(
                "tokens" to smokeTokens.map { it.toLong() },
                "ortho" to smokeOrtho,
                "expect_text" to smokeExpect,
            ),
        )
    }

    val DEFAULT_DECODER = "# synthetic decoder placeholder (opaque bytes)\n".toByteArray()

    /** Builds one deterministic stored-ZIP `.wkdec` package from a gallery and its smoke case. */
    fun wkdec(
        version: Int,
        galleryBytes: ByteArray,
        smokeTokens: IntArray,
        smokeExpect: String,
        smokeOrtho: List<String?>? = null,
        config: Map<String, Any?> = emptyMap(),
        decoderBytes: ByteArray = DEFAULT_DECODER,
        extraEntries: List<Pair<String, ByteArray>> = emptyList(),
        manifestBytesOverride: ByteArray? = null,
    ): ByteArray {
        val manifest = manifestMap(version, galleryBytes, smokeTokens, smokeExpect, smokeOrtho, config, decoderBytes)
        val manifestBytes = manifestBytesOverride ?: WkhushStrictJson.canonical(manifest)
        val entries = listOf(
            WkhushDecoderContract.MANIFEST_NAME to manifestBytes,
            WkhushDecoderContract.FILE_DECODER to decoderBytes,
            WkhushDecoderContract.FILE_GALLERY to galleryBytes,
        ) + extraEntries
        return zipStored(entries)
    }

    fun releasePin(pkg: ByteArray, version: Int, manifestSha256: String?): Map<String, Any?> = linkedMapOf(
        "schema" to WkhushDecoderContract.RELEASE_SCHEMA,
        "channel" to "stable",
        "version" to version.toLong(),
        "package_sha256" to WkdecPackageReader.sha256Hex(pkg),
        "package_bytes" to pkg.size.toLong(),
        "abi" to WkhushDecoderContract.ABI_SCHEMA,
        "min_host_api" to 1L,
        "manifest_sha256" to manifestSha256,
    )

    fun zipStored(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        data class Pos(val name: ByteArray, val crc: Long, val size: Int, val offset: Int)
        val positions = ArrayList<Pos>()
        for ((name, data) in entries) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(data) }.value
            val offset = out.size()
            putU32(out, 0x04034b50L)
            putU16(out, 20); putU16(out, 0); putU16(out, 0)
            putU16(out, 0); putU16(out, 0x0021)
            putU32(out, crc); putU32(out, data.size.toLong()); putU32(out, data.size.toLong())
            putU16(out, nameBytes.size); putU16(out, 0)
            out.write(nameBytes); out.write(data)
            positions.add(Pos(nameBytes, crc, data.size, offset))
        }
        val cdOffset = out.size()
        for (p in positions) {
            putU32(central, 0x02014b50L)
            putU16(central, 0x0314); putU16(central, 20); putU16(central, 0); putU16(central, 0)
            putU16(central, 0); putU16(central, 0x0021)
            putU32(central, p.crc); putU32(central, p.size.toLong()); putU32(central, p.size.toLong())
            putU16(central, p.name.size); putU16(central, 0); putU16(central, 0)
            putU16(central, 0); putU16(central, 0)
            putU32(central, (0x81A4L shl 16))
            putU32(central, p.offset.toLong())
            central.write(p.name)
        }
        val cd = central.toByteArray()
        out.write(cd)
        putU32(out, 0x06054b50L)
        putU16(out, 0); putU16(out, 0)
        putU16(out, positions.size); putU16(out, positions.size)
        putU32(out, cd.size.toLong()); putU32(out, cdOffset.toLong())
        putU16(out, 0)
        return out.toByteArray()
    }

    private fun putU16(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
    }

    private fun putU32(out: ByteArrayOutputStream, v: Long) {
        out.write((v and 0xFF).toInt()); out.write(((v ushr 8) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt()); out.write(((v ushr 24) and 0xFF).toInt())
    }
}

package kr.kivilab.appbot.ui

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Test-only builders for synthetic `.wkdec` packages and a fake decoder engine.
 * The gallery bytes are opaque fixtures here (the real gallery container is read and scored only
 * by the private core engine); no speech data, real gallery or scoring code is in this repository.
 */
internal object WkhushDecoderFixtures {
    const val OPAQUE_GALLERY = "opaque-gallery-fixture-v1"
    val DEFAULT_DECODER = "# synthetic decoder placeholder (opaque bytes)\n".toByteArray()

    /** A fake engine whose per-span outcomes are a fixed table keyed by the span codes. */
    class FakeEngine(
        private val outcomes: Map<List<Int>, WkhushDecoderEngine.SpanOutcome> = emptyMap(),
        private val smokeOk: Boolean = true,
    ) : WkhushDecoderEngine {
        var smokeCalls = 0
        var closed = 0
        var decodeCalls = 0
        override fun smoke(tokens: IntArray, ortho: List<String?>?, expectText: String): Boolean {
            smokeCalls++
            return smokeOk
        }
        override fun decodeSpan(codes: IntArray): WkhushDecoderEngine.SpanOutcome {
            decodeCalls++
            return outcomes[codes.toList()] ?: WkhushDecoderEngine.SpanOutcome(null, false, false)
        }
        override fun close() { closed++ }
    }

    class FakeFactory(
        private val outcomes: Map<List<Int>, WkhushDecoderEngine.SpanOutcome> = emptyMap(),
        var smokeOk: Boolean = true,
        var createRefusal: String? = null,
    ) : WkhushDecoderEngine.Factory {
        val created = ArrayList<FakeEngine>()
        var createCalls = 0
        var lastGallery: ByteArray? = null
        var lastConfig: WkhushDecoderContract.Config? = null
        var lastLabels = -1
        var lastRefs = -1
        override fun create(gallery: ByteArray, config: WkhushDecoderContract.Config, labels: Int, refs: Int): WkhushDecoderEngine {
            createCalls++
            lastGallery = gallery
            lastConfig = config
            lastLabels = labels
            lastRefs = refs
            createRefusal?.let { WkhushDecoderContract.refuse(it) }
            return FakeEngine(outcomes, smokeOk).also { created.add(it) }
        }
    }

    fun manifestMap(
        version: Int,
        galleryBytes: ByteArray = OPAQUE_GALLERY.toByteArray(),
        smokeTokens: IntArray,
        smokeExpect: String,
        smokeOrtho: List<String?>? = null,
        config: Map<String, Any?> = emptyMap(),
        decoderBytes: ByteArray = DEFAULT_DECODER,
        labels: Int = 2,
        refs: Int = 2,
    ): LinkedHashMap<String, Any?> {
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
            "labels" to labels.toLong(),
            "refs" to refs.toLong(),
            "config" to deep(config),
            "smoke" to linkedMapOf<String, Any?>(
                "tokens" to smokeTokens.map { it.toLong() },
                "ortho" to smokeOrtho,
                "expect_text" to smokeExpect,
            ),
        )
    }

    fun wkdec(
        version: Int,
        galleryBytes: ByteArray = OPAQUE_GALLERY.toByteArray(),
        smokeTokens: IntArray,
        smokeExpect: String,
        smokeOrtho: List<String?>? = null,
        config: Map<String, Any?> = emptyMap(),
        decoderBytes: ByteArray = DEFAULT_DECODER,
        extraEntries: List<Pair<String, ByteArray>> = emptyList(),
        manifestBytesOverride: ByteArray? = null,
        labels: Int = 2,
        refs: Int = 2,
    ): ByteArray {
        val manifest = manifestMap(version, galleryBytes, smokeTokens, smokeExpect, smokeOrtho, config, decoderBytes, labels, refs)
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

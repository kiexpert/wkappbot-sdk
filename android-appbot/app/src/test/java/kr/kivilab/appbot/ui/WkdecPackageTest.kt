package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `.wkdec` package reader: strict ZIP, canonical closed manifest and release pin verification. */
class WkdecPackageTest {
    private val galleryBytes = WkhushDecoderFixtures.OPAQUE_GALLERY.toByteArray()
    private val smokeTokens = intArrayOf(7, -32746, -32735)
    private val config = mapOf<String, Any?>(
        "codec" to "base15", "ortho_lambda_bp" to 0, "length_lambda_bp" to 12000,
        "nn_topm" to 3, "nn_pad_units" to 288,
    )
    private val configLine = "codec=base15;ortho_lambda_bp=0;length_lambda_bp=12000;top_k=5;" +
        "shortlist=24;shortlist_cap=192;tie_policy=blank;exact=1;exact_only=0;" +
        "reject_distance_norm=none;max_span_frames=128;orphan_policy=drop;min_orphan_frames=2;" +
        "nn_topm=3;nn_pad_units=288.0"

    private fun pkg(version: Int = 1): ByteArray =
        WkhushDecoderFixtures.wkdec(version, galleryBytes, smokeTokens, "가", listOf("01010"), config)

    private fun refusal(code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals(code, e.code)
            return
        }
        throw AssertionError("expected refusal $code")
    }

    @Test fun readsAValidPackageAndItsManifest() {
        val read = WkdecPackageReader.read(pkg())
        val m = read.manifest
        assertEquals(1, m.version)
        assertEquals(1, m.minHostApi)
        assertEquals(2, m.labels)
        assertEquals(2, m.refs)
        assertEquals(configLine, m.config.canonicalLine())
        assertEquals("가", m.smokeExpect)
        assertEquals(listOf("01010"), m.smokeOrtho)
        assertEquals(WkdecPackageReader.sha256Hex(galleryBytes), m.gallerySha256)
        // The gallery bytes stay opaque to the host; the engine reads them.
        assertTrue(read.galleryBytes.contentEquals(galleryBytes))
        assertTrue(m.manifestSha256.length == 64)
        assertEquals(m.manifestSha256, WkdecPackageReader.sha256Hex(m.canonicalBytes))
    }

    @Test fun refusesMalformedOrUnsafeZipContainers() {
        refusal("package_empty") { WkdecPackageReader.read(ByteArray(0)) }
        val good = pkg()
        // A trailing archive comment / appended bytes is a polyglot append: refused.
        refusal("package_invalid") { WkdecPackageReader.read(good + "PK\u0005\u0006".toByteArray()) }
        refusal("package_invalid") { WkdecPackageReader.read(good.copyOf(good.size - 1)) }
        refusal("package_invalid") { WkdecPackageReader.read(good.copyOf().also { it[0] = 'X'.code.toByte() }) }
        val extra = WkhushDecoderFixtures.zipStored(listOf(
            WkhushDecoderContract.MANIFEST_NAME to ByteArray(0),
            "decoder/rank15_decoder.py" to ByteArray(0),
            "gallery.bin" to ByteArray(0),
            "evil.txt" to ByteArray(1),
        ))
        refusal("unsafe_entry") { WkdecPackageReader.read(extra) }
        val traversal = WkhushDecoderFixtures.zipStored(listOf(
            WkhushDecoderContract.MANIFEST_NAME to ByteArray(0),
            "../evil" to ByteArray(0),
            "gallery.bin" to ByteArray(0),
        ))
        refusal("unsafe_entry") { WkdecPackageReader.read(traversal) }
        // Any ZIP flag bit (data descriptor bit 3, encryption bit 0) is refused.
        refusal("unsafe_entry") { WkdecPackageReader.read(good.copyOf().also { it[6] = (it[6].toInt() or 8).toByte() }) }
        // Non-zero central-directory extra field or entry comment length is refused.
        val cdOffset = (good[good.size - 6].toInt() and 0xFF) or ((good[good.size - 5].toInt() and 0xFF) shl 8) or
            ((good[good.size - 4].toInt() and 0xFF) shl 16) or ((good[good.size - 3].toInt() and 0xFF) shl 24)
        refusal("unsafe_entry") { WkdecPackageReader.read(good.copyOf().also { it[cdOffset + 30] = 1 }) }
        refusal("unsafe_entry") { WkdecPackageReader.read(good.copyOf().also { it[cdOffset + 32] = 1 }) }
        // A byte hidden before the first local header (gap) is refused.
        val gapped = ByteArray(good.size + 1)
        good.copyInto(gapped, 1)
        refusal("package_invalid") { WkdecPackageReader.read(gapped) }
    }

    @Test fun refusesNonCanonicalOrInvalidManifestAndMismatchedFiles() {
        val pretty = String(WkhushStrictJson.canonical(WkhushDecoderFixtures.manifestMap(
            1, galleryBytes, smokeTokens, "가", listOf("01010"), config)), Charsets.UTF_8).replace("{", "{ ")
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = pretty.toByteArray()))
        }
        val badAbi = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        badAbi["abi"] = "wkhush-decoder-abi/2"
        refusal("abi_mismatch") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(badAbi)))
        }
        val newerHost = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        newerHost["min_host_api"] = 2L
        refusal("host_api_too_new") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(newerHost)))
        }
        val files = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        @Suppress("UNCHECKED_CAST")
        val fileMap = (files["files"] as Map<String, Any?>).toMutableMap()
        @Suppress("UNCHECKED_CAST")
        val dec = (fileMap[WkhushDecoderContract.FILE_DECODER] as Map<String, Any?>).toMutableMap()
        dec["sha256"] = "0".repeat(64)
        fileMap[WkhushDecoderContract.FILE_DECODER] = dec
        files["files"] = fileMap
        refusal("file_hash_mismatch") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(files)))
        }
        val badConfig = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"),
            mapOf("codec" to "base15", "external_asr" to true))
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), mapOf("codec" to "base15"), manifestBytesOverride = WkhushStrictJson.canonical(badConfig)))
        }
        // Additive top-m keys are inside the closed domains: bad values are refused at the manifest.
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), mapOf("codec" to "base15", "nn_topm" to 65)))
        }
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), mapOf("codec" to "base15", "nn_pad_units" to 4801)))
        }
    }

    @Test fun acceptsEightMibGalleryAndRaisedReferenceCap() {
        val eightMiB = WkhushDecoderFixtures.wkdec(1, ByteArray(WkhushDecoderContract.MAX_GALLERY_BYTES) { (it % 251).toByte() },
            smokeTokens, "가", listOf("01010"), config, labels = 1002, refs = 127_631)
        val read = WkdecPackageReader.read(eightMiB)
        assertEquals(8 * 1024 * 1024, read.galleryBytes.size)
        assertEquals(8 * 1024 * 1024, read.manifest.galleryBytes)
        assertEquals(127_631, read.manifest.refs)
        assertEquals(configLine, read.manifest.config.canonicalLine())

        // 8 MiB + 1 gallery bytes is refused at the ZIP entry cap.
        val over = WkhushDecoderFixtures.wkdec(1, ByteArray(WkhushDecoderContract.MAX_GALLERY_BYTES + 1),
            smokeTokens, "가", listOf("01010"), config)
        refusal("file_too_large") { WkdecPackageReader.read(over) }

        // The reference cap is 262,144: accepted at the cap, refused one above.
        val atCap = WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가", listOf("01010"), config,
            refs = 262_144)
        assertEquals(262_144, WkdecPackageReader.read(atCap).manifest.refs)
        val aboveCap = WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가", listOf("01010"), config,
            refs = 262_145)
        refusal("manifest_invalid") { WkdecPackageReader.read(aboveCap) }
    }

    @Test fun releasePinIsVerifiedBeforeInstall() {
        val bytes = pkg()
        val manifestSha = WkdecPackageReader.read(bytes).manifest.manifestSha256
        val pin = WkhushDecoderFixtures.releasePin(bytes, 1, manifestSha)
        val verified = WkdecPackageReader.verifyRelease(pin, bytes)
        assertEquals(1, verified.version)
        assertEquals("stable", verified.channel)
        assertEquals(WkdecPackageReader.sha256Hex(bytes), verified.packageSha256)
        assertEquals(manifestSha, verified.manifestSha256)

        fun badPin(code: String, mutate: (LinkedHashMap<String, Any?>) -> Unit) {
            val copy = LinkedHashMap(pin)
            mutate(copy)
            refusal(code) { WkdecPackageReader.verifyRelease(copy, bytes) }
        }
        badPin("release_invalid") { it["schema"] = "other/1" }
        badPin("release_invalid") { it["channel"] = "nightly" }
        badPin("release_invalid") { it.remove("manifest_sha256") }
        badPin("release_abi_mismatch") { it["abi"] = "wkhush-decoder-abi/2" }
        badPin("release_host_api_too_new") { it["min_host_api"] = 2L }
        badPin("release_size_mismatch") { it["package_bytes"] = (bytes.size + 1).toLong() }
        badPin("release_sha256_mismatch") { it["package_sha256"] = "0".repeat(64) }
        badPin("release_manifest_mismatch") { it["manifest_sha256"] = "0".repeat(64) }
        badPin("release_version_mismatch") { it["version"] = 2L }
        val other = pkg(version = 2)
        refusal("release_sha256_mismatch") { WkdecPackageReader.verifyRelease(pin, other) }
        refusal("release_invalid") { WkdecPackageReader.verifyRelease(LinkedHashMap(pin).also { it["package_bytes"] = 0L }, ByteArray(0)) }
        val pin2 = WkhushDecoderFixtures.releasePin(bytes, 2, manifestSha)
        refusal("release_version_mismatch") { WkdecPackageReader.verifyRelease(pin2, bytes) }
        assertNotNull(WkdecPackageReader.read(bytes))
    }
}

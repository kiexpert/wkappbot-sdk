package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `.wkdec` package reader: strict ZIP, canonical closed manifest, release pin verification. */
class WkdecPackageTest {
    private val galleryBytes = WkhushDecoderFixtures.gallery(listOf(
        WkhushDecoderFixtures.Ref("가", intArrayOf(7, 300, 12345, 2222), 10),
        WkhushDecoderFixtures.Ref("나", intArrayOf(1, 2, 3), null),
    ))
    private val smokeTokens = WkhushSpanDecoder.tokensOfSpan(intArrayOf(7, 300, 12345, 2222))
    private val config = mapOf<String, Any?>("codec" to "base15", "ortho_lambda_bp" to 0, "length_lambda_bp" to 12000)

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
        assertEquals("base15", m.config.codec)
        assertEquals(12000, m.config.lengthLambdaBp)
        assertEquals("가", m.smokeExpect)
        assertEquals(listOf("01010"), m.smokeOrtho)
        assertEquals(WkdecPackageReader.sha256Hex(galleryBytes), m.gallerySha256)
        assertTrue(read.gallery.nLabels == 2 && read.gallery.nRefs == 2)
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
        // An extra entry is not one of the three allowed names.
        val extra = WkhushDecoderFixtures.zipStored(listOf(
            WkhushDecoderContract.MANIFEST_NAME to ByteArray(0),
            "decoder/rank15_decoder.py" to ByteArray(0),
            "gallery.bin" to ByteArray(0),
            "evil.txt" to ByteArray(1),
        ))
        refusal("unsafe_entry") { WkdecPackageReader.read(extra) }
        // A name with a path traversal is refused.
        val traversal = WkhushDecoderFixtures.zipStored(listOf(
            WkhushDecoderContract.MANIFEST_NAME to ByteArray(0),
            "../evil" to ByteArray(0),
            "gallery.bin" to ByteArray(0),
        ))
        refusal("unsafe_entry") { WkdecPackageReader.read(traversal) }
    }

    @Test fun refusesNonCanonicalOrInvalidManifestAndMismatchedFiles() {
        // Non-canonical bytes (extra whitespace) are refused even though they parse.
        val pretty = String(WkhushStrictJson.canonical(WkhushDecoderFixtures.manifestMap(
            1, galleryBytes, smokeTokens, "가", listOf("01010"), config)), Charsets.UTF_8).replace("{", "{ ")
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = pretty.toByteArray()))
        }
        // Wrong ABI name.
        val badAbi = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        badAbi["abi"] = "wkhush-decoder-abi/2"
        refusal("abi_mismatch") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(badAbi)))
        }
        // A package that needs a newer host API is refused.
        val newerHost = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        newerHost["min_host_api"] = 2L
        refusal("host_api_too_new") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(newerHost)))
        }
        // Wrong label count in the manifest does not match the gallery.
        val badCount = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"), config)
        badCount["labels"] = 3L
        refusal("gallery_mismatch") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), config, manifestBytesOverride = WkhushStrictJson.canonical(badCount)))
        }
        // A file hash mismatch (decoder bytes not those hashed in the manifest).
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
        // Unknown config key.
        val badConfig = WkhushDecoderFixtures.manifestMap(1, galleryBytes, smokeTokens, "가", listOf("01010"),
            mapOf("codec" to "base15", "external_asr" to true))
        refusal("manifest_invalid") {
            WkdecPackageReader.read(WkhushDecoderFixtures.wkdec(1, galleryBytes, smokeTokens, "가",
                listOf("01010"), mapOf("codec" to "base15"), manifestBytesOverride = WkhushStrictJson.canonical(badConfig)))
        }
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
        // A package whose manifest did not match the release version is refused.
        val other = pkg(version = 2)
        refusal("release_sha256_mismatch") { WkdecPackageReader.verifyRelease(pin, other) }
        refusal("release_invalid") { WkdecPackageReader.verifyRelease(LinkedHashMap(pin).also { it["package_bytes"] = 0L }, ByteArray(0)) }
        // A pin for version 2 with version-1 bytes (same size could differ): version cross-check catches it.
        val pin2 = WkhushDecoderFixtures.releasePin(bytes, 2, manifestSha)
        refusal("release_version_mismatch") { WkdecPackageReader.verifyRelease(pin2, bytes) }
        assertNotNull(WkdecPackageReader.read(bytes))
    }
}

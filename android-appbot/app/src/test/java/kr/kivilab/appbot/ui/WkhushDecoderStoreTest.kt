package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-owned `.wkdec` install root: atomic install, monotonic high-water mark, verified
 * `last_good` fallback and rollback. Every file here is a synthetic fixture in a temp folder.
 */
class WkhushDecoderStoreTest {
    private val galleryBytes = WkhushDecoderFixtures.gallery(listOf(
        WkhushDecoderFixtures.Ref("가", intArrayOf(7, 300, 12345, 2222), 10),
        WkhushDecoderFixtures.Ref("나", intArrayOf(1, 2, 3), null),
    ))
    private val smokeTokens = WkhushSpanDecoder.tokensOfSpan(intArrayOf(7, 300, 12345, 2222))

    private fun pkg(version: Int, gallery: ByteArray = galleryBytes): ByteArray =
        WkhushDecoderFixtures.wkdec(version, gallery, smokeTokens, "가", listOf("01010"),
            mapOf("codec" to "base15"))

    private fun tempRoot(): File = Files.createTempDirectory("wkh-decoder-test").toFile().also { it.deleteOnExit() }

    private fun refusal(code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals(code, e.code)
            return
        }
        throw AssertionError("expected refusal $code")
    }

    private fun install(store: WkhushDecoderStore, bytes: ByteArray): WkhushDecoderStore.Installed =
        store.install(bytes, WkdecPackageReader.sha256Hex(bytes))

    @Test fun installSwitchFallbackAndRollback() {
        val root = tempRoot()
        val store = WkhushDecoderStore(root)
        refusal("not_installed") { store.loadActive() }

        val v1 = pkg(1)
        val installed1 = install(store, v1)
        assertEquals(1, installed1.version)
        assertNull(installed1.lastGood)
        val state1 = store.readState()
        assertEquals(1, state1.active)
        assertEquals(1, state1.highest)
        val loaded1 = store.loadActive()
        assertEquals(1, loaded1.version)
        assertFalse(loaded1.fallback)
        assertTrue(loaded1.packages.gallery.nLabels == 2)

        // Same or older version is refused (no downgrade / replay) and leaves state untouched.
        refusal("version_not_newer") { install(store, v1) }
        refusal("sha256_mismatch") { store.install(v1, "0".repeat(64)) }
        refusal("bad_sha256") { store.install(v1, "not-a-sha") }

        val v2 = pkg(2)
        val installed2 = install(store, v2)
        assertEquals(2, installed2.version)
        assertEquals(1, installed2.lastGood)
        assertEquals(2, store.readState().active)
        assertEquals(1, store.readState().lastGood)
        assertEquals(listOf(1, 2), store.installedVersions())

        // Corrupt the active package's gallery: loadActive falls back to the verified last_good
        // without changing state.json, and never exposes the corrupt decoder.
        val activeGallery = File(root, "packages/v2/gallery.bin")
        val bytes = activeGallery.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x55).toByte()
        activeGallery.writeBytes(bytes)
        val fallback = store.loadActive()
        assertEquals(1, fallback.version)
        assertTrue(fallback.fallback)
        assertEquals("file_hash_mismatch", fallback.fallbackReason)
        assertEquals(2, store.readState().active)

        // Stateful rollback switches to last_good; a second rollback has nothing left.
        val rolled = store.rollback()
        assertEquals(1, rolled.version)
        assertNull(store.readState().lastGood)
        assertEquals(1, store.readState().active)
        assertEquals(2, store.readState().highest)
        assertEquals(1, store.loadActive().version)
        refusal("no_last_good") { store.rollback() }
        // The high-water mark survives rollback: the failed v2 cannot come back.
        refusal("version_not_newer") { install(store, pkg(2)) }
        // A fixed v3 is accepted and its last_good is the healthy v1.
        val inst3 = install(store, pkg(3))
        assertEquals(3, inst3.version)
        assertEquals(1, inst3.lastGood)
        assertEquals(3, store.loadActive().version)
    }

    @Test fun corruptActiveAndLastGoodRefuseToRun() {
        val root = tempRoot()
        val store = WkhushDecoderStore(root)
        install(store, pkg(1))
        install(store, pkg(2))
        // Corrupt both gallery copies.
        for (v in listOf(1, 2)) {
            val g = File(root, "packages/v$v/gallery.bin")
            val bytes = g.readBytes()
            bytes[0] = (bytes[0].toInt() xor 0x11).toByte()
            g.writeBytes(bytes)
        }
        refusal("no_usable_package") { store.loadActive() }
        // The active copy's own failure code is reported when there is no last_good at all.
        val root2 = tempRoot()
        val store2 = WkhushDecoderStore(root2)
        install(store2, pkg(1))
        File(root2, "packages/v1/manifest.json").writeText("{}")
        refusal("manifest_mismatch") { store2.loadActive() }
        // rollback refuses a corrupt last_good and keeps state.
        install(store2, pkg(2))
        File(root2, "packages/v1/manifest.json").writeText("{}")
        refusal("rollback_verify_failed") { store2.rollback() }
        assertEquals(2, store2.readState().active)
    }

    @Test fun failedInstallLeavesStateAndPackagesUntouched() {
        val root = tempRoot()
        val store = WkhushDecoderStore(root)
        install(store, pkg(1))
        val before = store.readState()
        // v2 with a tampered gallery hash: refused inside package validation, nothing published.
        val bad = WkhushDecoderFixtures.wkdec(2, galleryBytes, smokeTokens, "가", listOf("01010"),
            mapOf("codec" to "base15"), manifestBytesOverride = WkhushStrictJson.canonical(
                WkhushDecoderFixtures.manifestMap(2, galleryBytes, smokeTokens, "가", listOf("01010"),
                    mapOf("codec" to "base15")).also { it["labels"] = 9L }))
        refusal("gallery_mismatch") { install(store, bad) }
        assertEquals(before, store.readState())
        assertFalse(File(root, "packages/v2").exists())
        // No staging folder was left behind.
        assertEquals(listOf("packages", "state.json"), root.list()!!.sorted())
    }

    @Test fun incomingReleaseIsVerifiedInstalledAndConsumed() {
        val root = tempRoot()
        val incoming = File(root, WkhushDecoderContract.INCOMING_DIR).apply { mkdirs() }
        val bytes = pkg(1)
        val manifestSha = WkdecPackageReader.read(bytes).manifest.manifestSha256
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(bytes)
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(
            WkhushStrictJson.canonical(WkhushDecoderFixtures.releasePin(bytes, 1, manifestSha)))

        WkhushDecoderStatus.reset()
        val host = WkhushDecoderHost.boot(root)
        try {
            val status = WkhushDecoderStatus.current()
            assertEquals("active", status.state)
            assertEquals(1, status.packageVersion)
            assertEquals(2, status.labels)
            assertNull(status.lastError)
            assertNotNull(host.createUtteranceDecoder())
            // The consumed incoming files are gone so the next boot does not repeat the install.
            assertFalse(File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).exists())
            assertFalse(File(incoming, WkhushDecoderContract.INCOMING_RELEASE).exists())
        } finally {
            WkhushDecoderStatus.reset()
        }
        // Same package dropped again is treated as already installed, not version_not_newer noise.
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(bytes)
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(
            WkhushStrictJson.canonical(WkhushDecoderFixtures.releasePin(bytes, 1, manifestSha)))
        assertEquals("already_installed", WkhushDecoderStore(root).bootIncoming()!!.outcome)
    }

    @Test fun refusedIncomingStaysAndReportsItsCode() {
        val root = tempRoot()
        val incoming = File(root, WkhushDecoderContract.INCOMING_DIR).apply { mkdirs() }
        val bytes = pkg(1)
        val pin = LinkedHashMap(WkhushDecoderFixtures.releasePin(bytes, 1, null))
        pin["package_sha256"] = "0".repeat(64) // wrong digest
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(bytes)
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(WkhushStrictJson.canonical(pin))
        WkhushDecoderStatus.reset()
        try {
            val host = WkhushDecoderHost.boot(root)
            assertNull(host.createUtteranceDecoder())
            val status = WkhushDecoderStatus.current()
            assertEquals("error", status.state)
            assertEquals("release_sha256_mismatch", status.lastError)
            assertTrue(File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).exists())
            assertEquals(0, WkhushDecoderStore(root).installedVersions().size)
        } finally {
            WkhushDecoderStatus.reset()
        }
        // A missing release pin next to a package is refused honestly, never guessed.
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).delete()
        WkhushDecoderStatus.reset()
        WkhushDecoderHost.boot(root)
        assertEquals("incoming_invalid", WkhushDecoderStatus.current().lastError)
        WkhushDecoderStatus.reset()
    }

    @Test fun noPackageBootIsHonestAndInert() {
        val root = tempRoot()
        WkhushDecoderStatus.reset()
        try {
            val host = WkhushDecoderHost.boot(root)
            assertNull(host.createUtteranceDecoder())
            val status = WkhushDecoderStatus.json()
            assertEquals("no_package", status.getString("state"))
            assertTrue(status.isNull("package_version"))
            assertTrue(status.isNull("last_error"))
            assertEquals(0, status.getJSONObject("counters").getLong("wkhush_decoded_syllables"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}

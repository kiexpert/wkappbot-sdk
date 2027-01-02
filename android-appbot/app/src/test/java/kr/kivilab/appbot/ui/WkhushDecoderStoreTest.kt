package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * Host-owned `.wkdec` install root: atomic install, monotonic high-water mark, verified
 * `last_good` fallback and rollback, crash-orphan cleanup and write failures as refusals.
 * All packages here are synthetic fixtures in a temp folder with a fake decoder engine.
 */
class WkhushDecoderStoreTest {
    private val smokeTokens = intArrayOf(7, -32746, -32735)

    private fun pkg(version: Int, gallery: ByteArray = WkhushDecoderFixtures.OPAQUE_GALLERY.toByteArray(),
                    labels: Int = 2, refs: Int = 2): ByteArray =
        WkhushDecoderFixtures.wkdec(version, gallery, smokeTokens, "가", listOf("01010"),
            mapOf("codec" to "base15"), labels = labels, refs = refs)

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
        val factory = WkhushDecoderFixtures.FakeFactory()
        val store = WkhushDecoderStore(root, factory)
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
        assertEquals(1, (loaded1.engine as WkhushDecoderFixtures.FakeEngine).smokeCalls)
        assertTrue(loaded1.packages.galleryBytes.contentEquals(WkhushDecoderFixtures.OPAQUE_GALLERY.toByteArray()))
        assertEquals(2, factory.lastLabels)
        assertEquals(2, factory.lastRefs)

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

    @Test fun corruptActiveNeverReplacesAHealthyLastGoodAndStateRejectsEqualVersions() {
        val root = tempRoot()
        val store = WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory())
        install(store, pkg(1))
        install(store, pkg(2))
        assertEquals(1, store.readState().lastGood)
        // Corrupt the active v2; loadActive falls back to v1.
        val g = File(root, "packages/v2/gallery.bin")
        val bytes = g.readBytes(); bytes[0] = (bytes[0].toInt() xor 0x22).toByte(); g.writeBytes(bytes)
        val fallback = store.loadActive()
        assertEquals(1, fallback.version)
        assertTrue(fallback.fallback)
        // Installing v3 must NOT promote the corrupt v2 to last_good: healthy v1 stays the fallback.
        val inst3 = install(store, pkg(3))
        assertEquals(3, inst3.version)
        assertEquals(1, inst3.lastGood)
        assertEquals(1, store.readState().lastGood)
        val rolled = store.rollback()
        assertEquals(1, rolled.version)
        assertEquals(1, store.loadActive().version)
        // state.json with active == last_good is corrupt and refused.
        val sha = WkdecPackageReader.sha256Hex(File(root, "packages/v1/manifest.json").readBytes())
        File(root, "state.json").writeText(
            """{"active":1,"active_manifest_sha256":"$sha","highest":3,"last_good":1,"last_good_manifest_sha256":"$sha","schema":"wkhush-decoder-hotswap/1"}""")
        refusal("state_corrupt") { store.readState() }
    }

    @Test fun corruptPackageOrSmokeRefusalNeverRuns() {
        val root = tempRoot()
        val factory = WkhushDecoderFixtures.FakeFactory()
        val store = WkhushDecoderStore(root, factory)
        install(store, pkg(1))
        install(store, pkg(2))
        for (v in listOf(1, 2)) {
            val g = File(root, "packages/v$v/gallery.bin")
            val bytes = g.readBytes()
            bytes[0] = (bytes[0].toInt() xor 0x11).toByte()
            g.writeBytes(bytes)
        }
        refusal("no_usable_package") { store.loadActive() }

        val root2 = tempRoot()
        val store2 = WkhushDecoderStore(root2, factory)
        install(store2, pkg(1))
        File(root2, "packages/v1/manifest.json").writeText("{}")
        refusal("manifest_mismatch") { store2.loadActive() }
        // A corrupt active is never promoted to last_good when a new version installs.
        install(store2, pkg(2))
        assertNull(store2.readState().lastGood)
        refusal("no_last_good") { store2.rollback() }
        assertEquals(2, store2.readState().active)
        // rollback refuses a corrupt last_good and keeps the active version.
        val root2b = tempRoot()
        val store2b = WkhushDecoderStore(root2b, factory)
        install(store2b, pkg(1))
        install(store2b, pkg(2))
        File(root2b, "packages/v1/manifest.json").writeText("{}")
        refusal("rollback_verify_failed") { store2b.rollback() }
        assertEquals(2, store2b.readState().active)

        // A package whose smoke decode fails inside the engine is refused before it can be active.
        val root3 = tempRoot()
        val failing = WkhushDecoderFixtures.FakeFactory(smokeOk = false)
        val store3 = WkhushDecoderStore(root3, failing)
        refusal("smoke_failed") { install(store3, pkg(1)) }
        assertEquals(0, store3.readState().highest)
        assertFalse(File(root3, "packages/v1").exists())
        // Engine refusal codes (gallery invalid / counts mismatch) pass through unchanged.
        val root4 = tempRoot()
        val refused = WkhushDecoderFixtures.FakeFactory(createRefusal = "gallery_mismatch")
        refusal("gallery_mismatch") { install(WkhushDecoderStore(root4, refused), pkg(1)) }
    }

    @Test fun crashOrphansAndStagingFoldersAreCleanedBeforeInstall() {
        val root = tempRoot()
        val store = WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory())
        install(store, pkg(1))
        // Reproduce a crash between publishing packages/v2 and writing state.json:
        // the folder exists, state.json still says highest=1, and a staging folder was left behind.
        val orphan = File(root, "packages/v2").apply { mkdirs() }
        File(orphan, "gallery.bin").writeBytes(byteArrayOf(1, 2, 3))
        val staleStage = File(root, ".stage-2-deadbeef").apply { mkdirs() }
        File(staleStage, "junk").writeText("x")
        assertEquals(1, store.readState().highest)

        val installed = install(store, pkg(2))
        assertEquals(2, installed.version)
        assertEquals(1, installed.lastGood)
        assertEquals(2, store.readState().active)
        assertFalse("the stale staging folder is removed", staleStage.exists())
        // The orphaned folder was replaced by the real verified package.
        val reloaded = store.loadActive()
        assertEquals(2, reloaded.version)
        reloaded.close()
        assertFalse(File(root, "packages/v2/gallery.bin").readBytes().contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test fun writeFailuresBecomeRefusalsAndLeaveStateUntouched() {
        val root = tempRoot()
        val factory = WkhushDecoderFixtures.FakeFactory()
        val store = WkhushDecoderStore(root, factory)
        install(store, pkg(1))
        val before = store.readState()

        // state.json replaced by a directory: the install refuses with a fixed code (no crash)
        // and publishes nothing.
        val rootA = tempRoot()
        val storeA = WkhushDecoderStore(rootA, WkhushDecoderFixtures.FakeFactory())
        install(storeA, pkg(1))
        File(rootA, "state.json").delete()
        File(rootA, "state.json").mkdirs()
        try {
            storeA.install(pkg(2), WkdecPackageReader.sha256Hex(pkg(2)))
            throw AssertionError("corrupt state path must refuse")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("state_corrupt", e.code)
        }
        assertFalse("no package folder is published", File(rootA, "packages/v2").exists())
        assertFalse("no staging folder is left behind", rootA.list()!!.any { it.startsWith(".stage-") })

        // A read-only install root refuses the install with a fixed code instead of throwing;
        // the active package and state.json stay exactly as they were.
        root.setWritable(false)
        try {
            assumeFalse("root can still write (running as root); skipping read-only check", root.canWrite())
            try {
                store.install(pkg(2), WkdecPackageReader.sha256Hex(pkg(2)))
                throw AssertionError("read-only root must refuse")
            } catch (e: WkhushDecoderContract.Refusal) {
                assertEquals("io_error", e.code)
            }
        } finally {
            root.setWritable(true)
        }
        assertEquals(before, store.readState())
        assertEquals(1, store.loadActive().version)

        // A read-only packages folder makes the atomic publish rename fail: the refusal cleans its
        // staging folder and leaves state.json untouched.
        val packages = File(root, "packages")
        packages.setWritable(false)
        try {
            assumeFalse("packages can still write (running as root)", packages.canWrite())
            try {
                store.install(pkg(2), WkdecPackageReader.sha256Hex(pkg(2)))
                throw AssertionError("read-only packages must refuse")
            } catch (e: WkhushDecoderContract.Refusal) {
                assertEquals("publish_failed", e.code)
            }
        } finally {
            packages.setWritable(true)
        }
        assertEquals(before, store.readState())
        assertFalse(File(root, "packages/v2").exists())
        assertFalse("no staging folder is left behind", root.list()!!.any { it.startsWith(".stage-") })

        // A fresh read-only root refuses before any staging; the engine is never asked.
        val root3 = tempRoot()
        val factory3 = WkhushDecoderFixtures.FakeFactory()
        val store3 = WkhushDecoderStore(root3, factory3)
        root3.setWritable(false)
        try {
            assumeFalse("root3 can still write (running as root)", root3.canWrite())
            try {
                store3.install(pkg(1), WkdecPackageReader.sha256Hex(pkg(1)))
                throw AssertionError("read-only root must refuse")
            } catch (e: WkhushDecoderContract.Refusal) {
                assertEquals("io_error", e.code)
            }
        } finally {
            root3.setWritable(true)
        }
        assertEquals(0, factory3.createCalls)
        assertEquals(0, store3.readState().highest)

        // Incoming package missing its release pin is a refusal, never a crash.
        val incoming = File(root3, WkhushDecoderContract.INCOMING_DIR).apply { mkdirs() }
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(pkg(1))
        refusal("incoming_invalid") { store3.bootIncoming() }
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
        val host = WkhushDecoderHost.boot(root, WkhushDecoderFixtures.FakeFactory())
        try {
            val status = WkhushDecoderStatus.current()
            assertEquals("active", status.state)
            assertEquals(1, status.packageVersion)
            assertEquals(2, status.labels)
            assertNull(status.lastError)
            assertNotNull(host.createUtteranceDecoder())
            assertFalse(File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).exists())
            assertFalse(File(incoming, WkhushDecoderContract.INCOMING_RELEASE).exists())
        } finally {
            host.close()
            WkhushDecoderStatus.reset()
        }
        // Same package dropped again is treated as already installed, not version_not_newer noise.
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(bytes)
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(
            WkhushStrictJson.canonical(WkhushDecoderFixtures.releasePin(bytes, 1, manifestSha)))
        assertEquals("already_installed",
            WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory()).bootIncoming()!!.outcome)
    }

    @Test fun refusedIncomingStaysAndReportsItsCode() {
        val root = tempRoot()
        val incoming = File(root, WkhushDecoderContract.INCOMING_DIR).apply { mkdirs() }
        val bytes = pkg(1)
        val pin = LinkedHashMap(WkhushDecoderFixtures.releasePin(bytes, 1, null))
        pin["package_sha256"] = "0".repeat(64)
        File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(bytes)
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(WkhushStrictJson.canonical(pin))
        WkhushDecoderStatus.reset()
        val host = WkhushDecoderHost.boot(root, WkhushDecoderFixtures.FakeFactory())
        try {
            assertNull(host.createUtteranceDecoder())
            val status = WkhushDecoderStatus.current()
            assertEquals("error", status.state)
            assertEquals("release_sha256_mismatch", status.lastError)
            assertTrue(File(incoming, WkhushDecoderContract.INCOMING_PACKAGE).exists())
            assertEquals(0, WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory()).installedVersions().size)
        } finally {
            host.close()
            WkhushDecoderStatus.reset()
        }
        File(incoming, WkhushDecoderContract.INCOMING_RELEASE).delete()
        WkhushDecoderStatus.reset()
        WkhushDecoderHost.boot(root, WkhushDecoderFixtures.FakeFactory()).close()
        assertEquals("incoming_invalid", WkhushDecoderStatus.current().lastError)
        WkhushDecoderStatus.reset()
    }

    @Test fun noPackageAndNoNativeDecoderAreHonestAndInert() {
        val root = tempRoot()
        WkhushDecoderStatus.reset()
        try {
            val host = WkhushDecoderHost.boot(root, WkhushDecoderFixtures.FakeFactory())
            assertNull(host.createUtteranceDecoder())
            val status = WkhushDecoderStatus.json()
            assertEquals("no_package", status.getString("state"))
            assertTrue(status.isNull("package_version"))
            assertTrue(status.isNull("last_error"))
            assertEquals(0, status.getJSONObject("counters").getLong("wkhush_decoded_syllables"))
            host.close()
        } finally {
            WkhushDecoderStatus.reset()
        }
        // A package installed on disk but no native decoder library in the JVM: boot stays inert.
        val root2 = tempRoot()
        val bytes = pkg(1)
        WkhushDecoderStore(root2, WkhushDecoderFixtures.FakeFactory()).install(bytes, WkdecPackageReader.sha256Hex(bytes))
        WkhushDecoderStatus.reset()
        try {
            val host = WkhushDecoderHost.boot(root2)
            assertNull(host.createUtteranceDecoder())
            val status = WkhushDecoderStatus.current()
            assertEquals("error", status.state)
            assertEquals("decoder_unavailable", status.lastError)
            host.close()
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}

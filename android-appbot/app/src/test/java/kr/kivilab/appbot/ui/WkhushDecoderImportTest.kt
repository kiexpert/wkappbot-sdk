package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Official `.wkdec` import path (WkhushDecoderImport) core: copy a source folder into `incoming/`
 * and hand it to the existing boot contract (WkhushDecoderHost.boot -> WkhushDecoderStore),
 * with a synthetic package, an opaque gallery and a fake decoder engine. Path/pin helpers are in
 * WkhushDecoderImportPathTest.
 */
class WkhushDecoderImportTest {
    private fun tempDir(prefix: String): File = WkhushDecoderImportFixtures.tempDir(prefix)

    private fun packageBytes(version: Int = 1, labels: Int = 3, refs: Int = 5): ByteArray =
        WkhushDecoderImportFixtures.packageBytes(version, labels, refs)

    private fun releaseBytes(pkg: ByteArray, version: Int = 1): ByteArray = WkhushDecoderImportFixtures.releaseBytes(pkg, version)

    private fun sourceFolder(pkg: ByteArray, release: ByteArray): Pair<File, File> = WkhushDecoderImportFixtures.sourceFolder(pkg, release)

    @Test fun workspaceInstallCopiesIntoIncomingAndActivatesThroughTheExistingBootContract() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, dir) = sourceFolder(pkg, releaseBytes(pkg))
            val factory = WkhushDecoderFixtures.FakeFactory()
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), factory)
            assertTrue(out.toString(), out.getBoolean("ok"))
            assertEquals("wkhush-decoder-install/1", out.getString("schema"))
            assertEquals("active", out.getString("state"))
            assertEquals(1, out.getInt("version"))
            assertEquals(3, out.getInt("labels"))
            assertEquals(5, out.getInt("refs"))
            assertTrue(out.isNull("last_error"))
            assertEquals("workspace", out.getJSONObject("source").getString("kind"))
            assertEquals("work", out.getJSONObject("source").getString("path"))
            // The store verified the package (install verify + active load), one engine each.
            assertEquals(2, factory.createCalls)
            assertEquals(3, factory.lastLabels)
            assertEquals(5, factory.lastRefs)
            assertTrue(factory.created.all { it.closed == 1 })
            // incoming is consumed on success; the package is installed under packages/v1.
            assertFalse(File(root, "incoming/package.wkdec").exists())
            assertFalse(File(root, "incoming/release.json").exists())
            assertTrue(File(root, "packages/v1/manifest.json").isFile)
            assertTrue(File(root, "state.json").isFile)
            // The source folder is only copied from: its files stay.
            assertTrue(File(dir, WkhushDecoderContract.INCOMING_PACKAGE).isFile)
            assertTrue(File(dir, WkhushDecoderContract.INCOMING_RELEASE).isFile)
            // decoder_status is published and carries the same answer fields.
            val status = out.getJSONObject("decoder_status")
            assertEquals(WkhushDecoderContract.STATUS_SCHEMA, status.getString("schema"))
            assertEquals("active", status.getString("state"))
            assertEquals(1, status.getInt("package_version"))
            assertEquals(3, status.getInt("labels"))
            assertEquals(5, status.getInt("refs"))
            assertTrue(status.isNull("last_error"))
            assertEquals(WkhushDecoderStatus.json().getString("state"), status.getString("state"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun refusedPackageReportsFixedCodeAndStaysInIncoming() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val wrong = releaseBytes(pkg).toString(Charsets.UTF_8)
                .replace(WkdecPackageReader.sha256Hex(pkg), "0".repeat(64)).toByteArray()
            val (home, _) = sourceFolder(pkg, wrong)
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            assertFalse(out.getBoolean("ok"))
            assertEquals("error", out.getString("state"))
            assertTrue(out.isNull("version"))
            assertEquals(0, out.getInt("labels"))
            assertEquals(0, out.getInt("refs"))
            assertEquals("release_sha256_mismatch", out.getString("last_error"))
            assertTrue(File(root, "incoming/package.wkdec").isFile)
            assertTrue(File(root, "incoming/release.json").isFile)
            assertFalse(File(root, "packages").exists())
            val status = WkhushDecoderStatus.json()
            assertEquals("error", status.getString("state"))
            assertEquals("release_sha256_mismatch", status.getString("last_error"))
            assertEquals("release_sha256_mismatch", out.getJSONObject("decoder_status").getString("last_error"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun missingNativeDecoderIsReportedAsDecoderUnavailable() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val factory = WkhushDecoderFixtures.FakeFactory(createRefusal = "decoder_unavailable")
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), factory)
            assertFalse(out.getBoolean("ok"))
            assertEquals("error", out.getString("state"))
            assertEquals("decoder_unavailable", out.getString("last_error"))
            assertEquals("decoder_unavailable", WkhushDecoderStatus.json().getString("last_error"))
            assertTrue(File(root, "incoming/package.wkdec").isFile)
            assertFalse(File(root, "packages/v1").exists())
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun samePackageAgainIsAlreadyInstalledAndSucceeds() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val src = WkhushDecoderImport.WorkspaceSource(home, "work")
            assertTrue(WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory()).getBoolean("ok"))
            val again = WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory())
            assertTrue(again.toString(), again.getBoolean("ok"))
            assertEquals("active", again.getString("state"))
            assertEquals(1, again.getInt("version"))
            assertTrue(again.isNull("last_error"))
            assertFalse(File(root, "incoming/package.wkdec").exists())
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun olderVersionIsRefusedAsIncomingStaleWhileTheActivePackageKeepsWorking() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg2 = packageBytes(version = 2)
            val (home2, _) = sourceFolder(pkg2, releaseBytes(pkg2, 2))
            val first = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home2, "work"), WkhushDecoderFixtures.FakeFactory())
            assertTrue(first.toString(), first.getBoolean("ok"))
            assertEquals(2, first.getInt("version"))
            val pkg1 = packageBytes(version = 1)
            val (home1, _) = sourceFolder(pkg1, releaseBytes(pkg1, 1))
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home1, "work"), WkhushDecoderFixtures.FakeFactory())
            assertFalse(out.getBoolean("ok"))
            assertEquals("active", out.getString("state"))
            assertEquals(2, out.getInt("version"))
            assertEquals("incoming_stale", out.getString("last_error"))
            val status = out.getJSONObject("decoder_status")
            assertEquals("active", status.getString("state"))
            assertEquals("incoming_stale", status.getString("last_error"))
            assertEquals(2, status.getInt("package_version"))
            assertTrue(File(root, "incoming/package.wkdec").isFile)
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun missingOrInvalidSourcePublishesErrorWithoutTouchingIncoming() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val home = tempDir("wkh-import-home")
            File(home, "work").mkdirs()
            val missing = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            assertFalse(missing.getBoolean("ok"))
            assertEquals("package_invalid", missing.getString("last_error"))
            assertEquals("error", missing.getString("state"))
            assertTrue(missing.isNull("version"))
            assertFalse(File(root, "incoming/package.wkdec").exists())
            assertEquals("error", WkhushDecoderStatus.json().getString("state"))
            assertEquals("package_invalid", WkhushDecoderStatus.json().getString("last_error"))
            assertEquals("package_invalid", missing.getJSONObject("decoder_status").getString("last_error"))

            val pkg = packageBytes()
            File(home, "work/package.wkdec").writeBytes(pkg)
            val noRelease = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            assertEquals("release_invalid", noRelease.getString("last_error"))
            assertFalse(File(root, "incoming/package.wkdec").exists())

            val noFolder = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "absent"), WkhushDecoderFixtures.FakeFactory())
            assertEquals("source_missing", noFolder.getString("last_error"))
            assertFalse(File(root, "incoming/package.wkdec").exists())
            assertEquals("source_missing", WkhushDecoderStatus.json().getString("last_error"))
            assertFalse(File(root, "packages").exists())
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun refusedSourceKeepsAnActiveDecoderActiveWithLastErrorAndAGoodInstallClearsIt() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val src = WkhushDecoderImport.WorkspaceSource(home, "work")
            assertTrue(WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory()).getBoolean("ok"))
            val emptyHome = tempDir("wkh-import-empty")
            File(emptyHome, "work").mkdirs()
            val bad = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(emptyHome, "work"), WkhushDecoderFixtures.FakeFactory())
            assertFalse(bad.getBoolean("ok"))
            assertEquals("active", bad.getString("state"))
            assertEquals(1, bad.getInt("version"))
            assertEquals(3, bad.getInt("labels"))
            assertEquals(5, bad.getInt("refs"))
            assertEquals("package_invalid", bad.getString("last_error"))
            val status = bad.getJSONObject("decoder_status")
            assertEquals("active", status.getString("state"))
            assertEquals("package_invalid", status.getString("last_error"))
            assertEquals(1, status.getInt("package_version"))
            // A good install afterwards publishes a clean active status again.
            val good = WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory())
            assertTrue(good.toString(), good.getBoolean("ok"))
            assertEquals("active", good.getString("state"))
            assertTrue(good.isNull("last_error"))
            assertTrue(WkhushDecoderStatus.json().isNull("last_error"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun refusedSourceAfterRestartRepublishesTheOnDiskActivePackage() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            assertTrue(WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory()).getBoolean("ok"))
            // An app restart: the in-memory status is back at not_started, the disk keeps v1.
            WkhushDecoderStatus.reset()
            assertEquals("not_started", WkhushDecoderStatus.json().getString("state"))
            val emptyHome = tempDir("wkh-import-empty")
            File(emptyHome, "work").mkdirs()
            val bad = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(emptyHome, "work"), WkhushDecoderFixtures.FakeFactory())
            assertFalse(bad.getBoolean("ok"))
            assertEquals("active", bad.getString("state"))
            assertEquals(1, bad.getInt("version"))
            assertEquals(3, bad.getInt("labels"))
            assertEquals(5, bad.getInt("refs"))
            assertEquals("package_invalid", bad.getString("last_error"))
            assertEquals("active", bad.getJSONObject("decoder_status").getString("state"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun unreplaceableIncomingTargetIsRefusedBeforeThePairIsMoved() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val incoming = File(root, "incoming").apply { mkdirs() }
            File(incoming, "release.json").mkdirs() // a folder where a file must go
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            assertEquals("not_a_file", out.getString("last_error"))
            assertFalse("nothing was moved into the pair", File(incoming, "package.wkdec").exists())
            assertTrue(File(incoming, "release.json").isDirectory)
            // A symlinked target is refused before anything is moved too.
            File(incoming, "release.json").delete()
            val outside = tempDir("wkh-import-outside")
            val outsideFile = File(outside, "release.json").apply { writeBytes(ByteArray(2)) }
            try {
                Files.createSymbolicLink(File(incoming, "release.json").toPath(), outsideFile.toPath())
            } catch (_: Exception) {
                return
            }
            val viaLink = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            assertEquals("symlink_refused", viaLink.getString("last_error"))
            assertFalse(File(incoming, "package.wkdec").exists())
            assertEquals(2L, outsideFile.length())
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun concurrentInstallsAreSerializedAndLeaveAConsistentRoot() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg1 = packageBytes(version = 1)
            val pkg2 = packageBytes(version = 2, labels = 4, refs = 6)
            val (home1, _) = sourceFolder(pkg1, releaseBytes(pkg1, 1))
            val (home2, _) = sourceFolder(pkg2, releaseBytes(pkg2, 2))
            val sources = listOf(
                WkhushDecoderImport.WorkspaceSource(home1, "work"),
                WkhushDecoderImport.WorkspaceSource(home2, "work"),
                WkhushDecoderImport.WorkspaceSource(home1, "work"),
                WkhushDecoderImport.WorkspaceSource(home2, "work"),
            )
            val pool = Executors.newFixedThreadPool(sources.size)
            val ready = CountDownLatch(sources.size)
            val start = CountDownLatch(1)
            val results = Collections.synchronizedList(ArrayList<JSONObject>())
            for (src in sources) pool.submit {
                ready.countDown()
                start.await()
                results.add(WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory()))
            }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
            assertEquals(4, results.size)
            assertTrue(results.any { it.getBoolean("ok") })
            val status = WkhushDecoderStatus.json()
            assertEquals("active", status.getString("state"))
            assertEquals(2, status.getInt("package_version"))
            val state = WkhushDecoderStore(root, WkhushDecoderFixtures.FakeFactory()).readState()
            assertEquals(2, state.active)
            assertEquals(2, state.highest)
            // No half-written pair or temp file left in incoming, no staging folder left in root.
            assertFalse(File(root, "incoming/package.wkdec").exists())
            assertFalse(File(root, "incoming/release.json").exists())
            val incomingNames = File(root, "incoming").list()?.toList().orEmpty()
            assertTrue(incomingNames.toString(), incomingNames.none { it.startsWith(".package") || it.startsWith(".release") })
            val rootNames = root.list()?.toList().orEmpty()
            assertTrue(rootNames.toString(), rootNames.none { it.startsWith(".stage-") })
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun safShapedSourceReportsItsLabelAndInstallsThroughTheSameContract() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val delegate = WkhushDecoderImport.WorkspaceSource(home, "work")
            val src = object : WkhushDecoderImport.Source {
                override val kind: String get() = "saf"
                override val label: String? get() = "downloads"
                override val path: String get() = "work"
                override fun copy(name: String, dest: File, maxBytes: Int) = delegate.copy(name, dest, maxBytes)
            }
            val out = WkhushDecoderImport.install(root, src, WkhushDecoderFixtures.FakeFactory())
            assertTrue(out.toString(), out.getBoolean("ok"))
            val s = out.getJSONObject("source")
            assertEquals("saf", s.getString("kind"))
            assertEquals("downloads", s.getString("label"))
            assertEquals("work", s.getString("path"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun installAnswerCarriesOnlyStatusMetadataNoPayloadText() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val pkg = packageBytes()
            val (home, _) = sourceFolder(pkg, releaseBytes(pkg))
            val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), WkhushDecoderFixtures.FakeFactory())
            val keys = out.keys().asSequence().toSet()
            assertEquals(setOf("ok", "schema", "state", "version", "labels", "refs", "last_error", "source", "decoder_status"), keys)
            assertFalse(out.toString().contains("가"))
            assertTrue(out.getJSONObject("source").keys().asSequence().toSet() == setOf("kind", "path"))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}

package kr.kivilab.appbot.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Official `.wkdec` import path (WkhushDecoderImport): copy a source folder into `incoming/`
 * and hand it to the existing boot contract (WkhushDecoderHost.boot -> WkhushDecoderStore),
 * with a synthetic package, an opaque gallery and a fake decoder engine.
 */
class WkhushDecoderImportTest {
    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().also { it.deleteOnExit() }

    private fun packageBytes(version: Int = 1, labels: Int = 3, refs: Int = 5): ByteArray =
        WkhushDecoderFixtures.wkdec(version, smokeTokens = intArrayOf(7, -32746, -32735), smokeExpect = "가", labels = labels, refs = refs)

    private fun releaseBytes(pkg: ByteArray, version: Int = 1): ByteArray =
        WkhushStrictJson.canonical(WkhushDecoderFixtures.releasePin(pkg, version, manifestSha256 = null))

    private fun sourceFolder(pkg: ByteArray, release: ByteArray): Pair<File, File> {
        val home = tempDir("wkh-import-home")
        val dir = File(home, "work").apply { mkdirs() }
        File(dir, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(pkg)
        File(dir, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(release)
        return home to dir
    }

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

    @Test fun traversalAbsolutePathsAndSymlinksAreRefused() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val home = tempDir("wkh-import-home")
            val outside = tempDir("wkh-import-outside")
            val pkg = packageBytes()
            File(outside, "package.wkdec").writeBytes(pkg)
            File(outside, "release.json").writeBytes(releaseBytes(pkg))
            File(home, "work").mkdirs()
            val factory = WkhushDecoderFixtures.FakeFactory()
            for (bad in listOf("../outside", "/etc", "work/../work", "a\\b", "work/./x")) {
                val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, bad), factory)
                assertEquals(bad, "path_invalid", out.getString("last_error"))
            }
            // A symlinked folder inside the work folder is refused instead of followed.
            val link = File(home, "link")
            try {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            } catch (_: Exception) {
                return
            }
            val viaLink = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "link"), factory)
            assertEquals("symlink_refused", viaLink.getString("last_error"))
            // A symlinked package file is refused too.
            val work = File(home, "work")
            File(work, "release.json").writeBytes(releaseBytes(pkg))
            try {
                Files.createSymbolicLink(File(work, "package.wkdec").toPath(), File(outside, "package.wkdec").toPath())
            } catch (_: Exception) {
                return
            }
            val viaFileLink = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), factory)
            assertEquals("symlink_refused", viaFileLink.getString("last_error"))
            assertEquals(0, factory.createCalls)
        } finally {
            WkhushDecoderStatus.reset()
        }
    }

    @Test fun copyBoundedRefusesMoreThanTheCapAndRemovesThePartialFile() {
        val dir = tempDir("wkh-import-cap")
        val dest = File(dir, "tmp")
        try {
            WkhushDecoderImport.copyBounded(ByteArrayInputStream(ByteArray(64)), dest, 16)
            throw AssertionError("expected file_too_large")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("file_too_large", e.code)
        }
        assertFalse(dest.exists())
        WkhushDecoderImport.copyBounded(ByteArrayInputStream(ByteArray(16)), dest, 16)
        assertEquals(16L, dest.length())
    }

    @Test fun resolveWorkspaceDirResolvesNestedRealFoldersAndRefusesMissingOnes() {
        val home = tempDir("wkh-import-home")
        val nested = File(home, "work/sub").apply { mkdirs() }
        assertEquals(nested.canonicalFile, WkhushDecoderImport.resolveWorkspaceDir(home, "work/sub").canonicalFile)
        assertEquals(home.canonicalFile, WkhushDecoderImport.resolveWorkspaceDir(home, "").canonicalFile)
        try {
            WkhushDecoderImport.resolveWorkspaceDir(home, "work/missing")
            throw AssertionError("expected source_missing")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("source_missing", e.code)
        }
    }

    @Test fun parseRequestDefaultsAndValidatesTheToolArguments() {
        assertEquals(WkhushDecoderImport.Request("workspace", "", "documents"), WkhushDecoderImport.parseRequest(JSONObject()))
        assertEquals(WkhushDecoderImport.Request("workspace", "work", "documents"),
            WkhushDecoderImport.parseRequest(JSONObject().put("path", " work ")))
        assertEquals(WkhushDecoderImport.Request("saf", "Download/wkhush", "download"),
            WkhushDecoderImport.parseRequest(JSONObject().put("source", "SAF").put("path", "Download/wkhush").put("label", "Download")))
        for (bad in listOf(
            JSONObject().put("source", "http"),
            JSONObject().put("source", 3),
            JSONObject().put("path", 7),
            JSONObject().put("label", "../x"),
            JSONObject().put("label", ""),
            JSONObject().put("label", "a b"),
            JSONObject().put("label", "x".repeat(33)),
            JSONObject().put("extra", true),
        )) {
            assertNull(bad.toString(), WkhushDecoderImport.parseRequest(bad))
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
